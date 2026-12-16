#if canImport(UIKit) && canImport(LiveKit)
import AVFoundation
import Foundation
import LiveKit
import PlugNmeetCore

/// Manages the native LiveKit Swift SDK publish-only twin connection for iOS Hybrid meetings.
final class PlugNmeetLiveKitPublisher: RoomDelegate {

    var onTrackPublished: ((_ kind: String, _ source: String) -> Void)?
    var onTrackUnpublished: ((_ kind: String, _ source: String) -> Void)?
    var onTrackMuted: ((_ source: String, _ muted: Bool) -> Void)?
    var onError: ((_ message: String, _ context: String?) -> Void)?

    private var room: Room?
    private let enableBackgroundAudio: Bool
    private let useBroadcastScreenShare: Bool

    init(enableBackgroundAudio: Bool, useBroadcastScreenShare: Bool) {
        self.enableBackgroundAudio = enableBackgroundAudio
        self.useBroadcastScreenShare = useBroadcastScreenShare
    }

    func connect(url: String, token: String, e2eeKey: String?) async throws {
        await disconnect()

        if enableBackgroundAudio {
            configureAudioSession()
        }

        let encryptionOptions: EncryptionOptions?
        if let key = e2eeKey, !key.isEmpty {
            let keyProvider = BaseKeyProvider(isSharedKey: true, sharedKey: key)
            encryptionOptions = EncryptionOptions(keyProvider: keyProvider)
        } else {
            encryptionOptions = nil
        }

        let roomOptions = RoomOptions(
            defaultVideoPublishOptions: VideoPublishOptions(preferredCodec: .h264),
            encryptionOptions: encryptionOptions
        )

        let lkRoom = Room(delegate: self, roomOptions: roomOptions)
        self.room = lkRoom
        try await lkRoom.connect(url: url, token: token)
    }

    func enableMic() async throws {
        guard let room else { throw NSError(domain: "PlugNmeetSDK", code: -1, userInfo: [NSLocalizedDescriptionKey: "媒体连接尚未就绪"]) }
        try await room.localParticipant.setMicrophone(enabled: true)
    }

    func disableMic() async throws {
        guard let room else { return }
        if let pub = room.localParticipant.trackPublications.values.first(where: { $0.source == .microphone }) as? LocalTrackPublication {
            try await room.localParticipant.unpublish(publication: pub)
        } else {
            try await room.localParticipant.setMicrophone(enabled: false)
        }
    }

    func setMicMuted(_ muted: Bool) async throws {
        guard let room else { return }
        try await room.localParticipant.setMicrophone(enabled: !muted)
    }

    func enableWebcam() async throws {
        guard let room else { throw NSError(domain: "PlugNmeetSDK", code: -1, userInfo: [NSLocalizedDescriptionKey: "媒体连接尚未就绪"]) }
        try await room.localParticipant.setCamera(enabled: true)
    }

    func disableWebcam() async throws {
        guard let room else { return }
        if let pub = room.localParticipant.trackPublications.values.first(where: { $0.source == .camera }) as? LocalTrackPublication {
            try await room.localParticipant.unpublish(publication: pub)
        } else {
            try await room.localParticipant.setCamera(enabled: false)
        }
    }

    func setWebcamMuted(_ muted: Bool) async throws {
        guard let room else { return }
        try await room.localParticipant.setCamera(enabled: !muted)
    }

    func enableScreenShare() async throws {
        guard let room else { throw NSError(domain: "PlugNmeetSDK", code: -1, userInfo: [NSLocalizedDescriptionKey: "媒体连接尚未就绪"]) }
        let captureOptions = ScreenShareCaptureOptions(useBroadcastExtension: useBroadcastScreenShare)
        try await room.localParticipant.set(
            source: .screenShareVideo,
            enabled: true,
            captureOptions: captureOptions
        )
    }

    func disableScreenShare() async throws {
        guard let room else { return }
        try await room.localParticipant.setScreenShare(enabled: false)
    }

    func disconnect() async {
        if let existing = room {
            await existing.disconnect()
        }
        room = nil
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
            onTrackPublished?(PlugNmeetBridgeProtocol.kindVideo, PlugNmeetBridgeProtocol.sourceWebcam)
        case .screenShareVideo:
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
            onTrackUnpublished?(PlugNmeetBridgeProtocol.kindVideo, PlugNmeetBridgeProtocol.sourceWebcam)
        case .screenShareVideo:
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
            onTrackMuted?(PlugNmeetBridgeProtocol.sourceWebcam, isMuted)
        default:
            break
        }
    }
}
#endif
