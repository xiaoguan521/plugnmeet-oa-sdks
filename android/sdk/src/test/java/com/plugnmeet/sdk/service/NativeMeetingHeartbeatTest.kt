package com.plugnmeet.sdk.service

import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NativeMeetingHeartbeatTest {
    @Test
    fun rejectsUnauthenticatedAndInvalidMeetingPages() {
        assertNull(HeartbeatSession.fromPage("http://meeting.test/?access_token=secret", "PA_valid"))
        assertNull(HeartbeatSession.fromPage("https://meeting.test/", "PA_valid"))
        assertNull(HeartbeatSession.fromPage("https://meeting.test/?access_token=secret", "old"))
        assertNull(HeartbeatSession.fromPage("https://meeting.test/?access_token=%0d%0a", "PA_valid"))
        assertNull(HeartbeatSession.fromPage("https://user@meeting.test/?access_token=secret", "PA_valid"))
        val session = HeartbeatSession.fromPage("https://meeting.test/?access_token=secret", "PA_valid")
        assertNotNull(session)
        assertEquals("https://meeting.test/api/nativeHeartbeat", session?.endpoint)
    }

    private fun session(token: String = "test-token", sid: String = "PA_active"): HeartbeatSession =
        requireNotNull(HeartbeatSession.fromPage("https://meeting.test:8443/?access_token=$token", sid))

    @Test
    fun tenMinutesWithoutWebViewRenewsTokenAndKeepsRequestsBoundToSameSession() = runBlocking {
        var elapsed = 0L
        var renewals = 0
        var expected = "test-token"
        val active = session()
        NativeMeetingHeartbeat(
            send = { request ->
                assertEquals("POST", request.method)
                assertEquals("https://meeting.test:8443/api/nativeHeartbeat", request.url.toString())
                assertEquals(expected, request.header("Authorization"))
                assertEquals("PA_active", request.header("X-Pnm-Participant-Sid"))
                if (elapsed >= 600_000L) HeartbeatReply(401)
                else if (request.header("X-Pnm-Renew") != null) {
                    expected = "new-${++renewals}"
                    HeartbeatReply(204, expected)
                } else HeartbeatReply(204)
            },
            wait = { elapsed += it }
        ).run(active) { check(!it.contains(expected)) }
        assertEquals(600_000L, elapsed)
        assertEquals(3, renewals)
        val reconnected = session(sid = "PA_reconnected")
        reconnected.inheritRenewal(active)
        assertEquals(expected, reconnected.currentToken)
        val other = session("different")
        other.inheritRenewal(active)
        assertEquals("different", other.currentToken)
    }

    @Test
    fun replacingAndClearingSessionCancelsPendingRequests() = runBlocking {
        val sessions = MutableStateFlow<HeartbeatSession?>(session())
        val events = Channel<String>(Channel.UNLIMITED)
        val worker = NativeMeetingHeartbeat(send = { request ->
            val sid = request.header("X-Pnm-Participant-Sid")
            try {
                events.send("start $sid")
                awaitCancellation()
            } finally {
                events.trySend("stop $sid")
            }
        })
        val job = launch { worker.follow(sessions) {} }
        withTimeout(3000) {
            assertEquals("start PA_active", events.receive())
            sessions.value = session(sid = "PA_new")
            assertEquals("stop PA_active", events.receive())
            assertEquals("start PA_new", events.receive())
            sessions.value = null
            assertEquals("stop PA_new", events.receive())
        }
        job.cancelAndJoin()
    }

    @Test
    fun capsRetryRateAndNeverFollowsOldServerFallback() = runBlocking {
        var attempts = 0
        val delays = mutableListOf<Long>()
        NativeMeetingHeartbeat(
            send = {
                when (++attempts) {
                    1 -> throw IOException("private network error")
                    2 -> HeartbeatReply(429)
                    3 -> HeartbeatReply(503)
                    4 -> HeartbeatReply(200)
                    else -> error("continued after unsupported endpoint")
                }
            },
            wait = { delays.add(it) }
        ).run(session()) { check(!it.contains("private network")) }
        assertEquals(listOf(5000L, 5000L, 15000L), delays)
    }

    @Test
    fun retriesTransientFailureAndStopsOnTerminalSession() = runBlocking {
        val session = requireNotNull(
            HeartbeatSession.fromPage("https://meeting.test/?access_token=test-token", "PA_valid")
        )
        val statuses = ArrayDeque(listOf(503, 204, 409))
        val delays = mutableListOf<Long>()
        val logs = mutableListOf<String>()
        NativeMeetingHeartbeat(
            send = { request ->
                assertEquals("test-token", request.header("Authorization"))
                assertEquals("PA_valid", request.header("X-Pnm-Participant-Sid"))
                HeartbeatReply(statuses.removeFirst())
            },
            wait = { delays.add(it) }
        ).run(session) { logs.add(it) }
        assertEquals(listOf(5_000L, 15_000L), delays)
        assertEquals(0, statuses.size)
        assertEquals("Native heartbeat stopped (status=409)", logs.last())
    }
}
