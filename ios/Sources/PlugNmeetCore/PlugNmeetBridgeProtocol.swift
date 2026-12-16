import Foundation

/// Proto3 JSON codec for `plugnmeet_native_bridge.proto`.
/// Matches `plugNmeet-client/src/helpers/nativeBridge/{bridge,publisher,subscriber}.ts`.
public enum PlugNmeetBridgeProtocol {

    public static let actionInitialize = "INITIALIZE_NATIVE_PUBLISHER"
    public static let actionPublish = "PUBLISH_NATIVE_MEDIA"
    public static let actionUnpublish = "UNPUBLISH_NATIVE_MEDIA"
    public static let actionMute = "MUTE_NATIVE_MEDIA"
    public static let actionUnmute = "UNMUTE_NATIVE_MEDIA"
    public static let actionTeardown = "TEARDOWN_NATIVE_PUBLISHER"
    public static let actionHeartbeatPing = "NATIVE_HEARTBEAT_PING"

    public static let actionMediaStatus = "NATIVE_MEDIA_STATUS"
    public static let actionTrackPublished = "NATIVE_TRACK_PUBLISHED"
    public static let actionTrackUnpublished = "NATIVE_TRACK_UNPUBLISHED"
    public static let actionMediaMuted = "NATIVE_MEDIA_MUTED"
    public static let actionHeartbeatPong = "NATIVE_HEARTBEAT_PONG"
    public static let actionError = "NATIVE_ERROR"

    public static let sourceMic = "MIC"
    public static let sourceWebcam = "WEBCAM"
    public static let sourceScreenshare = "SCREENSHARE"
    public static let kindAudio = "AUDIO"
    public static let kindVideo = "VIDEO"

    public enum IncomingCommand: Equatable {
        case initialize(livekitUrl: String, token: String, nativeUserId: String, e2eeEnabled: Bool, e2eeKey: String?)
        case publish(source: String)
        case unpublish(source: String)
        case mute(source: String, muted: Bool)
        case heartbeatPing(ts: Int64)
        case teardown
    }

    public static func parseIncoming(_ rawJson: String) -> IncomingCommand? {
        guard let data = rawJson.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let action = obj["action"] as? String else {
            return nil
        }

        switch action {
        case actionInitialize:
            guard let payload = obj["initializeNativePublisher"] as? [String: Any] else { return nil }
            let livekitUrl = (payload["livekitUrl"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let token = (payload["token"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let nativeUserId = (payload["nativeUserId"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let e2ee = payload["e2ee"] as? [String: Any]
            let e2eeEnabled = (e2ee?["enabled"] as? Bool) ?? false
            let rawKey = (e2ee?["key"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            let e2eeKey = (rawKey?.isEmpty == false) ? rawKey : nil
            return .initialize(
                livekitUrl: livekitUrl,
                token: token,
                nativeUserId: nativeUserId,
                e2eeEnabled: e2eeEnabled,
                e2eeKey: e2eeKey
            )

        case actionPublish:
            guard let source = extractSource(obj) else { return nil }
            return .publish(source: source)

        case actionUnpublish:
            guard let source = extractSource(obj) else { return nil }
            return .unpublish(source: source)

        case actionMute:
            guard let source = extractSource(obj) else { return nil }
            return .mute(source: source, muted: true)

        case actionUnmute:
            guard let source = extractSource(obj) else { return nil }
            return .mute(source: source, muted: false)

        case actionHeartbeatPing:
            let hb = obj["heartbeat"] as? [String: Any]
            let ts: Int64
            if let s = hb?["ts"] as? String, let parsed = Int64(s) {
                ts = parsed
            } else if let n = hb?["ts"] as? NSNumber {
                ts = n.int64Value
            } else {
                ts = 0
            }
            return .heartbeatPing(ts: ts)

        case actionTeardown:
            return .teardown

        default:
            return nil
        }
    }

    private static func extractSource(_ obj: [String: Any]) -> String? {
        guard let ms = obj["mediaSource"] as? [String: Any],
              let src = (ms["source"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !src.isEmpty else {
            return nil
        }
        return src
    }

    public static func encodeHeartbeatPong(tsMs: Int64) -> String {
        encodeJSON([
            "action": actionHeartbeatPong,
            "heartbeat": ["ts": String(tsMs)]
        ])
    }

    public static func encodeTrackState(published: Bool, userId: String, kind: String, source: String) -> String {
        encodeJSON([
            "action": published ? actionTrackPublished : actionTrackUnpublished,
            "trackState": [
                "userId": userId,
                "kind": kind,
                "source": source
            ]
        ])
    }

    public static func encodeMediaMuted(source: String, muted: Bool) -> String {
        encodeJSON([
            "action": actionMediaMuted,
            "mediaMuted": [
                "source": source,
                "muted": muted
            ]
        ])
    }

    public static func encodeNativeError(msg: String, context: String? = nil) -> String {
        var errPayload: [String: Any] = ["msg": msg]
        if let ctx = context, !ctx.isEmpty {
            errPayload["context"] = ctx
        }
        return encodeJSON([
            "action": actionError,
            "error": errPayload
        ])
    }

    public static func buildDispatchJavaScript(protoJson: String) -> String {
        let quoted = quoteJSString(protoJson)
        return "window.dispatchEvent(new MessageEvent('message', { data: \(quoted) }));"
    }

    private static func encodeJSON(_ dict: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: dict, options: []),
              let str = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return str
    }

    private static func quoteJSString(_ value: String) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: [value], options: []),
              let arr = String(data: data, encoding: .utf8),
              arr.count >= 2 else {
            return "\"\""
        }
        return String(arr.dropFirst().dropLast())
    }
}
