package com.plugnmeet.sdk

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Pure JVM helper for strict meeting origin validation and JWT session key extraction.
 */
object PlugNmeetOriginGuard {

    @JvmStatic
    fun normalizeOrigin(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return ""
        val trimmed = rawUrl.trim()
        if (trimmed == "*") return "*"
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: return ""
            if (scheme != "http" && scheme != "https") return ""
            val host = uri.host?.lowercase() ?: return ""
            val port = uri.port
            val isDefaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            if (port > 0 && !isDefaultPort) "$scheme://$host:$port" else "$scheme://$host"
        } catch (_: Exception) {
            ""
        }
    }

    @JvmStatic
    fun isOriginAllowed(requestingUrl: String?, allowedOrigins: Set<String>): Boolean {
        if (allowedOrigins.isEmpty()) return false
        if (allowedOrigins.contains("*")) return true
        val origin = normalizeOrigin(requestingUrl)
        return origin.isNotEmpty() && allowedOrigins.contains(origin)
    }

    /**
     * Extract a stable deduplication key from a join URL.
     * Prefers JWT (room_id, user_id/sub) when access_token is present.
     */
    @JvmStatic
    fun buildSessionKey(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return ""
        return try {
            val uri = URI(rawUrl.trim())
            val origin = normalizeOrigin(rawUrl)
            if (origin.isEmpty()) return ""
            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val token = extractQueryParam(uri.rawQuery, "access_token")
            if (!token.isNullOrEmpty()) {
                val claims = decodeJwtPayload(token)
                val roomId = claims?.optString("room_id", "")?.trim().orEmpty()
                val userId = claims?.optString("user_id", "")?.trim().orEmpty()
                    .ifEmpty { claims?.optString("sub", "")?.trim().orEmpty() }
                if (roomId.isNotEmpty() && userId.isNotEmpty()) {
                    return "$origin$path#room=$roomId&user=$userId"
                }
                return "$origin$path?access_token=$token"
            }
            val queryPart = if (!uri.rawQuery.isNullOrEmpty()) "?${uri.rawQuery}" else ""
            "$origin$path$queryPart"
        } catch (_: Exception) {
            ""
        }
    }

    internal fun extractQueryParam(rawQuery: String?, key: String): String? {
        if (rawQuery.isNullOrEmpty()) return null
        for (pair in rawQuery.split("&")) {
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) pair.substring(0, idx) else pair
            if (k == key) {
                val v = if (idx >= 0) pair.substring(idx + 1) else ""
                return URLDecoder.decode(v, StandardCharsets.UTF_8.name())
            }
        }
        return null
    }

    internal fun decodeJwtPayload(token: String): JSONObject? {
        val parts = token.split('.')
        if (parts.size != 3 || parts[1].isEmpty()) return null
        return try {
            val bytes = Base64.getUrlDecoder().decode(parts[1])
            JSONObject(String(bytes, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }
}
