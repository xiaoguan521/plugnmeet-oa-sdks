import Foundation
import XCTest
@testable import PlugNmeetCore

final class PlugNmeetCoreTests: XCTestCase {

    private func makeJwt(_ payload: [String: Any]) -> String {
        let headerData = try! JSONSerialization.data(withJSONObject: ["alg": "HS256", "typ": "JWT"])
        let bodyData = try! JSONSerialization.data(withJSONObject: payload)
        func b64url(_ data: Data) -> String {
            data.base64EncodedString()
                .replacingOccurrences(of: "+", with: "-")
                .replacingOccurrences(of: "/", with: "_")
                .replacingOccurrences(of: "=", with: "")
        }
        return "\(b64url(headerData)).\(b64url(bodyData)).fakesig"
    }

    func testOriginGuardAndSessionKeyDedup() {
        XCTAssertEqual(
            PlugNmeetOriginGuard.normalizeOrigin("https://MEET.EXAMPLE.COM:443/room?a=1"),
            "https://meet.example.com"
        )
        XCTAssertEqual(PlugNmeetOriginGuard.normalizeOrigin("javascript:alert(1)"), "")

        let allowed: Set<String> = ["https://meet.example.com"]
        XCTAssertTrue(PlugNmeetOriginGuard.isOriginAllowed("https://meet.example.com/?access_token=abc", allowedOrigins: allowed))
        XCTAssertFalse(PlugNmeetOriginGuard.isOriginAllowed("https://evil.example.com/", allowedOrigins: allowed))

        let tok1 = makeJwt(["room_id": "r-100", "user_id": "u-1", "exp": 1800000100])
        let tok2 = makeJwt(["room_id": "r-100", "user_id": "", "sub": "u-1", "exp": 1800000900])
        let tok3 = makeJwt(["room_id": "r-200", "user_id": "u-1", "exp": 1800000900])

        XCTAssertEqual(
            PlugNmeetOriginGuard.buildSessionKey("https://meet.example.com/?access_token=\(tok1)"),
            PlugNmeetOriginGuard.buildSessionKey("https://meet.example.com/?access_token=\(tok2)")
        )
        XCTAssertNotEqual(
            PlugNmeetOriginGuard.buildSessionKey("https://meet.example.com/?access_token=\(tok1)"),
            PlugNmeetOriginGuard.buildSessionKey("https://meet.example.com/?access_token=\(tok3)")
        )
    }

    func testBridgeProtocolParseAndEncode() {
        let initJson = """
        {
          "action": "INITIALIZE_NATIVE_PUBLISHER",
          "initializeNativePublisher": {
            "livekitUrl": "wss://meet.example.com/livekit",
            "token": "lk-tok",
            "nativeUserId": "u1-native",
            "e2ee": { "enabled": true, "key": "k-secret" }
          }
        }
        """
        XCTAssertEqual(
            PlugNmeetBridgeProtocol.parseIncoming(initJson),
            .initialize(
                livekitUrl: "wss://meet.example.com/livekit",
                token: "lk-tok",
                nativeUserId: "u1-native",
                e2eeEnabled: true,
                e2eeKey: "k-secret"
            )
        )

        XCTAssertEqual(
            PlugNmeetBridgeProtocol.parseIncoming(#"{"action":"PUBLISH_NATIVE_MEDIA","mediaSource":{"source":"SCREENSHARE"}}"#),
            .publish(source: "SCREENSHARE")
        )
        XCTAssertEqual(
            PlugNmeetBridgeProtocol.parseIncoming(#"{"action":"MUTE_NATIVE_MEDIA","mediaSource":{"source":"MIC"}}"#),
            .mute(source: "MIC", muted: true)
        )
        XCTAssertEqual(
            PlugNmeetBridgeProtocol.parseIncoming(#"{"action":"NATIVE_HEARTBEAT_PING","heartbeat":{"ts":"1797400000000"}}"#),
            .heartbeatPing(ts: 1797400000000)
        )
        XCTAssertEqual(
            PlugNmeetBridgeProtocol.parseIncoming(#"{"action":"TEARDOWN_NATIVE_PUBLISHER"}"#),
            .teardown
        )

        let errJson = PlugNmeetBridgeProtocol.encodeNativeError(msg: "权限被拒绝", context: "MIC")
        let errObj = try! JSONSerialization.jsonObject(with: Data(errJson.utf8)) as! [String: Any]
        XCTAssertEqual(errObj["action"] as? String, "NATIVE_ERROR")
        let errBody = errObj["error"] as? [String: Any]
        XCTAssertEqual(errBody?["msg"] as? String, "权限被拒绝")
        XCTAssertEqual(errBody?["context"] as? String, "MIC")

        let trackJson = PlugNmeetBridgeProtocol.encodeTrackState(published: true, userId: "u1-native", kind: "VIDEO", source: "SCREENSHARE")
        let trackObj = try! JSONSerialization.jsonObject(with: Data(trackJson.utf8)) as! [String: Any]
        XCTAssertEqual(trackObj["action"] as? String, "NATIVE_TRACK_PUBLISHED")
        XCTAssertEqual((trackObj["trackState"] as? [String: Any])?["source"] as? String, "SCREENSHARE")
    }

    func testNormalizeLiveKitUrl() {
        XCTAssertEqual(
            PlugNmeetOriginGuard.normalizeLiveKitUrl("https://meet.example.com/"),
            "https://meet.example.com"
        )
        XCTAssertEqual(
            PlugNmeetOriginGuard.normalizeLiveKitUrl("wss://meet.example.com/livekit/"),
            "wss://meet.example.com/livekit"
        )
        XCTAssertEqual(
            PlugNmeetOriginGuard.normalizeLiveKitUrl("wss://meet.example.com/livekit/rtc/"),
            "wss://meet.example.com/livekit"
        )
        XCTAssertEqual(
            PlugNmeetOriginGuard.redactUrlForLog("https://meet.example.com/livekit?access_token=secret"),
            "https://meet.example.com/livekit"
        )
    }
}
