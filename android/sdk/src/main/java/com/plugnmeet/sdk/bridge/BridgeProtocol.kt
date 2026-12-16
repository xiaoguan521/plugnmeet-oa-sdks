package com.plugnmeet.sdk.bridge

import org.json.JSONObject

/**
 * Pure JVM proto3-JSON codec for `plugnmeet_native_bridge.proto`.
 * Matches `plugNmeet-client/src/helpers/nativeBridge/{bridge,publisher,subscriber}.ts` exactly.
 */
object BridgeProtocol {

    // Web -> Native actions
    const val ACTION_INITIALIZE = "INITIALIZE_NATIVE_PUBLISHER"
    const val ACTION_PUBLISH = "PUBLISH_NATIVE_MEDIA"
    const val ACTION_UNPUBLISH = "UNPUBLISH_NATIVE_MEDIA"
    const val ACTION_MUTE = "MUTE_NATIVE_MEDIA"
    const val ACTION_UNMUTE = "UNMUTE_NATIVE_MEDIA"
    const val ACTION_TEARDOWN = "TEARDOWN_NATIVE_PUBLISHER"
    const val ACTION_HEARTBEAT_PING = "NATIVE_HEARTBEAT_PING"

    // Native -> Web actions
    const val ACTION_MEDIA_STATUS = "NATIVE_MEDIA_STATUS"
    const val ACTION_TRACK_PUBLISHED = "NATIVE_TRACK_PUBLISHED"
    const val ACTION_TRACK_UNPUBLISHED = "NATIVE_TRACK_UNPUBLISHED"
    const val ACTION_MEDIA_MUTED = "NATIVE_MEDIA_MUTED"
    const val ACTION_HEARTBEAT_PONG = "NATIVE_HEARTBEAT_PONG"
    const val ACTION_ERROR = "NATIVE_ERROR"

    // Sources & track kinds
    const val SOURCE_MIC = "MIC"
    const val SOURCE_WEBCAM = "WEBCAM"
    const val SOURCE_SCREENSHARE = "SCREENSHARE"
    const val KIND_AUDIO = "AUDIO"
    const val KIND_VIDEO = "VIDEO"

    sealed class IncomingCommand {
        data class Initialize(
            val livekitUrl: String,
            val token: String,
            val nativeUserId: String,
            val e2eeEnabled: Boolean,
            val e2eeKey: String?
        ) : IncomingCommand()

        data class Publish(val source: String) : IncomingCommand()
        data class Unpublish(val source: String) : IncomingCommand()
        data class Mute(val source: String, val muted: Boolean) : IncomingCommand()
        data class HeartbeatPing(val ts: Long) : IncomingCommand()
        data object Teardown : IncomingCommand()
    }

    @JvmStatic
    fun parseIncoming(rawJson: String): IncomingCommand? {
        if (rawJson.isBlank()) return null
        val obj = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return null
        }
        return when (obj.optString("action", "")) {
            ACTION_INITIALIZE -> {
                val p = obj.optJSONObject("initializeNativePublisher") ?: return null
                val e2ee = p.optJSONObject("e2ee")
                val e2eeEnabled = e2ee?.optBoolean("enabled", false) ?: false
                val e2eeKey = e2ee?.optString("key", "")?.takeIf { it.isNotEmpty() }
                IncomingCommand.Initialize(
                    livekitUrl = p.optString("livekitUrl", "").trim(),
                    token = p.optString("token", "").trim(),
                    nativeUserId = p.optString("nativeUserId", "").trim(),
                    e2eeEnabled = e2eeEnabled,
                    e2eeKey = e2eeKey
                )
            }
            ACTION_PUBLISH -> {
                val src = obj.optJSONObject("mediaSource")?.optString("source", "")?.trim().orEmpty()
                if (src.isEmpty()) null else IncomingCommand.Publish(src)
            }
            ACTION_UNPUBLISH -> {
                val src = obj.optJSONObject("mediaSource")?.optString("source", "")?.trim().orEmpty()
                if (src.isEmpty()) null else IncomingCommand.Unpublish(src)
            }
            ACTION_MUTE -> {
                val src = obj.optJSONObject("mediaSource")?.optString("source", "")?.trim().orEmpty()
                if (src.isEmpty()) null else IncomingCommand.Mute(src, muted = true)
            }
            ACTION_UNMUTE -> {
                val src = obj.optJSONObject("mediaSource")?.optString("source", "")?.trim().orEmpty()
                if (src.isEmpty()) null else IncomingCommand.Mute(src, muted = false)
            }
            ACTION_HEARTBEAT_PING -> {
                val ts = obj.optJSONObject("heartbeat")?.optString("ts", "0")?.toLongOrNull() ?: 0L
                IncomingCommand.HeartbeatPing(ts)
            }
            ACTION_TEARDOWN -> IncomingCommand.Teardown
            else -> null
        }
    }

    @JvmStatic
    fun encodeHeartbeatPong(tsMs: Long): String = JSONObject().apply {
        put("action", ACTION_HEARTBEAT_PONG)
        put("heartbeat", JSONObject().apply {
            put("ts", tsMs.toString())
        })
    }.toString()

    @JvmStatic
    fun encodeTrackState(published: Boolean, userId: String, kind: String, source: String): String =
        JSONObject().apply {
            put("action", if (published) ACTION_TRACK_PUBLISHED else ACTION_TRACK_UNPUBLISHED)
            put("trackState", JSONObject().apply {
                put("userId", userId)
                put("kind", kind)
                put("source", source)
            })
        }.toString()

    @JvmStatic
    fun encodeMediaMuted(source: String, muted: Boolean): String = JSONObject().apply {
        put("action", ACTION_MEDIA_MUTED)
        put("mediaMuted", JSONObject().apply {
            put("source", source)
            put("muted", muted)
        })
    }.toString()

    @JvmStatic
    fun encodeNativeError(msg: String, context: String? = null): String = JSONObject().apply {
        put("action", ACTION_ERROR)
        put("error", JSONObject().apply {
            put("msg", msg)
            if (!context.isNullOrEmpty()) {
                put("context", context)
            }
        })
    }.toString()

    @JvmStatic
    fun buildDispatchJs(protoJson: String): String =
        "window.dispatchEvent(new MessageEvent('message', { data: ${JSONObject.quote(protoJson)} }))"
}
