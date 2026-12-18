import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Credentials derived from an allowed meeting page and its actual native connection.
public struct PlugNmeetHeartbeatSession: Equatable {
    public let endpoint: URL
    public let participantSID: String
    fileprivate let token: String

    public init?(pageURL: String, participantSID: String, allowedOrigins: Set<String>) {
        guard PlugNmeetOriginGuard.isOriginAllowed(pageURL, allowedOrigins: allowedOrigins),
              let page = URLComponents(string: pageURL),
              page.scheme?.lowercased() == "https", page.user == nil, page.password == nil,
              participantSID.range(of: "^PA_[A-Za-z0-9_-]{1,125}$", options: .regularExpression) == participantSID.startIndex..<participantSID.endIndex,
              let token = page.queryItems?.first(where: { $0.name == "access_token" })?.value,
              Self.validToken(token),
              let endpoint = URL(string: PlugNmeetOriginGuard.normalizeOrigin(pageURL) + "/api/nativeHeartbeat") else {
            return nil
        }
        self.endpoint = endpoint
        self.participantSID = participantSID
        self.token = token
    }

    fileprivate static func validToken(_ value: String) -> Bool {
        (1...8192).contains(value.utf8.count) && value.utf8.allSatisfy { (33...126).contains($0) }
    }
}

struct PlugNmeetHeartbeatReply {
    let status: Int
    var renewedToken: String? = nil
}

/// The task runs with the native app's execution time, independently of WebView JavaScript.
/// It cannot grant iOS background execution when the system suspends the app.
@MainActor
public final class PlugNmeetNativeHeartbeat {
    private let send: (URLRequest) async throws -> PlugNmeetHeartbeatReply
    private let wait: (UInt64) async throws -> Void
    private let log: (String) -> Void
    private var session: PlugNmeetHeartbeatSession?
    private var currentToken: String?
    private var task: Task<Void, Never>?
    private var generation = UUID()
    public private(set) var isRunning = false

    public convenience init(log: @escaping (String) -> Void = { _ in }) {
        self.init(send: PlugNmeetHeartbeatHTTP.shared.post, wait: { try await Task.sleep(nanoseconds: $0) }, log: log)
    }

    init(send: @escaping (URLRequest) async throws -> PlugNmeetHeartbeatReply,
         wait: @escaping (UInt64) async throws -> Void,
         log: @escaping (String) -> Void = { _ in }) {
        self.send = send
        self.wait = wait
        self.log = log
    }

    deinit {
        task?.cancel()
    }

    public func start(_ next: PlugNmeetHeartbeatSession) {
        if isRunning && session == next { return }
        let inherited = session?.endpoint == next.endpoint && session?.token == next.token ? currentToken : nil
        stop()
        session = next
        currentToken = inherited ?? next.token
        isRunning = true
        let id = generation
        let send = self.send
        let wait = self.wait
        task = Task { [weak self] in
            defer { self?.finished(id) }
            var successes = 0
            var failures = 0
            while !Task.isCancelled {
                guard let request = self?.request(id, renew: successes >= 12) else { return }
                let reply: PlugNmeetHeartbeatReply
                do {
                    reply = try await send(request)
                } catch {
                    if Task.isCancelled { return }
                    reply = PlugNmeetHeartbeatReply(status: 0)
                }
                guard !Task.isCancelled, self?.generation == id else { return }
                switch reply.status {
                case 204:
                    if successes == 0 || failures > 0 { self?.log("Native heartbeat acknowledged") }
                    successes += 1
                    failures = 0
                    if let token = reply.renewedToken, PlugNmeetHeartbeatSession.validToken(token) {
                        self?.currentToken = token
                        successes = 1
                    }
                case 0, 408, 429, 500...599:
                    failures += 1
                    if failures == 1 { self?.log("Native heartbeat unavailable (status=\(reply.status)), retrying") }
                default:
                    // An old server can return HTML with HTTP 200. It is not an acknowledgement.
                    self?.log("Native heartbeat stopped (status=\(reply.status))")
                    self?.stop()
                    return
                }
                do {
                    try await wait((1...2).contains(failures) ? 5_000_000_000 : 15_000_000_000)
                } catch {
                    return
                }
            }
        }
    }

    /// Retain a renewed credential across a native transport reconnect.
    public func pause() {
        generation = UUID()
        task?.cancel()
        task = nil
        isRunning = false
    }

    /// Final leave clears both the request and the in-memory credential.
    public func stop() {
        pause()
        session = nil
        currentToken = nil
    }

    private func request(_ id: UUID, renew: Bool) -> URLRequest? {
        guard generation == id, let session, let currentToken else { return nil }
        var request = URLRequest(url: session.endpoint, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
        request.httpMethod = "POST"
        request.httpBody = Data()
        request.setValue(currentToken, forHTTPHeaderField: "Authorization")
        request.setValue(session.participantSID, forHTTPHeaderField: "X-Pnm-Participant-Sid")
        if renew { request.setValue("1", forHTTPHeaderField: "X-Pnm-Renew") }
        return request
    }

    private func finished(_ id: UUID) {
        if generation == id {
            task = nil
            isRunning = false
        }
    }
}

private final class PlugNmeetHeartbeatHTTP: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    static let shared = PlugNmeetHeartbeatHTTP()
    private lazy var session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 8
        config.timeoutIntervalForResource = 8
        config.waitsForConnectivity = false
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.urlCredentialStorage = nil
        return URLSession(configuration: config, delegate: self, delegateQueue: nil)
    }()

    // Construct the task on the main actor, which also serializes lazy session creation.
    @MainActor
    func post(_ request: URLRequest) async throws -> PlugNmeetHeartbeatReply {
        let handle = RequestHandle()
        return try await withTaskCancellationHandler(operation: {
            try await withCheckedThrowingContinuation { continuation in
                let task = session.dataTask(with: request) { _, response, error in
                    if let error {
                        continuation.resume(throwing: error)
                    } else if let response = response as? HTTPURLResponse {
                        continuation.resume(returning: PlugNmeetHeartbeatReply(
                            status: response.statusCode,
                            renewedToken: response.value(forHTTPHeaderField: "X-Pnm-Token")
                        ))
                    } else {
                        continuation.resume(throwing: URLError(.badServerResponse))
                    }
                }
                handle.install(task)
                task.resume()
            }
        }, onCancel: {
            handle.cancel()
        })
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    private final class RequestHandle: @unchecked Sendable {
        private let lock = NSLock()
        private var task: URLSessionDataTask?
        private var cancelled = false

        func install(_ task: URLSessionDataTask) {
            lock.lock()
            self.task = task
            let cancel = cancelled
            lock.unlock()
            if cancel { task.cancel() }
        }

        func cancel() {
            lock.lock()
            cancelled = true
            let active = task
            lock.unlock()
            active?.cancel()
        }
    }
}
