package com.plugnmeet.sdk.service

import com.plugnmeet.sdk.PlugNmeetOriginGuard
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Credentials belong to the final meeting page, never to a JS-supplied destination. */
internal class HeartbeatSession private constructor(
    val endpoint: String,
    val participantSid: String,
    val token: String
) {
    @Volatile
    var currentToken: String = token
        private set

    fun renew(value: String?) {
        if (value != null && validToken(value)) currentToken = value
    }

    fun inheritRenewal(previous: HeartbeatSession?) {
        if (previous != null && previous.endpoint == endpoint && previous.token == token) {
            currentToken = previous.currentToken
        }
    }

    companion object {
        private fun validToken(token: String) = token.length in 1..8192 && token.all { it in '!'..'~' }

        fun fromPage(page: String, sid: String): HeartbeatSession? {
            if (!sid.matches(Regex("PA_[A-Za-z0-9_-]{1,125}"))) return null
            val uri = runCatching { URI(page) }.getOrNull() ?: return null
            val origin = PlugNmeetOriginGuard.normalizeOrigin(page)
            if (!origin.startsWith("https://") || uri.rawUserInfo != null) return null
            val token = runCatching {
                PlugNmeetOriginGuard.extractQueryParam(uri.rawQuery, "access_token")
            }.getOrNull() ?: return null
            if (!validToken(token)) return null
            return HeartbeatSession("$origin/api/nativeHeartbeat", sid, token)
        }
    }
}

internal class HeartbeatReply(val code: Int, val renewedToken: String? = null)

/** One in-flight request per meeting. No WebView timers, NATS sockets or persisted tokens. */
internal class NativeMeetingHeartbeat(
    private val send: suspend (Request) -> HeartbeatReply = ::post,
    private val wait: suspend (Long) -> Unit = { delay(it) }
) {
    suspend fun follow(sessions: Flow<HeartbeatSession?>, log: (String) -> Unit) {
        sessions.collectLatest { session ->
            if (session != null) run(session, log)
        }
    }

    suspend fun run(session: HeartbeatSession, log: (String) -> Unit) {
        var successes = 0
        var failures = 0
        while (currentCoroutineContext().isActive) {
            val request = Request.Builder().url(session.endpoint)
                .header("Authorization", session.currentToken)
                .header("X-Pnm-Participant-Sid", session.participantSid)
                .apply { if (successes >= 12) header("X-Pnm-Renew", "1") }
                .post(ByteArray(0).toRequestBody()).build()
            val reply = try {
                send(request)
            } catch (_: IOException) {
                HeartbeatReply(0)
            }
            when (reply.code) {
                204 -> {
                    if (successes == 0 || failures > 0) log("Native heartbeat acknowledged")
                    failures = 0
                    successes++
                    if (reply.renewedToken != null) {
                        session.renew(reply.renewedToken)
                        successes = 1
                    }
                }
                0, 408, 429, in 500..599 -> {
                    failures++
                    if (failures == 1) log("Native heartbeat unavailable (status=${reply.code}), retrying")
                }
                else -> {
                    // An old server might return its HTML client with HTTP 200.
                    log("Native heartbeat stopped (status=${reply.code})")
                    return
                }
            }
            wait(if (failures in 1..2) 5_000L else 15_000L)
        }
    }

    private companion object {
        val client by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(8, TimeUnit.SECONDS).build()
        }

        suspend fun post(request: Request): HeartbeatReply = suspendCancellableCoroutine { deferred ->
            val call = client.newCall(request)
            deferred.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = deferred.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    response.use { deferred.resume(HeartbeatReply(it.code, it.header("X-Pnm-Token"))) }
                }
            })
        }
    }
}
