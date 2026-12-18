import Foundation
import XCTest
@testable import PlugNmeetCore

final class PlugNmeetNativeHeartbeatTests: XCTestCase {
    private func session(_ sid: String = "PA_first", token: String = "initial") -> PlugNmeetHeartbeatSession {
        PlugNmeetHeartbeatSession(pageURL: "https://meeting.test/?access_token=\(token)",
                                  participantSID: sid, allowedOrigins: ["https://meeting.test"])!
    }

    func testCredentialsRequireAllowedHTTPSPageAndExactParticipant() {
        for (page, sid) in [
            ("http://meeting.test/?access_token=secret", "PA_valid"),
            ("https://other.test/?access_token=secret", "PA_valid"),
            ("https://meeting.test/", "PA_valid"),
            ("https://meeting.test/?access_token=%0d%0a", "PA_valid"),
            ("https://user@meeting.test/?access_token=secret", "PA_valid"),
            ("https://meeting.test/?access_token=secret", "old"),
            ("https://meeting.test/?access_token=secret", "PA_valid\n"),
            ("https://meeting.test/?access_token=secret", "PA_valid\r\n")
        ] {
            XCTAssertNil(PlugNmeetHeartbeatSession(pageURL: page, participantSID: sid,
                                                  allowedOrigins: ["http://meeting.test", "https://meeting.test"]))
        }
        XCTAssertEqual(session().endpoint.absoluteString, "https://meeting.test/api/nativeHeartbeat")
    }

    @MainActor
    func testTenMinutesWithoutWebViewRenewsTheCredential() async {
        let finished = expectation(description: "ten simulated minutes")
        var elapsed: UInt64 = 0
        var requests = 0
        var renewals = 0
        var token = "initial"
        let worker = PlugNmeetNativeHeartbeat(send: { request in
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.absoluteString, "https://meeting.test/api/nativeHeartbeat")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), token)
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Pnm-Participant-Sid"), "PA_first")
            requests += 1
            if request.value(forHTTPHeaderField: "X-Pnm-Renew") == "1" {
                renewals += 1
                token = "renewed-\(renewals)"
                return PlugNmeetHeartbeatReply(status: 204, renewedToken: token)
            }
            return PlugNmeetHeartbeatReply(status: 204)
        }, wait: { delay in
            XCTAssertEqual(delay, 15_000_000_000)
            elapsed += delay
            if elapsed >= 600_000_000_000 {
                finished.fulfill()
                throw CancellationError()
            }
        })
        worker.start(session())
        await fulfillment(of: [finished], timeout: 3)
        XCTAssertEqual(requests, 40)
        XCTAssertEqual(renewals, 3)
        XCTAssertFalse(worker.isRunning)
        worker.stop()
    }

    @MainActor
    func testNetworkFailuresRetryAndTerminalRejectionStops() async {
        let finished = expectation(description: "terminal rejection")
        var calls = 0
        var waits = [UInt64]()
        var logs = [String]()
        let worker = PlugNmeetNativeHeartbeat(send: { _ in
            calls += 1
            if calls == 2 { throw URLError(.timedOut) }
            if calls == 5 { finished.fulfill() }
            return PlugNmeetHeartbeatReply(status: [503, 0, 429, 204, 409][calls - 1])
        }, wait: { waits.append($0) }, log: { logs.append($0) })
        worker.start(session())
        await fulfillment(of: [finished], timeout: 3)
        XCTAssertEqual(waits, [5_000_000_000, 5_000_000_000, 15_000_000_000, 15_000_000_000])
        XCTAssertFalse(worker.isRunning)
        XCTAssertEqual(logs.last, "Native heartbeat stopped (status=409)")
        XCTAssertFalse(logs.joined().contains("initial"))
    }

    @MainActor
    func testOldServerRedirectsAndAuthenticationFailuresDoNotKeepSending() async {
        for code in [200, 301, 302, 400, 401, 403, 409] {
            let finished = expectation(description: "stop \(code)")
            var calls = 0
            let worker = PlugNmeetNativeHeartbeat(send: { _ in
                calls += 1
                finished.fulfill()
                return PlugNmeetHeartbeatReply(status: code)
            }, wait: { _ in XCTFail("must not schedule another request") })
            worker.start(session())
            await fulfillment(of: [finished], timeout: 3)
            XCTAssertEqual(calls, 1)
            XCTAssertFalse(worker.isRunning)
        }
    }

    @MainActor
    func testReconnectRetainsRenewalAndReplacementMeetingGetsNewCredential() async {
        let first = expectation(description: "original connection")
        let reconnected = expectation(description: "new native SID")
        let replaced = expectation(description: "new meeting credential")
        var calls = 0
        let worker = PlugNmeetNativeHeartbeat(send: { request in
            calls += 1
            let expected = [("PA_first", "initial"), ("PA_next", "renewed"), ("PA_other", "new-meeting")][calls - 1]
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Pnm-Participant-Sid"), expected.0)
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), expected.1)
            [first, reconnected, replaced][calls - 1].fulfill()
            return PlugNmeetHeartbeatReply(status: 204, renewedToken: "renewed")
        }, wait: { try await Task.sleep(nanoseconds: $0) })
        worker.start(session())
        await fulfillment(of: [first], timeout: 3)
        worker.pause()
        worker.start(session("PA_next"))
        await fulfillment(of: [reconnected], timeout: 3)
        worker.start(session("PA_other", token: "new-meeting"))
        await fulfillment(of: [replaced], timeout: 3)
        worker.stop()
        XCTAssertFalse(worker.isRunning)
    }

    @MainActor
    func testLateResponseCannotReviveOrChangeTheReplacementSession() async {
        let sent = expectation(description: "old request in flight")
        let fresh = expectation(description: "replacement request")
        let resumed = expectation(description: "replacement after old response")
        var pending: CheckedContinuation<PlugNmeetHeartbeatReply, Error>?
        var calls = 0
        let worker = PlugNmeetNativeHeartbeat(send: { request in
            if request.value(forHTTPHeaderField: "X-Pnm-Participant-Sid") == "PA_first" {
                return try await withCheckedThrowingContinuation { continuation in
                    pending = continuation
                    sent.fulfill()
                }
            }
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "new-meeting")
            calls += 1
            (calls == 1 ? fresh : resumed).fulfill()
            return PlugNmeetHeartbeatReply(status: 204)
        }, wait: { try await Task.sleep(nanoseconds: $0) })
        worker.start(session())
        await fulfillment(of: [sent], timeout: 3)
        worker.stop()
        worker.start(session("PA_next", token: "new-meeting"))
        await fulfillment(of: [fresh], timeout: 3)
        pending?.resume(returning: PlugNmeetHeartbeatReply(status: 204, renewedToken: "stale-token"))
        await Task.yield()
        worker.pause()
        worker.start(session("PA_next", token: "new-meeting"))
        await fulfillment(of: [resumed], timeout: 3)
        worker.stop()
        XCTAssertEqual(calls, 2)
        XCTAssertFalse(worker.isRunning)
    }

    @MainActor
    func testReleasingTheWorkerCancelsAnInFlightRequest() async {
        let sent = expectation(description: "request sent")
        let cancelled = expectation(description: "request cancelled")
        var worker: PlugNmeetNativeHeartbeat? = PlugNmeetNativeHeartbeat(send: { _ in
            sent.fulfill()
            return try await withTaskCancellationHandler(operation: {
                try await Task.sleep(nanoseconds: 60_000_000_000)
                return PlugNmeetHeartbeatReply(status: 204)
            }, onCancel: {
                cancelled.fulfill()
            })
        }, wait: { try await Task.sleep(nanoseconds: $0) })
        worker?.start(session())
        await fulfillment(of: [sent], timeout: 3)
        worker = nil
        await fulfillment(of: [cancelled], timeout: 3)
    }
}
