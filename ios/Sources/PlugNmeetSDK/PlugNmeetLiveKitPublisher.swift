#if canImport(UIKit) && canImport(LiveKit)
import AVFoundation
import Foundation
import LiveKit
#if canImport(PlugNmeetCore)
import PlugNmeetCore
#endif

/// Manages the native LiveKit Swift SDK publish-only twin connection for iOS Hybrid meetings.
/// Supports autoSubscribe=false publish-only connect, front/back camera switching,
/// ReplayKit screen sharing with application audio, and AVAudioSession Bluetooth/Speaker routing.
final class PlugNmeetLiveKitPublisher: RoomDelegate {

    var onConnected: (() -> Void)?
    var onTrackPublished: ((_ kind: String, _ source: String) -> Void)?
    var onTrackUnpublished: ((_ kind: String, _ source: String) -> Void)?
    var onTrackMuted: ((_ source: String, _ muted: Bool) -> Void)?
    var onCameraStateChanged: ((_ active: Bool, _ isFront: Bool) -> Void)?
    var onScreenShareStateChanged: ((_ active: Bool, _ audioEnabled: Bool) -> Void)?
    var onError: ((_ message: String, _ context: String?) -> Void)?
    var onLog: ((_ message: String) -> Void)?

    private var room: Room?
    private var connectTask: Task<Void, Error>?
    private var lastUrl: String = ""
    private var lastToken: String = ""
    private var lastE2eeKey: String?

    private let enableBackgroundAudio: Bool
    private let useBroadcastScreenShare: Bool
    private let enableScreenShareAppAudio: Bool

    private var isFrontCamera: Bool = true
    private var isScreenAudioEnabled: Bool = false

    init(
        enableBackgroundAudio: Bool,
        useBroadcastScreenShare: Bool,
        enableScreenShareAppAudio: Bool = false
    ) {
        self.enableBackgroundAudio = enableBackgroundAudio
        self.useBroadcastScreenShare = useBroadcastScreenShare
        self.enableScreenShareAppAudio = enableScreenShareAppAudio
        self.isScreenAudioEnabled = enableScreenShareAppAudio
    }

    func currentAudioRouteShortLabel() -> String {
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
        guard let first = outputs.first else { return "音频" }
        switch first.portType {
        case .bluetoothHFP, .bluetoothA2DP, .bluetoothLE:
            return "蓝牙"
        case .headphones, .usbAudio:
            return "耳机"
        case .builtInSpeaker:
            return "扬声器"
        case .builtInReceiver:
            return "听筒"
        default:
            return "音频"
        }
    }

    func connect(url: String, token: String, e2eeKey: String?) async throws {
        let normalizedUrl = PlugNmeetOriginGuard.normalizeLiveKitUrl(url)
        guard !normalizedUrl.isEmpty, !token.isEmpty else {
            throw NSError(domain: "PlugNmeetSDK", code: -1, userInfo: [NSLocalizedDescriptionKey: "媒体服务器地址或原生令牌为空"])
        }

        lastUrl = normalizedUrl
        lastToken = token
        lastE2eeKey = e2eeKey

        let task = Task<Void, Error> { [weak self] in
            guard let self else { return }
            await self.disconnectInternal()

            // Keep AVAudioSession under PlugNmeetSDK control so LiveKit's automatic
            // audio session observer does not strip `.mixWithOthers` and silence
            // WKWebView's remote audio playback when the local microphone turns on.
            AudioManager.shared.audioSession.isAutomaticConfigurationEnabled = false
            self.configureAudioSession()

            let encryptionOptions: EncryptionOptions?
            if let key = e2eeKey, !key.isEmpty {
                let keyProvider = BaseKeyProvider(isSharedKey: true, sharedKey: key)
                encryptionOptions = EncryptionOptions(keyProvider: keyProvider)
            } else {
                encryptionOptions = nil
            }

            let screenCaptureDefaults = ScreenShareCaptureOptions(
                appAudio: true,
                useBroadcastExtension: self.useBroadcastScreenShare,
                useScreenCaptureKit: false
            )
            AudioManager.shared.mixer.appVolume = self.enableScreenShareAppAudio ? 1.0 : 0.0
            let roomOptions = RoomOptions(
                defaultScreenShareCaptureOptions: screenCaptureDefaults,
                defaultVideoPublishOptions: VideoPublishOptions(preferredCodec: .h264),
                encryptionOptions: encryptionOptions
            )
            // Native twin token has publish-only grant (canSubscribe=false); autoSubscribe MUST be false.
            let connectOptions = ConnectOptions(autoSubscribe: false)

            self.onLog?("LK connect -> \(PlugNmeetOriginGuard.redactUrlForLog(normalizedUrl)) (e2ee=\(encryptionOptions != nil))")

            let lkRoom = Room(delegate: self, roomOptions: roomOptions)
            do {
                try await lkRoom.connect(
                    url: normalizedUrl,
                    token: token,
                    connectOptions: connectOptions
                )
                self.room = lkRoom
                self.onLog?("LK connected ok")
                self.onConnected?()
            } catch {
                await lkRoom.disconnect()
                self.room = nil
                self.onLog?("LK connect failed: \(error.localizedDescription)")
                throw error
            }
        }
        connectTask = task
        try await task.value
    }

    private func ensureConnected() async throws -> Room {
        if let pending = connectTask {
            try await pending.value
        }
        if let current = room, current.connectionState == .connected {
            return current
        }
        if !lastUrl.isEmpty, !lastToken.isEmpty {
            onLog?("LK disconnected, retrying connect...")
            try await connect(url: lastUrl, token: lastToken, e2eeKey: lastE2eeKey)
            if let reconnected = room, reconnected.connectionState == .connected {
                return reconnected
            }
        }
        throw NSError(domain: "PlugNmeetSDK", code: -1, userInfo: [NSLocalizedDescriptionKey: "原生媒体连接尚未就绪"])
    }

    func enableMic() async throws {
        let r = try await ensureConnected()
        configureAudioSession()
        try await r.localParticipant.setMicrophone(enabled: true)
        onLog?("enableMic ok")
    }

    func disableMic() async throws {
        guard let room else { return }
        if let pub = room.localParticipant.trackPublications.values.first(where: { $0.source == .microphone }) as? LocalTrackPublication {
            try await room.localParticipant.unpublish(publication: pub)
        } else {
            try await room.localParticipant.setMicrophone(enabled: false)
        }
        onLog?("disableMic ok")
    }

    func setMicMuted(_ muted: Bool) async throws {
        let r = try await ensureConnected()
        try await r.localParticipant.setMicrophone(enabled: !muted)
    }

    func enableWebcam() async throws {
        let r = try await ensureConnected()
        let desiredPosition: AVCaptureDevice.Position = isFrontCamera ? .front : .back
        let captureOptions = CameraCaptureOptions(position: desiredPosition)
        try await r.localParticipant.setCamera(enabled: true, captureOptions: captureOptions)
        onCameraStateChanged?(true, isFrontCamera)
        onLog?("enableWebcam ok (front=\(isFrontCamera))")
    }

    func disableWebcam() async throws {
        guard let room else { return }
        if let pub = room.localParticipant.trackPublications.values.first(where: { $0.source == .camera }) as? LocalTrackPublication {
            try await room.localParticipant.unpublish(publication: pub)
        } else {
            try await room.localParticipant.setCamera(enabled: false)
        }
        onCameraStateChanged?(false, isFrontCamera)
        onLog?("disableWebcam ok")
    }

    func setWebcamMuted(_ muted: Bool) async throws {
        let r = try await ensureConnected()
        try await r.localParticipant.setCamera(enabled: !muted)
        onCameraStateChanged?(!muted, isFrontCamera)
    }

    /// Flip active local camera between front and back without unpublishing.
    @discardableResult
    func switchCamera() async throws -> Bool {
        guard let room,
              let pub = room.localParticipant.trackPublications.values.first(where: { $0.source == .camera }) as? LocalTrackPublication,
              let videoTrack = pub.track as? LocalVideoTrack,
              let cameraCapturer = videoTrack.capturer as? CameraCapturer else {
            throw NSError(domain: "PlugNmeetSDK", code: -2, userInfo: [NSLocalizedDescriptionKey: "摄像头尚未开启"])
        }
        let switched = try await cameraCapturer.switchCameraPosition()
        if switched {
            isFrontCamera = (cameraCapturer.position != .back)
            onCameraStateChanged?(true, isFrontCamera)
            onLog?("switchCamera -> front=\(isFrontCamera)")
        }
        return isFrontCamera
    }

    func enableScreenShare() async throws {
        let r = try await ensureConnected()
        isScreenAudioEnabled = enableScreenShareAppAudio
        AudioManager.shared.mixer.appVolume = enableScreenShareAppAudio ? 1.0 : 0.0
        let captureOptions = ScreenShareCaptureOptions(
            appAudio: true,
            useBroadcastExtension: useBroadcastScreenShare,
            useScreenCaptureKit: false
        )
        try await r.localParticipant.set(
            source: .screenShareVideo,
            enabled: true,
            captureOptions: captureOptions
        )
        let isBroadcasting = BroadcastManager.shared.isBroadcasting
        if !useBroadcastScreenShare || isBroadcasting {
            onScreenShareStateChanged?(true, isScreenAudioEnabled)
        }
        onLog?("enableScreenShare ok (broadcast=\(useBroadcastScreenShare), active=\(isBroadcasting), appAudio=\(enableScreenShareAppAudio))")
    }

    func disableScreenShare() async throws {
        guard let room else { return }
        try await room.localParticipant.setScreenShare(enabled: false)
        onScreenShareStateChanged?(false, false)
        onLog?("disableScreenShare ok")
    }

    func toggleScreenShareAppAudio() -> Bool {
        isScreenAudioEnabled.toggle()
        AudioManager.shared.mixer.appVolume = isScreenAudioEnabled ? 1.0 : 0.0
        onScreenShareStateChanged?(true, isScreenAudioEnabled)
        onLog?("screenShareAppAudio -> \(isScreenAudioEnabled ? "ON" : "OFF")")
        return isScreenAudioEnabled
    }

    private func disconnectInternal() async {
        if let existing = room {
            await existing.disconnect()
        }
        room = nil
    }

    func disconnect() async {
        connectTask?.cancel()
        connectTask = nil
        lastToken = ""
        await disconnectInternal()
    }

    private func configureAudioSession() {
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(
                .playAndRecord,
                mode: .videoChat,
                options: [.allowBluetooth, .allowBluetoothA2DP, .defaultToSpeaker, .mixWithOthers]
            )
            try session.setActive(true)
        } catch {
            onError?("音频会话初始化失败: \(error.localizedDescription)", "AVAudioSession")
        }
    }

    // MARK: - RoomDelegate

    func room(_ room: Room, participant: LocalParticipant, didPublishTrack publication: LocalTrackPublication) {
        switch publication.source {
        case .microphone:
            onTrackPublished?(PlugNmeetBridgeProtocol.kindAudio, PlugNmeetBridgeProtocol.sourceMic)
        case .camera:
            onCameraStateChanged?(true, isFrontCamera)
            onTrackPublished?(PlugNmeetBridgeProtocol.kindVideo, PlugNmeetBridgeProtocol.sourceWebcam)
        case .screenShareVideo:
            onScreenShareStateChanged?(true, isScreenAudioEnabled)
            onTrackPublished?(PlugNmeetBridgeProtocol.kindVideo, PlugNmeetBridgeProtocol.sourceScreenshare)
        default:
            break
        }
    }

    func room(_ room: Room, participant: LocalParticipant, didUnpublishTrack publication: LocalTrackPublication) {
        switch publication.source {
        case .microphone:
            onTrackUnpublished?(PlugNmeetBridgeProtocol.kindAudio, PlugNmeetBridgeProtocol.sourceMic)
        case .camera:
            onCameraStateChanged?(false, isFrontCamera)
            onTrackUnpublished?(PlugNmeetBridgeProtocol.kindVideo, PlugNmeetBridgeProtocol.sourceWebcam)
        case .screenShareVideo:
            onScreenShareStateChanged?(false, false)
            onTrackUnpublished?(PlugNmeetBridgeProtocol.kindVideo, PlugNmeetBridgeProtocol.sourceScreenshare)
        default:
            break
        }
    }

    func room(_ room: Room, participant: Participant, trackPublication: TrackPublication, didUpdateIsMuted isMuted: Bool) {
        guard participant is LocalParticipant else { return }
        switch trackPublication.source {
        case .microphone:
            onTrackMuted?(PlugNmeetBridgeProtocol.sourceMic, isMuted)
        case .camera:
            onCameraStateChanged?(!isMuted, isFrontCamera)
            onTrackMuted?(PlugNmeetBridgeProtocol.sourceWebcam, isMuted)
        default:
            break
        }
    }
}
#endif
