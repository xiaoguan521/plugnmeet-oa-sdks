package com.plugnmeet.sdk.service

import android.content.Context
import android.content.Intent
import android.util.Log
import io.livekit.android.AudioOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.participant.VideoTrackPublishDefaults
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.screencapture.ScreenCaptureParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Manages the native LiveKit publish-only twin connection for Hybrid WebView meetings.
 * Handles hardware-accelerated H.264 camera publishing, microphone, optional E2EE, and
 * system MediaProjection screen sharing.
 */
class LiveKitPublisherManager {

    companion object {
        private const val TAG = "PlugNmeetLiveKit"
    }

    interface Callbacks {
        fun onConnected() {}
        fun onDisconnected(reason: String?) {}
        fun onError(error: Throwable) {}
        fun onLocalTrackPublished(source: Track.Source) {}
        fun onLocalTrackUnpublished(source: Track.Source) {}
        fun onLocalTrackMuted(source: Track.Source, muted: Boolean) {}
    }

    private var room: Room? = null
    private var eventsJob: Job? = null
    private var callbacks: Callbacks? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun setCallbacks(callbacks: Callbacks?) {
        this.callbacks = callbacks
    }

    fun isScreenSharePublished(): Boolean =
        room?.localParticipant?.getTrackPublication(Track.Source.SCREEN_SHARE) != null

    suspend fun connect(
        appContext: Context,
        url: String,
        token: String,
        e2eeKey: String? = null
    ) {
        if (room != null) {
            release()
        }

        val e2eeOptions = if (!e2eeKey.isNullOrEmpty()) {
            E2EEOptions(sharedKey = e2eeKey)
        } else {
            null
        }

        val lkRoom = LiveKit.create(
            appContext = appContext.applicationContext,
            options = RoomOptions(
                e2eeOptions = e2eeOptions,
                videoTrackPublishDefaults = VideoTrackPublishDefaults(
                    videoCodec = "h264"
                )
            ),
            overrides = LiveKitOverrides(
                audioOptions = AudioOptions()
            )
        )
        room = lkRoom

        eventsJob?.cancel()
        eventsJob = scope.launch {
            lkRoom.events.collect { event ->
                when (event) {
                    is RoomEvent.Connected -> callbacks?.onConnected()
                    is RoomEvent.Disconnected -> callbacks?.onDisconnected(event.reason?.toString())
                    is RoomEvent.FailedToConnect -> callbacks?.onError(event.error)
                    is RoomEvent.TrackPublished -> {
                        if (event.participant is LocalParticipant) {
                            callbacks?.onLocalTrackPublished(event.publication.source)
                        }
                    }
                    is RoomEvent.TrackUnpublished -> {
                        if (event.participant is LocalParticipant) {
                            callbacks?.onLocalTrackUnpublished(event.publication.source)
                        }
                    }
                    is RoomEvent.TrackMuted -> {
                        if (event.participant is LocalParticipant) {
                            callbacks?.onLocalTrackMuted(event.publication.source, true)
                        }
                    }
                    is RoomEvent.TrackUnmuted -> {
                        if (event.participant is LocalParticipant) {
                            callbacks?.onLocalTrackMuted(event.publication.source, false)
                        }
                    }
                    else -> Unit
                }
            }
        }

        try {
            lkRoom.connect(url = url, token = token)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect to LiveKit", e)
            callbacks?.onError(e)
            throw e
        }
    }

    suspend fun enableMic() {
        val r = room ?: throw IllegalStateException("媒体连接尚未就绪")
        r.localParticipant.setMicrophoneEnabled(true)
    }

    suspend fun disableMic() {
        val r = room ?: return
        val pub = r.localParticipant.getTrackPublication(Track.Source.MICROPHONE)
        val track = pub?.track
        if (track != null) {
            r.localParticipant.unpublishTrack(track)
        } else {
            r.localParticipant.setMicrophoneEnabled(false)
        }
    }

    suspend fun muteMic() {
        room?.localParticipant?.setMicrophoneEnabled(false)
    }

    suspend fun unmuteMic() {
        room?.localParticipant?.setMicrophoneEnabled(true)
    }

    suspend fun enableWebcam() {
        val r = room ?: throw IllegalStateException("媒体连接尚未就绪")
        r.localParticipant.setCameraEnabled(true)
    }

    suspend fun disableWebcam() {
        val r = room ?: return
        val pub = r.localParticipant.getTrackPublication(Track.Source.CAMERA)
        val track = pub?.track
        if (track != null) {
            r.localParticipant.unpublishTrack(track)
        } else {
            r.localParticipant.setCameraEnabled(false)
        }
    }

    suspend fun muteWebcam() {
        room?.localParticipant?.setCameraEnabled(false)
    }

    suspend fun unmuteWebcam() {
        room?.localParticipant?.setCameraEnabled(true)
    }

    suspend fun enableScreenShare(mediaProjectionData: Intent) {
        val r = room ?: throw IllegalStateException("媒体连接尚未就绪")
        if (isScreenSharePublished()) return
        r.localParticipant.setScreenShareEnabled(true, ScreenCaptureParams(mediaProjectionData))
    }

    suspend fun disableScreenShare() {
        val r = room ?: return
        if (!isScreenSharePublished()) return
        r.localParticipant.setScreenShareEnabled(false)
    }

    fun release() {
        eventsJob?.cancel()
        eventsJob = null
        try {
            room?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Release LiveKit room error", e)
        }
        room = null
    }

    fun destroy() {
        release()
        scope.cancel()
    }
}
