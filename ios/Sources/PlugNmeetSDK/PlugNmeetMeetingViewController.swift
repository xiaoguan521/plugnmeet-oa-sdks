#if canImport(UIKit) && canImport(WebKit)
import AVFoundation
import AVKit
import Foundation
#if canImport(PlugNmeetCore)
import PlugNmeetCore
#endif
import UIKit
import WebKit

/// Full-screen iOS meeting view controller combining WKWebView UI with native LiveKit publishing.
/// Includes an unobtrusive floating native controls pill for Bluetooth/Speaker routing,
/// front/back camera switching, and screen-share app audio toggle.
public final class PlugNmeetMeetingViewController: UIViewController {

    private static let bridgeHandlerName = "pnmNativeBridge"
    private static let closeHandlerName = "pnmCloseMeeting"

    private let initialJoinUrl: String
    private let options: PlugNmeetOptions
    private weak var delegate: PlugNmeetMeetingDelegate?

    private var webView: WKWebView!
    private var allowedOrigins = Set<String>()
    private var explicitAllowList = false
    private var hasCompletedInitialLoad = false
    private var nativeUserId: String = ""
    private var isClosing = false
    private var closeProbeInFlight = false
    private var previousIdleTimerDisabled = false

    // Hidden AVRoutePickerView used to trigger the native iOS audio output sheet from web header controls
    private let routePickerView = AVRoutePickerView()
    private var nativeConnected = false
    private var nativeCameraActive = false
    private var nativeCameraIsFront = true
    private var nativeScreenShareActive = false
    private var nativeScreenAudioEnabled = false

    #if canImport(LiveKit)
    private var publisher: PlugNmeetLiveKitPublisher?
    #endif

    public init(joinUrl: String, options: PlugNmeetOptions = PlugNmeetOptions(), delegate: PlugNmeetMeetingDelegate? = nil) {
        self.initialJoinUrl = joinUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        self.options = options
        self.delegate = delegate
        super.init(nibName: nil, bundle: nil)
        self.modalPresentationStyle = .fullScreen
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    public override var preferredStatusBarStyle: UIStatusBarStyle {
        return .lightContent
    }

    public override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(red: 20.0 / 255.0, green: 22.0 / 255.0, blue: 26.0 / 255.0, alpha: 1.0)
        title = options.title

        initAllowedOrigins()
        setupWebView()
        setupNativeControlsPill()

        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleAudioRouteChanged),
            name: AVAudioSession.routeChangeNotification,
            object: nil
        )

        if options.keepScreenOn {
            previousIdleTimerDisabled = UIApplication.shared.isIdleTimerDisabled
            UIApplication.shared.isIdleTimerDisabled = true
        }

        if let url = URL(string: initialJoinUrl) {
            delegate?.plugNmeetDidOpen?(joinUrl: initialJoinUrl)
            webView.load(URLRequest(url: url))
        } else {
            delegate?.plugNmeetDidFail?(message: "无效的会议地址", context: "openMeeting")
            dismissMeeting(reason: "invalid-url")
        }
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
        let shouldRestoreIdle = options.keepScreenOn
        let restoreIdle = previousIdleTimerDisabled
        let wv = webView
        DispatchQueue.main.async {
            if shouldRestoreIdle {
                UIApplication.shared.isIdleTimerDisabled = restoreIdle
            }
            if let wv {
                wv.configuration.userContentController.removeScriptMessageHandler(forName: Self.bridgeHandlerName)
                wv.configuration.userContentController.removeScriptMessageHandler(forName: Self.closeHandlerName)
                wv.stopLoading()
            }
        }
        #if canImport(LiveKit)
        if let pub = publisher {
            Task { await pub.disconnect() }
        }
        #endif
    }

    private func initAllowedOrigins() {
        explicitAllowList = !options.allowedOrigins.isEmpty
        for raw in options.allowedOrigins {
            let norm = PlugNmeetOriginGuard.normalizeOrigin(raw)
            if !norm.isEmpty { allowedOrigins.insert(norm) }
        }
        let initial = PlugNmeetOriginGuard.normalizeOrigin(initialJoinUrl)
        if !initial.isEmpty { allowedOrigins.insert(initial) }
    }

    private func setupWebView() {
        let userContent = WKUserContentController()
        let proxy = WeakScriptMessageProxy(target: self)
        userContent.add(proxy, name: Self.bridgeHandlerName)
        userContent.add(proxy, name: Self.closeHandlerName)

        let markerScript = WKUserScript(
            source: "window.__PNM_MOBILE_SDK__ = true;",
            injectionTime: .atDocumentStart,
            forMainFrameOnly: true
        )
        userContent.addUserScript(markerScript)

        let config = WKWebViewConfiguration()
        config.userContentController = userContent
        config.allowsInlineMediaPlayback = true
        config.allowsPictureInPictureMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []

        webView = WKWebView(frame: .zero, configuration: config)
        webView.translatesAutoresizingMaskIntoConstraints = false
        webView.isOpaque = false
        webView.backgroundColor = view.backgroundColor
        webView.scrollView.backgroundColor = view.backgroundColor
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        webView.navigationDelegate = self
        webView.uiDelegate = self

        view.addSubview(webView)
        NSLayoutConstraint.activate([
            webView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            webView.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor)
        ])
    }

    private func setupNativeControlsPill() {
        // Keep a 1x1 invisible AVRoutePickerView in the view hierarchy so JS header button
        // can programmatically trigger the native iOS AirPods/Bluetooth/Speaker sheet.
        routePickerView.translatesAutoresizingMaskIntoConstraints = false
        routePickerView.alpha = 0.01
        routePickerView.isUserInteractionEnabled = false
        if #available(iOS 13.0, *) {
            routePickerView.prioritizesVideoDevices = false
        }
        view.addSubview(routePickerView)
        NSLayoutConstraint.activate([
            routePickerView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            routePickerView.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor),
            routePickerView.widthAnchor.constraint(equalToConstant: 1),
            routePickerView.heightAnchor.constraint(equalToConstant: 1)
        ])
    }

    private func triggerAudioRoutePicker() {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            for subview in self.routePickerView.subviews {
                if let button = subview as? UIButton {
                    button.sendActions(for: .touchUpInside)
                    return
                }
            }
        }
    }

    private func pushNativeControlsStateToWeb() {
        #if canImport(LiveKit)
        let routeLabel = publisher?.currentAudioRouteShortLabel() ?? "扬声器"
        #else
        let routeLabel = "扬声器"
        #endif
        let payload: [String: Any] = [
            "connected": nativeConnected,
            "audioRouteLabel": routeLabel,
            "cameraActive": nativeCameraActive,
            "cameraIsFront": nativeCameraIsFront,
            "screenShareActive": nativeScreenShareActive,
            "screenAudioAvailable": true,
            "screenAudioEnabled": nativeScreenAudioEnabled
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: payload),
              let json = String(data: data, encoding: .utf8) else {
            return
        }
        let js = "window.dispatchEvent(new CustomEvent('pnm:native-controls-state', { detail: \(json) }));"
        DispatchQueue.main.async { [weak self] in
            self?.webView?.evaluateJavaScript(js, completionHandler: nil)
        }
    }

    @objc private func handleAudioRouteChanged() {
        DispatchQueue.main.async { [weak self] in
            self?.pushNativeControlsStateToWeb()
        }
    }

    @objc private func handleFlipCameraTapped() {
        #if canImport(LiveKit)
        guard let pub = publisher else { return }
        Task {
            do {
                _ = try await pub.switchCamera()
            } catch {
                self.reportError(error.localizedDescription, context: "SwitchCamera")
            }
        }
        #endif
    }

    @objc private func handleToggleScreenAudioTapped() {
        #if canImport(LiveKit)
        guard let pub = publisher else { return }
        _ = pub.toggleScreenShareAppAudio()
        #endif
    }

    #if canImport(LiveKit)
    private func getOrCreatePublisher() -> PlugNmeetLiveKitPublisher {
        if let existing = publisher {
            return existing
        }
        let pub = PlugNmeetLiveKitPublisher(
            enableBackgroundAudio: options.enableBackgroundAudio,
            useBroadcastScreenShare: options.useBroadcastScreenShare,
            enableScreenShareAppAudio: options.enableScreenShareAppAudio
        )
        pub.onConnected = { [weak self] in
            DispatchQueue.main.async {
                guard let self else { return }
                self.nativeConnected = true
                self.pushNativeControlsStateToWeb()
            }
        }
        pub.onCameraStateChanged = { [weak self] active, isFront in
            DispatchQueue.main.async {
                guard let self else { return }
                self.nativeCameraActive = active
                self.nativeCameraIsFront = isFront
                self.pushNativeControlsStateToWeb()
            }
        }
        pub.onScreenShareStateChanged = { [weak self] active, audioEnabled in
            DispatchQueue.main.async {
                guard let self else { return }
                self.nativeScreenShareActive = active
                self.nativeScreenAudioEnabled = audioEnabled
                self.pushNativeControlsStateToWeb()
            }
        }
        pub.onTrackPublished = { [weak self] kind, source in
            guard let self else { return }
            self.sendToWeb(PlugNmeetBridgeProtocol.encodeTrackState(published: true, userId: self.nativeUserId, kind: kind, source: source))
        }
        pub.onTrackUnpublished = { [weak self] kind, source in
            guard let self else { return }
            self.sendToWeb(PlugNmeetBridgeProtocol.encodeTrackState(published: false, userId: self.nativeUserId, kind: kind, source: source))
        }
        pub.onTrackMuted = { [weak self] source, muted in
            self?.sendToWeb(PlugNmeetBridgeProtocol.encodeMediaMuted(source: source, muted: muted))
        }
        pub.onError = { [weak self] msg, ctx in
            self?.reportError(msg, context: ctx)
        }
        pub.onLog = { [weak self] msg in
            self?.reportLog(tag: "LiveKit", message: msg)
        }
        publisher = pub
        return pub
    }
    #endif

    /// Programmatically request a graceful close (triggers the in-meeting Leave/End modal first).
    @objc public func requestGracefulClose() {
        guard !isClosing, !closeProbeInFlight else { return }
        if !options.enableLeaveConfirm {
            dismissMeeting(reason: "programmatic-close")
            return
        }
        closeProbeInFlight = true
        var settled = false

        let fallbackWork = DispatchWorkItem { [weak self] in
            guard let self, !settled else { return }
            settled = true
            self.closeProbeInFlight = false
            self.showNativeLeaveAlert()
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6, execute: fallbackWork)

        let probeJS = """
        (function(){
          try {
            if (window.__PNM_ALLOW_WINDOW_CLOSE__) return 'allow-direct';
            var ev = new CustomEvent('pnm:request-close', { cancelable: true });
            return window.dispatchEvent(ev) ? 'unhandled' : 'handled';
          } catch (e) {
            return 'unhandled';
          }
        })()
        """
        webView.evaluateJavaScript(probeJS) { [weak self] value, _ in
            guard let self, !settled else { return }
            settled = true
            self.closeProbeInFlight = false
            fallbackWork.cancel()
            let result = value as? String
            switch result {
            case "handled":
                break
            case "allow-direct":
                self.dismissMeeting(reason: "user-left")
            default:
                self.showNativeLeaveAlert()
            }
        }
    }

    private func showNativeLeaveAlert() {
        let alert = UIAlertController(
            title: "离开会议确认",
            message: "您当前仍在视频会议中，确认要退出吗？",
            preferredStyle: .alert
        )
        alert.addAction(UIAlertAction(title: "留在会议", style: .cancel))
        alert.addAction(UIAlertAction(title: "退出会议", style: .destructive) { [weak self] _ in
            self?.dismissMeeting(reason: "native-fallback-leave")
        })
        present(alert, animated: true)
    }

    private func dismissMeeting(reason: String) {
        guard !isClosing else { return }
        isClosing = true
        if options.keepScreenOn {
            UIApplication.shared.isIdleTimerDisabled = previousIdleTimerDisabled
        }
        #if canImport(LiveKit)
        if let pub = publisher {
            publisher = nil
            Task { await pub.disconnect() }
        }
        #endif
        cleanupWebView()
        let finishNotify: () -> Void = { [weak self] in
            self?.delegate?.plugNmeetDidClose?(reason: reason)
        }
        if presentingViewController != nil {
            dismiss(animated: true, completion: finishNotify)
        } else if let nav = navigationController {
            nav.popViewController(animated: true)
            finishNotify()
        } else {
            finishNotify()
        }
    }

    private func cleanupWebView() {
        guard let wv = webView else { return }
        wv.configuration.userContentController.removeScriptMessageHandler(forName: Self.bridgeHandlerName)
        wv.configuration.userContentController.removeScriptMessageHandler(forName: Self.closeHandlerName)
        wv.stopLoading()
    }

    private func sendToWeb(_ protoJson: String) {
        let js = PlugNmeetBridgeProtocol.buildDispatchJavaScript(protoJson: protoJson)
        DispatchQueue.main.async { [weak self] in
            self?.webView?.evaluateJavaScript(js, completionHandler: nil)
        }
    }

    private func reportLog(tag: String, message: String) {
        DispatchQueue.main.async { [weak self] in
            self?.delegate?.plugNmeetDidLog?(tag: tag, message: message)
        }
    }

    private func reportError(_ msg: String, context: String?) {
        DispatchQueue.main.async { [weak self] in
            self?.delegate?.plugNmeetDidFail?(message: msg, context: context)
        }
        sendToWeb(PlugNmeetBridgeProtocol.encodeNativeError(msg: msg, context: context))
    }

    private func sendTrackUnpublished(for source: String) {
        let kind = (source == PlugNmeetBridgeProtocol.sourceMic)
            ? PlugNmeetBridgeProtocol.kindAudio
            : PlugNmeetBridgeProtocol.kindVideo
        sendToWeb(PlugNmeetBridgeProtocol.encodeTrackState(published: false, userId: nativeUserId, kind: kind, source: source))
    }

    private func ensureMediaPermission(for mediaType: AVMediaType) async -> Bool {
        let status = AVCaptureDevice.authorizationStatus(for: mediaType)
        switch status {
        case .authorized:
            return true
        case .notDetermined:
            return await withCheckedContinuation { cont in
                AVCaptureDevice.requestAccess(for: mediaType) { granted in
                    cont.resume(returning: granted)
                }
            }
        default:
            return false
        }
    }

    private func handleNativeControlCommand(_ rawJson: String) -> Bool {
        guard let data = rawJson.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (obj["type"] as? String) == "PNM_NATIVE_CONTROL",
              let cmd = obj["cmd"] as? String else {
            return false
        }
        switch cmd {
        case "SWITCH_AUDIO_ROUTE":
            triggerAudioRoutePicker()
        case "SWITCH_CAMERA":
            handleFlipCameraTapped()
        case "TOGGLE_SCREEN_AUDIO":
            handleToggleScreenAudioTapped()
        default:
            break
        }
        return true
    }

    private func handleBridgeMessage(_ rawJson: String) {
        if handleNativeControlCommand(rawJson) {
            return
        }
        guard let cmd = PlugNmeetBridgeProtocol.parseIncoming(rawJson) else { return }

        switch cmd {
        case .heartbeatPing:
            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
            sendToWeb(PlugNmeetBridgeProtocol.encodeHeartbeatPong(tsMs: nowMs))

        case .initialize(let livekitUrl, let token, let userId, let e2eeEnabled, let e2eeKey):
            guard !livekitUrl.isEmpty, !token.isEmpty else {
                reportError("缺少媒体服务器地址或令牌", context: PlugNmeetBridgeProtocol.actionInitialize)
                return
            }
            nativeUserId = userId
            reportLog(tag: "Bridge", message: "INIT url=\(PlugNmeetOriginGuard.redactUrlForLog(livekitUrl)) user=\(userId)")
            #if canImport(LiveKit)
            let pub = getOrCreatePublisher()
            Task {
                do {
                    try await pub.connect(url: livekitUrl, token: token, e2eeKey: e2eeEnabled ? e2eeKey : nil)
                } catch {
                    reportError(error.localizedDescription, context: "LiveKit connection")
                }
            }
            #else
            reportError("未链接 LiveKit Swift SDK", context: "LiveKit connection")
            #endif

        case .publish(let source):
            reportLog(tag: "Bridge", message: "PUBLISH request: \(source)")
            #if canImport(LiveKit)
            let pub = getOrCreatePublisher()
            Task {
                do {
                    switch source {
                    case PlugNmeetBridgeProtocol.sourceMic:
                        guard await ensureMediaPermission(for: .audio) else {
                            sendTrackUnpublished(for: source)
                            reportError("未授予麦克风权限，请在系统设置中开启", context: "Publishing MIC")
                            return
                        }
                        try await pub.enableMic()

                    case PlugNmeetBridgeProtocol.sourceWebcam:
                        guard await ensureMediaPermission(for: .video) else {
                            sendTrackUnpublished(for: source)
                            reportError("未授予摄像头权限，请在系统设置中开启", context: "Publishing WEBCAM")
                            return
                        }
                        try await pub.enableWebcam()

                    case PlugNmeetBridgeProtocol.sourceScreenshare:
                        // LiveKit Swift 2.x with useBroadcastExtension: true presents the system ReplayKit broadcast picker automatically.
                        try await pub.enableScreenShare()

                    default:
                        break
                    }
                } catch {
                    sendTrackUnpublished(for: source)
                    reportError(error.localizedDescription, context: "Publishing \(source)")
                }
            }
            #endif

        case .unpublish(let source):
            #if canImport(LiveKit)
            guard let pub = publisher else { return }
            Task {
                do {
                    switch source {
                    case PlugNmeetBridgeProtocol.sourceMic:
                        try await pub.disableMic()
                    case PlugNmeetBridgeProtocol.sourceWebcam:
                        try await pub.disableWebcam()
                    case PlugNmeetBridgeProtocol.sourceScreenshare:
                        try await pub.disableScreenShare()
                    default:
                        break
                    }
                } catch {
                    reportError(error.localizedDescription, context: "Unpublishing \(source)")
                }
            }
            #endif

        case .mute(let source, let muted):
            #if canImport(LiveKit)
            guard let pub = publisher else { return }
            Task {
                do {
                    if source == PlugNmeetBridgeProtocol.sourceMic {
                        try await pub.setMicMuted(muted)
                    } else if source == PlugNmeetBridgeProtocol.sourceWebcam {
                        try await pub.setWebcamMuted(muted)
                    }
                } catch {
                    reportError(error.localizedDescription, context: "Mute \(source)")
                }
            }
            #endif

        case .teardown:
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.nativeConnected = false
                self.nativeCameraActive = false
                self.nativeScreenShareActive = false
                self.pushNativeControlsStateToWeb()
            }
            #if canImport(LiveKit)
            if let pub = publisher {
                Task { await pub.disconnect() }
            }
            #endif
        }
    }
}

extension PlugNmeetMeetingViewController: WKScriptMessageHandler {
    public func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        if message.name == Self.closeHandlerName {
            dismissMeeting(reason: "user-left")
            return
        }
        if message.name == Self.bridgeHandlerName, let raw = message.body as? String {
            handleBridgeMessage(raw)
        }
    }
}

extension PlugNmeetMeetingViewController: WKNavigationDelegate, WKUIDelegate {
    public func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        if !hasCompletedInitialLoad {
            hasCompletedInitialLoad = true
            if !explicitAllowList, let finalUrl = webView.url?.absoluteString {
                let norm = PlugNmeetOriginGuard.normalizeOrigin(finalUrl)
                if !norm.isEmpty { allowedOrigins.insert(norm) }
            }
        }
    }

    public func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard let url = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        // Subframes (iframes) are allowed directly without triggering Safari
        if let targetFrame = navigationAction.targetFrame, !targetFrame.isMainFrame {
            decisionHandler(.allow)
            return
        }
        let urlStr = url.absoluteString
        // Only auto-trust server-side redirects during initial load (not user-clicked external links)
        if !explicitAllowList, !hasCompletedInitialLoad, navigationAction.navigationType == .other {
            let norm = PlugNmeetOriginGuard.normalizeOrigin(urlStr)
            if !norm.isEmpty { allowedOrigins.insert(norm) }
        }
        if PlugNmeetOriginGuard.isOriginAllowed(urlStr, allowedOrigins: allowedOrigins) {
            decisionHandler(.allow)
            return
        }
        if options.openExternalLinks, (url.scheme == "http" || url.scheme == "https") {
            UIApplication.shared.open(url)
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }

    public func webView(
        _ webView: WKWebView,
        createWebViewWith configuration: WKWebViewConfiguration,
        for navigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures
    ) -> WKWebView? {
        if options.openExternalLinks,
           let url = navigationAction.request.url,
           (url.scheme == "http" || url.scheme == "https") {
            UIApplication.shared.open(url)
        }
        return nil
    }

    @available(iOS 15.0, *)
    public func webView(
        _ webView: WKWebView,
        requestMediaCapturePermissionFor origin: WKSecurityOrigin,
        initiatedByFrame frame: WKFrameInfo,
        type: WKMediaCaptureType,
        decisionHandler: @escaping (WKPermissionDecision) -> Void
    ) {
        let portPart = origin.port > 0 ? ":\(origin.port)" : ""
        let originUrl = "\(origin.protocol)://\(origin.host)\(portPart)"
        if PlugNmeetOriginGuard.isOriginAllowed(originUrl, allowedOrigins: allowedOrigins) {
            decisionHandler(.grant)
        } else {
            decisionHandler(.deny)
        }
    }
}

/// Breaks the strong retain cycle between WKUserContentController and the ViewController.
private final class WeakScriptMessageProxy: NSObject, WKScriptMessageHandler {
    private weak var target: WKScriptMessageHandler?
    init(target: WKScriptMessageHandler) {
        self.target = target
    }
    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        target?.userContentController(userContentController, didReceive: message)
    }
}
#endif
