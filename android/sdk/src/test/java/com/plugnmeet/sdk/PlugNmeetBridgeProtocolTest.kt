package com.plugnmeet.sdk

import com.plugnmeet.sdk.bridge.BridgeProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class PlugNmeetBridgeProtocolTest {

    private fun makeJwt(payloadJson: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val hdr = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val body = enc.encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
        return "$hdr.$body.fakesig"
    }

    @Test
    fun parseInitializeWithE2EE() {
        val raw = """
            {
              "action": "INITIALIZE_NATIVE_PUBLISHER",
              "initializeNativePublisher": {
                "livekitUrl": "wss://meet.example.com/livekit",
                "token": "lk-token-123",
                "nativeUserId": "emp_1-native",
                "e2ee": { "enabled": true, "key": "secret-k" }
              }
            }
        """.trimIndent()
        val cmd = BridgeProtocol.parseIncoming(raw) as BridgeProtocol.IncomingCommand.Initialize
        assertEquals("wss://meet.example.com/livekit", cmd.livekitUrl)
        assertEquals("lk-token-123", cmd.token)
        assertEquals("emp_1-native", cmd.nativeUserId)
        assertTrue(cmd.e2eeEnabled)
        assertEquals("secret-k", cmd.e2eeKey)
    }

    @Test
    fun parseMediaAndHeartbeatCommands() {
        val pub = BridgeProtocol.parseIncoming("""{"action":"PUBLISH_NATIVE_MEDIA","mediaSource":{"source":"SCREENSHARE"}}""")
        assertEquals(BridgeProtocol.IncomingCommand.Publish("SCREENSHARE"), pub)

        val mute = BridgeProtocol.parseIncoming("""{"action":"MUTE_NATIVE_MEDIA","mediaSource":{"source":"MIC"}}""")
        assertEquals(BridgeProtocol.IncomingCommand.Mute("MIC", true), mute)

        val unmute = BridgeProtocol.parseIncoming("""{"action":"UNMUTE_NATIVE_MEDIA","mediaSource":{"source":"WEBCAM"}}""")
        assertEquals(BridgeProtocol.IncomingCommand.Mute("WEBCAM", false), unmute)

        val ping = BridgeProtocol.parseIncoming("""{"action":"NATIVE_HEARTBEAT_PING","heartbeat":{"ts":"1797400000000"}}""")
        assertEquals(BridgeProtocol.IncomingCommand.HeartbeatPing(1797400000000L), ping)

        assertEquals(BridgeProtocol.IncomingCommand.Teardown, BridgeProtocol.parseIncoming("""{"action":"TEARDOWN_NATIVE_PUBLISHER"}"""))
    }

    @Test
    fun encodeOutgoingMatchesProto3JsonSchema() {
        val errObj = JSONObject(BridgeProtocol.encodeNativeError("摄像头被占用", "Publishing WEBCAM"))
        assertEquals("NATIVE_ERROR", errObj.getString("action"))
        assertEquals("摄像头被占用", errObj.getJSONObject("error").getString("msg"))
        assertEquals("Publishing WEBCAM", errObj.getJSONObject("error").getString("context"))

        val pubObj = JSONObject(BridgeProtocol.encodeTrackState(true, "u1-native", "VIDEO", "SCREENSHARE"))
        assertEquals("NATIVE_TRACK_PUBLISHED", pubObj.getString("action"))
        assertEquals("u1-native", pubObj.getJSONObject("trackState").getString("userId"))
        assertEquals("VIDEO", pubObj.getJSONObject("trackState").getString("kind"))
        assertEquals("SCREENSHARE", pubObj.getJSONObject("trackState").getString("source"))

        val pongObj = JSONObject(BridgeProtocol.encodeHeartbeatPong(123456L))
        assertEquals("NATIVE_HEARTBEAT_PONG", pongObj.getString("action"))
        assertEquals("123456", pongObj.getJSONObject("heartbeat").getString("ts"))
    }

    @Test
    fun originGuardAndJwtSessionDedupKey() {
        assertEquals("https://meet.example.com", PlugNmeetOriginGuard.normalizeOrigin("https://MEET.EXAMPLE.COM:443/?a=1"))
        assertEquals("", PlugNmeetOriginGuard.normalizeOrigin("javascript:alert(1)"))

        val allowed = setOf("https://meet.example.com")
        assertTrue(PlugNmeetOriginGuard.isOriginAllowed("https://meet.example.com/?access_token=abc", allowed))
        assertFalse(PlugNmeetOriginGuard.isOriginAllowed("https://evil.example.com/", allowed))

        val tok1 = makeJwt("""{"room_id":"room-100","user_id":"emp_1","exp":1800000100}""")
        val tok2 = makeJwt("""{"room_id":"room-100","user_id":"","sub":"emp_1","exp":1800000900}""")
        val tok3 = makeJwt("""{"room_id":"room-200","user_id":"emp_1","exp":1800000900}""")

        assertEquals(
            PlugNmeetOriginGuard.buildSessionKey("https://meet.example.com/?access_token=$tok1"),
            PlugNmeetOriginGuard.buildSessionKey("https://meet.example.com/?access_token=$tok2")
        )
        assertNotEquals(
            PlugNmeetOriginGuard.buildSessionKey("https://meet.example.com/?access_token=$tok1"),
            PlugNmeetOriginGuard.buildSessionKey("https://meet.example.com/?access_token=$tok3")
        )
    }
}
