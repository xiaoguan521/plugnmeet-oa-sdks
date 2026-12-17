package com.plugnmeet.sdk.service

import android.Manifest
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.twilio.audioswitch.AudioDevice
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.participant.VideoTrackPublishDefaults
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.screencapture.ScreenCaptureParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.ScreenCapturerAndroid
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * Manages the native LiveKit publish-only twin connection for Hybrid WebView meetings.
 * Handles hardware-accelerated H.264 camera publishing (front/back switching), microphone,
 * Bluetooth/speaker/earpiece audio routing, optional E2EE, and system MediaProjection
 * screen sharing with Android 10+ internal application audio capture.
 */
class LiveKitPublisherManager {

    enum class AudioRouteType {
        BLUETOOTH,
        WIRED_HEADSET,
        SPEAKER,
        EARPIECE,
        OTHER
    }

    data class AudioDeviceOption(
        val index: Int,
        val label: String,
        val shortLabel: String,
        val type: AudioRouteType,
        val selected: Boolean
    )

    companion object {
        private const val TAG = "PlugNmeetLiveKit"
        private const val CONNECT_WAIT_TIMEOUT_MS = 18_000L

        /**
         * Prefer IPv4 addresses ahead of IPv6 so corporate/home WiFi networks with broken IPv6 RA
         * do not stall for 5–10s before falling back to IPv4.
         */
        private val preferIpv4Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val all = Dns.SYSTEM.lookup(hostname)
                val ipv4 = all.filterIsInstance<Inet4Address>()
                if (ipv4.isEmpty()) return all
                val others = all.filterNot { it is Inet4Address }
                return ipv4 + others
            }
        }

        private fun buildOptimizedOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .dns(preferIpv4Dns)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        private fun formatFriendlyError(e: Throwable): String {
            return when (e) {
                is TimeoutCancellationException, is SocketTimeoutException ->
                    "网络响应超时，请检查当前 WiFi 或移动网络后重试"
                else -> {
                    val raw = e.message.orEmpty()
                    if (raw.contains("Timed out", ignoreCase = true)) {
                        "网络响应超时，请检查当前 WiFi 或移动网络后重试"
                    } else {
                        raw.ifBlank { e.javaClass.simpleName }
                    }
                }
            }
        }

        /**
         * LiveKit Android SDK appends `/rtc` directly to the provided URL without trimming
         * trailing slashes (unlike livekit-client JS). Strip trailing `/` and accidental `/rtc`
         * suffix so reverse proxies like `/livekit/` never receive `//rtc` or `/rtc/rtc`.
         */
        @JvmStatic
        fun normalizeLiveKitUrl(rawUrl: String): String {
            var cleaned = rawUrl.trim()
            while (cleaned.endsWith("/")) {
                cleaned = cleaned.dropLast(1)
            }
            if (cleaned.endsWith("/rtc", ignoreCase = true)) {
                cleaned = cleaned.dropLast(4)
                while (cleaned.endsWith("/")) {
                    cleaned = cleaned.dropLast(1)
                }
            }
            return cleaned
        }

        /**
         * Return host + path without query/credentials for safe diagnostic logs.
         */
        @JvmStatic
        fun redactUrlForLog(rawUrl: String): String {
            val idx = rawUrl.indexOf('?')
            return if (idx >= 0) rawUrl.substring(0, idx) else rawUrl
        }

        private fun formatAudioDevice(device: AudioDevice, index: Int, selected: Boolean): AudioDeviceOption {
            return when (device) {
                is AudioDevice.BluetoothHeadset -> {
                    val raw = device.name.trim()
                    val label = if (raw.isNotEmpty() && !raw.equals("Bluetooth", ignoreCase = true)) {
                        "蓝牙 · $raw"
                    } else {
                        "蓝牙耳机"
                    }
                    AudioDeviceOption(index, label, "蓝牙", AudioRouteType.BLUETOOTH, selected)
                }
                is AudioDevice.WiredHeadset ->
                    AudioDeviceOption(index, "有线耳机", "耳机", AudioRouteType.WIRED_HEADSET, selected)
                is AudioDevice.Speakerphone ->
                    AudioDeviceOption(index, "手机扬声器", "扬声器", AudioRouteType.SPEAKER, selected)
                is AudioDevice.Earpiece ->
                    AudioDeviceOption(index, "手机听筒", "听筒", AudioRouteType.EARPIECE, selected)
                else ->
                    AudioDeviceOption(index, device.name.ifBlank { "音频设备" }, "音频", AudioRouteType.OTHER, selected)
            }
        }
    }

    interface Callbacks {
        fun onConnected() {}
        fun onDisconnected(reason: String?) {}
        fun onError(error: Throwable) {}
        fun onLocalTrackPublished(source: Track.Source) {}
        fun onLocalTrackUnpublished(source: Track.Source) {}
        fun onLocalTrackMuted(source: Track.Source, muted: Boolean) {}
        fun onAudioDevicesChanged(devices: List<AudioDeviceOption>, selected: AudioDeviceOption?) {}
        fun onCameraStateChanged(active: Boolean, position: CameraPosition) {}
        fun onScreenShareStateChanged(active: Boolean, audioCaptureAvailable: Boolean, audioEnabled: Boolean) {}
        fun onScreenShareResumeSuggested() {}
        fun onLog(message: String) {}
    }

    private var room: Room? = null
    @Volatile
    internal var connectedParticipantSid: String? = null
        private set
    private var audioSwitchHandler: AudioSwitchHandler? = null
    private var audioChangeListener: ((List<AudioDevice>, AudioDevice?) -> Unit)? = null
    private var eventsJob: Job? = null
    private var callbacks: Callbacks? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val connectMutex = Mutex()

    @Volatile
    private var connectDeferred: CompletableDeferred<Result<Unit>>? = null
    @Volatile
    private var lastConnectError: String? = null

    private var lastAppContext: Context? = null
    private var lastUrl: String = ""
    private var lastToken: String = ""
    private var lastE2eeKey: String? = null

    // Track user-facing mic/camera/screen-audio states for seamless mixing & UI controls
    @Volatile
    private var userMicPublished = false
    @Volatile
    private var userMicMuted = false
    @Volatile
    private var cameraActive = false
    @Volatile
    private var currentCameraPosition: CameraPosition = CameraPosition.FRONT
    @Volatile
    private var screenShareAudioTrack: LocalAudioTrack? = null
    @Volatile
    private var screenShareAudioAvailable = false
    @Volatile
    private var shouldSuggestResumeScreenShare = false

    private val screenAudioController = ScreenAudioCaptureController(
        shouldPreserveMicAudio = { userMicPublished && !userMicMuted },
        onLog = { msg -> callbacks?.onLog(msg) }
    )

    fun setCallbacks(callbacks: Callbacks?) {
        this.callbacks = callbacks
    }

    fun isScreenSharePublished(): Boolean =
        room?.localParticipant?.getTrackPublication(Track.Source.SCREEN_SHARE) != null

    fun isScreenShareAudioEnabled(): Boolean =
        screenShareAudioAvailable && screenAudioController.isAudioEnabled()

    fun isCameraActive(): Boolean = cameraActive

    fun getCameraPosition(): CameraPosition = currentCameraPosition

    fun currentRoomState(): String = room?.state?.name ?: "NULL"

    fun getAvailableAudioDevices(): List<AudioDeviceOption> {
        val handler = audioSwitchHandler ?: return emptyList()
        val selected = handler.selectedAudioDevice
        return handler.availableAudioDevices.mapIndexed { idx, dev ->
            formatAudioDevice(dev, idx, dev == selected)
        }
    }

    fun getSelectedAudioDevice(): AudioDeviceOption? {
        val handler = audioSwitchHandler ?: return null
        val selected = handler.selectedAudioDevice ?: return null
        val idx = handler.availableAudioDevices.indexOf(selected).coerceAtLeast(0)
        return formatAudioDevice(selected, idx, true)
    }

    fun selectAudioDevice(index: Int): Boolean {
        val handler = audioSwitchHandler ?: return false
        val list = handler.availableAudioDevices
        val target = list.getOrNull(index) ?: return false
        return try {
            handler.selectDevice(target)
            callbacks?.onLog("Audio route selected -> ${target.name}")
            notifyAudioDevicesSnapshot()
            true
        } catch (e: Exception) {
            Log.w(TAG, "selectAudioDevice failed", e)
            callbacks?.onLog("Audio route switch failed: ${e.message}")
            false
        }
    }

    /**
     * Re-scans audio devices (e.g., right after Android 12+ BLUETOOTH_CONNECT is granted).
     */
    fun refreshAudioDevices() {
        val handler = audioSwitchHandler ?: return
        try {
            handler.stop()
            handler.start()
            notifyAudioDevicesSnapshot()
        } catch (e: Exception) {
            Log.w(TAG, "refreshAudioDevices failed", e)
        }
    }

    private fun notifyAudioDevicesSnapshot() {
        val options = getAvailableAudioDevices()
        val selected = options.firstOrNull { it.selected } ?: getSelectedAudioDevice()
        callbacks?.onAudioDevicesChanged(options, selected)
    }

    suspend fun connect(
        appContext: Context,
        url: String,
        token: String,
        e2eeKey: String? = null
    ) {
        val normalizedUrl = normalizeLiveKitUrl(url)
        if (normalizedUrl.isEmpty() || token.isBlank()) {
            throw IllegalArgumentException("媒体服务器地址或原生令牌为空")
        }

        val deferred = CompletableDeferred<Result<Unit>>()
        connectMutex.withLock {
            connectDeferred = deferred
            lastConnectError = null
            lastAppContext = appContext.applicationContext
            lastUrl = normalizedUrl
            lastToken = token
            lastE2eeKey = e2eeKey

            if (room != null) {
                releaseInternal()
            }

            val e2eeOptions = if (!e2eeKey.isNullOrEmpty()) {
                E2EEOptions(sharedKey = e2eeKey)
            } else {
                null
            }

            callbacks?.onLog("LK connect -> ${redactUrlForLog(normalizedUrl)} (e2ee=${e2eeOptions != null})")

            val handler = AudioSwitchHandler(appContext.applicationContext).apply {
                preferredDeviceList = listOf(
                    AudioDevice.BluetoothHeadset::class.java,
                    AudioDevice.WiredHeadset::class.java,
                    AudioDevice.Speakerphone::class.java,
                    AudioDevice.Earpiece::class.java
                )
            }
            val listener: (List<AudioDevice>, AudioDevice?) -> Unit = { _, _ ->
                notifyAudioDevicesSnapshot()
            }
            handler.registerAudioDeviceChangeListener(listener)
            audioSwitchHandler = handler
            audioChangeListener = listener

            val lkRoom = LiveKit.create(
                appContext = appContext.applicationContext,
                options = RoomOptions(
                    e2eeOptions = e2eeOptions,
                    videoTrackPublishDefaults = VideoTrackPublishDefaults(
                        videoCodec = "h264"
                    )
                ),
                overrides = LiveKitOverrides(
                    okHttpClient = buildOptimizedOkHttpClient(),
                    audioOptions = AudioOptions(
                        audioHandler = handler
                    )
                )
            )

            eventsJob?.cancel()
            eventsJob = scope.launch {
                lkRoom.events.collect { event ->
                    when (event) {
                        is RoomEvent.Connected -> {
                            connectedParticipantSid = lkRoom.localParticipant.sid.value
                            callbacks?.onLog("LK event: Connected")
                            callbacks?.onConnected()
                            notifyAudioDevicesSnapshot()
                        }
                        is RoomEvent.Reconnecting -> {
                            // Keep active screen share & app audio alive during transient network switches
                            callbacks?.onLog("LK event: Reconnecting (keeping active tracks)")
                        }
                        is RoomEvent.Reconnected -> {
                            connectedParticipantSid = lkRoom.localParticipant.sid.value
                            callbacks?.onLog("LK event: Reconnected")
                            callbacks?.onConnected()
                            notifyAudioDevicesSnapshot()
                        }
                        is RoomEvent.Disconnected -> {
                            connectedParticipantSid = null
                            val wasSharing = isScreenSharePublished() || screenAudioController.isRunning()
                            if (wasSharing) {
                                shouldSuggestResumeScreenShare = true
                            }
                            callbacks?.onLog("LK event: Disconnected (${event.reason}, wasSharing=$wasSharing)")
                            callbacks?.onDisconnected(event.reason?.toString())
                        }
                        is RoomEvent.FailedToConnect -> {
                            callbacks?.onLog("LK event: FailedToConnect (${formatFriendlyError(event.error)})")
                            callbacks?.onError(IllegalStateException(formatFriendlyError(event.error), event.error))
                        }
                        is RoomEvent.TrackPublished -> {
                            if (event.participant is LocalParticipant) {
                                callbacks?.onLog("LK local track published: ${event.publication.source}")
                                callbacks?.onLocalTrackPublished(event.publication.source)
                            }
                        }
                        is RoomEvent.TrackUnpublished -> {
                            if (event.participant is LocalParticipant) {
                                callbacks?.onLog("LK local track unpublished: ${event.publication.source}")
                                if (event.publication.source == Track.Source.SCREEN_SHARE) {
                                    stopScreenShareAudioInternal()
                                }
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
                // Native twin token has publish-only grant (canSubscribe=false); autoSubscribe MUST be false.
                // Retry once automatically on transient WiFi handshake timeout before surfacing an error.
                val startMs = System.currentTimeMillis()
                var lastErr: Exception? = null
                for (attempt in 1..2) {
                    try {
                        lkRoom.connect(
                            url = normalizedUrl,
                            token = token,
                            options = ConnectOptions(autoSubscribe = false)
                        )
                        lastErr = null
                        break
                    } catch (e: Exception) {
                        lastErr = e
                        callbacks?.onLog("LK connect attempt $attempt/2 failed (${System.currentTimeMillis() - startMs}ms): ${e.message ?: e.javaClass.simpleName}")
                        if (attempt < 2) {
                            delay(600L)
                        }
                    }
                }
                if (lastErr != null) {
                    throw lastErr
                }
                room = lkRoom
                lastConnectError = null
                val elapsed = System.currentTimeMillis() - startMs
                callbacks?.onLog("LK connected ok in ${elapsed}ms (state=${lkRoom.state})")
                notifyAudioDevicesSnapshot()
                deferred.complete(Result.success(Unit))
                if (shouldSuggestResumeScreenShare) {
                    shouldSuggestResumeScreenShare = false
                    callbacks?.onScreenShareResumeSuggested()
                }
            } catch (e: Exception) {
                val friendly = formatFriendlyError(e)
                lastConnectError = friendly
                Log.e(TAG, "Failed to connect to LiveKit ($normalizedUrl)", e)
                callbacks?.onLog("LK connect failed: $friendly")
                eventsJob?.cancel()
                eventsJob = null
                cleanupAudioHandler()
                try {
                    lkRoom.release()
                } catch (_: Exception) {
                }
                room = null
                val wrapped = IllegalStateException(friendly, e)
                deferred.complete(Result.failure(wrapped))
                callbacks?.onError(wrapped)
                throw wrapped
            }
        }
    }

    /**
     * Wait for an in-flight connection or attempt a single reconnect if disconnected,
     * ensuring media publish calls never silently execute against a disconnected Room.
     */
    private suspend fun ensureConnected(): Room {
        val pending = connectDeferred
        if (pending != null && !pending.isCompleted) {
            callbacks?.onLog("Waiting for in-flight LK connect...")
            val waitRes = withTimeoutOrNull(CONNECT_WAIT_TIMEOUT_MS) { pending.await() }
            if (waitRes == null) {
                throw IllegalStateException("原生媒体连接超时，请稍后重试")
            }
            waitRes.exceptionOrNull()?.let { err ->
                throw IllegalStateException("原生媒体连接失败：${err.message ?: err.javaClass.simpleName}", err)
            }
        }

        val current = room
        if (current != null && current.state == Room.State.CONNECTED) {
            return current
        }

        val ctx = lastAppContext
        if (ctx != null && lastUrl.isNotEmpty() && lastToken.isNotEmpty()) {
            callbacks?.onLog("LK not connected (state=${currentRoomState()}), retrying connect...")
            connect(ctx, lastUrl, lastToken, lastE2eeKey)
            val reconnected = room
            if (reconnected != null && reconnected.state == Room.State.CONNECTED) {
                return reconnected
            }
        }

        val reason = lastConnectError?.let { "（$it）" }.orEmpty()
        throw IllegalStateException("原生媒体尚未连接 (state=${currentRoomState()})$reason")
    }

    suspend fun enableMic() {
        val r = ensureConnected()
        val ok = r.localParticipant.setMicrophoneEnabled(true)
        callbacks?.onLog("enableMic -> $ok (state=${r.state})")
        if (!ok) {
            throw IllegalStateException("开启麦克风推流失败 (state=${r.state})")
        }
        userMicPublished = true
        userMicMuted = false
        // If screen share audio is active on a temporary track, hand mixing over to the mic track.
        if (screenAudioController.isRunning()) {
            attachScreenAudioCallbackToActiveTrack(r)
            unpublishTempScreenAudioTrack(r)
        }
        notifyAudioDevicesSnapshot()
    }

    suspend fun disableMic() {
        val r = room ?: return
        userMicPublished = false
        userMicMuted = false
        // If screen share audio is still active, spin up a dedicated SCREEN_SHARE_AUDIO track first.
        if (screenAudioController.isRunning() && screenAudioController.isAudioEnabled()) {
            ensureTempScreenAudioTrackPublished(r)
        }
        val pub = r.localParticipant.getTrackPublication(Track.Source.MICROPHONE)
        val track = pub?.track
        if (track != null) {
            if (track is LocalAudioTrack && !screenAudioController.isRunning()) {
                track.setAudioBufferCallback(null)
            }
            r.localParticipant.unpublishTrack(track)
        } else {
            r.localParticipant.setMicrophoneEnabled(false)
        }
        callbacks?.onLog("disableMic done")
    }

    suspend fun muteMic() {
        val r = ensureConnected()
        userMicMuted = true
        // When screen share audio is actively mixed via the mic audio pipeline, keep the underlying
        // WebRTC track enabled while ScreenAudioCaptureController zeroes out the microphone voice.
        if (screenAudioController.isRunning() && screenAudioController.isAudioEnabled()) {
            callbacks?.onLog("muteMic -> soft-muted (preserving screen app audio)")
            return
        }
        val ok = r.localParticipant.setMicrophoneEnabled(false)
        callbacks?.onLog("muteMic -> $ok")
    }

    suspend fun unmuteMic() {
        val r = ensureConnected()
        userMicMuted = false
        val ok = r.localParticipant.setMicrophoneEnabled(true)
        callbacks?.onLog("unmuteMic -> $ok")
        if (!ok) {
            throw IllegalStateException("取消静音失败 (state=${r.state})")
        }
        if (screenAudioController.isRunning()) {
            attachScreenAudioCallbackToActiveTrack(r)
        }
    }

    suspend fun enableWebcam() {
        val r = ensureConnected()
        val ok = r.localParticipant.setCameraEnabled(true)
        callbacks?.onLog("enableWebcam -> $ok (state=${r.state})")
        if (!ok) {
            throw IllegalStateException("开启摄像头推流失败 (state=${r.state})")
        }
        cameraActive = true
        // Honor user's previously chosen camera facing if it was BACK
        if (currentCameraPosition == CameraPosition.BACK) {
            val track = r.localParticipant.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack
            try {
                track?.switchCamera(position = CameraPosition.BACK)
            } catch (_: Exception) {
            }
        }
        callbacks?.onCameraStateChanged(true, currentCameraPosition)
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
        cameraActive = false
        callbacks?.onCameraStateChanged(false, currentCameraPosition)
        callbacks?.onLog("disableWebcam done")
    }

    suspend fun muteWebcam() {
        val r = ensureConnected()
        val ok = r.localParticipant.setCameraEnabled(false)
        cameraActive = false
        callbacks?.onCameraStateChanged(false, currentCameraPosition)
        callbacks?.onLog("muteWebcam -> $ok")
    }

    suspend fun unmuteWebcam() {
        val r = ensureConnected()
        val ok = r.localParticipant.setCameraEnabled(true)
        callbacks?.onLog("unmuteWebcam -> $ok")
        if (!ok) {
            throw IllegalStateException("恢复摄像头失败 (state=${r.state})")
        }
        cameraActive = true
        callbacks?.onCameraStateChanged(true, currentCameraPosition)
    }

    /**
     * Switch active local camera between FRONT and BACK without unpublishing the video track.
     */
    fun switchCamera(): CameraPosition? {
        val r = room ?: return null
        val track = r.localParticipant.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack
            ?: return null
        val next = if (currentCameraPosition == CameraPosition.FRONT) {
            CameraPosition.BACK
        } else {
            CameraPosition.FRONT
        }
        return try {
            track.switchCamera(position = next)
            currentCameraPosition = next
            callbacks?.onCameraStateChanged(true, next)
            callbacks?.onLog("switchCamera -> $next")
            next
        } catch (e: Exception) {
            Log.w(TAG, "switchCamera failed", e)
            callbacks?.onLog("switchCamera failed: ${e.message}")
            null
        }
    }

    suspend fun enableScreenShare(
        mediaProjectionData: Intent,
        notificationId: Int? = null,
        notification: Notification? = null,
        onStop: (() -> Unit)? = null
    ) {
        val r = ensureConnected()
        if (isScreenSharePublished()) return
        val params = ScreenCaptureParams(
            mediaProjectionPermissionResultData = mediaProjectionData,
            notificationId = notificationId,
            notification = notification,
            onStop = {
                stopScreenShareAudioInternal()
                onStop?.invoke()
            }
        )
        val ok = r.localParticipant.setScreenShareEnabled(true, params)
        callbacks?.onLog("enableScreenShare -> $ok (state=${r.state})")
        if (!ok) {
            throw IllegalStateException("启动屏幕共享推流失败 (state=${r.state})")
        }

        // Automatically capture internal app playback audio on Android 10+ if RECORD_AUDIO is granted.
        val startedAudio = tryStartScreenShareAudio(r)
        callbacks?.onScreenShareStateChanged(
            active = true,
            audioCaptureAvailable = startedAudio,
            audioEnabled = startedAudio && screenAudioController.isAudioEnabled()
        )
    }

    suspend fun disableScreenShare() {
        shouldSuggestResumeScreenShare = false
        val r = room ?: return
        stopScreenShareAudioInternal()
        if (isScreenSharePublished()) {
            r.localParticipant.setScreenShareEnabled(false)
        }
        callbacks?.onLog("disableScreenShare done")
    }

    /**
     * Toggle internal application audio sharing while screen sharing is active.
     */
    suspend fun setScreenShareAudioEnabled(enabled: Boolean) {
        if (!isScreenSharePublished() || !screenShareAudioAvailable) return
        screenAudioController.setAudioEnabled(enabled)
        val r = room
        if (r != null) {
            if (!enabled) {
                unpublishTempScreenAudioTrack(r)
                if (userMicPublished && userMicMuted) {
                    r.localParticipant.setMicrophoneEnabled(false)
                }
            } else {
                if (userMicPublished) {
                    if (userMicMuted) {
                        r.localParticipant.setMicrophoneEnabled(true)
                    }
                    attachScreenAudioCallbackToActiveTrack(r)
                } else {
                    ensureTempScreenAudioTrackPublished(r)
                }
            }
        }
        callbacks?.onScreenShareStateChanged(
            active = isScreenSharePublished(),
            audioCaptureAvailable = screenShareAudioAvailable,
            audioEnabled = enabled
        )
    }

    private suspend fun tryStartScreenShareAudio(r: Room): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            screenShareAudioAvailable = false
            return false
        }
        val ctx = lastAppContext
        if (ctx != null &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            callbacks?.onLog("Skip screen audio: RECORD_AUDIO not granted")
            screenShareAudioAvailable = false
            return false
        }

        val screenTrack = r.localParticipant.getTrackPublication(Track.Source.SCREEN_SHARE)?.track as? LocalVideoTrack
        val projection = (screenTrack?.capturer as? ScreenCapturerAndroid)?.mediaProjection
        if (projection == null) {
            callbacks?.onLog("Skip screen audio: MediaProjection handle unavailable")
            screenShareAudioAvailable = false
            return false
        }

        val started = screenAudioController.start(projection)
        if (!started) {
            screenShareAudioAvailable = false
            return false
        }

        screenShareAudioAvailable = true
        if (userMicPublished) {
            if (userMicMuted) {
                // Keep audio pipeline running while ScreenAudioCaptureController mutes mic voice
                r.localParticipant.setMicrophoneEnabled(true)
            }
            attachScreenAudioCallbackToActiveTrack(r)
        } else {
            ensureTempScreenAudioTrackPublished(r)
        }
        return true
    }

    private fun attachScreenAudioCallbackToActiveTrack(r: Room) {
        val micTrack = r.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
        micTrack?.setAudioBufferCallback(screenAudioController)
    }

    private suspend fun ensureTempScreenAudioTrackPublished(r: Room) {
        if (screenShareAudioTrack != null) {
            screenShareAudioTrack?.setAudioBufferCallback(screenAudioController)
            return
        }
        try {
            // Disable voice DSP (NS/AEC/AGC) so music & media audio stay clean and undistorted
            val audioTrack = r.localParticipant.createAudioTrack(
                name = "screen_share_audio",
                options = LocalAudioTrackOptions(
                    noiseSuppression = false,
                    echoCancellation = false,
                    autoGainControl = false,
                    highPassFilter = false,
                    typingNoiseDetection = false
                )
            )
            audioTrack.setAudioBufferCallback(screenAudioController)
            val published = r.localParticipant.publishAudioTrack(
                track = audioTrack,
                options = AudioTrackPublishOptions(
                    name = "screen_share_audio",
                    source = Track.Source.SCREEN_SHARE_AUDIO
                )
            )
            if (published) {
                screenShareAudioTrack = audioTrack
                callbacks?.onLog("Published dedicated SCREEN_SHARE_AUDIO track")
            } else {
                audioTrack.setAudioBufferCallback(null)
                audioTrack.stop()
                callbacks?.onLog("Failed to publish SCREEN_SHARE_AUDIO track")
            }
        } catch (e: Exception) {
            Log.w(TAG, "ensureTempScreenAudioTrackPublished failed", e)
            callbacks?.onLog("SCREEN_SHARE_AUDIO publish error: ${e.message}")
        }
    }

    private fun unpublishTempScreenAudioTrack(r: Room) {
        val track = screenShareAudioTrack ?: return
        screenShareAudioTrack = null
        try {
            track.setAudioBufferCallback(null)
            r.localParticipant.unpublishTrack(track)
        } catch (e: Exception) {
            Log.w(TAG, "unpublishTempScreenAudioTrack error", e)
        }
    }

    private fun stopScreenShareAudioInternal() {
        screenAudioController.stop()
        screenShareAudioAvailable = false
        val r = room
        if (r != null) {
            val micTrack = r.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
            micTrack?.setAudioBufferCallback(null)
            unpublishTempScreenAudioTrack(r)
            // If user had muted mic while sharing audio, now apply true hardware mute
            if (userMicPublished && userMicMuted) {
                scope.launch {
                    try {
                        r.localParticipant.setMicrophoneEnabled(false)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        callbacks?.onScreenShareStateChanged(active = false, audioCaptureAvailable = false, audioEnabled = false)
    }

    private fun cleanupAudioHandler() {
        val h = audioSwitchHandler
        val l = audioChangeListener
        if (h != null && l != null) {
            try {
                h.unregisterAudioDeviceChangeListener(l)
            } catch (_: Exception) {
            }
        }
        audioSwitchHandler = null
        audioChangeListener = null
    }

    private fun releaseInternal() {
        connectedParticipantSid = null
        screenAudioController.stop()
        screenShareAudioAvailable = false
        screenShareAudioTrack = null
        userMicPublished = false
        userMicMuted = false
        cameraActive = false
        eventsJob?.cancel()
        eventsJob = null
        cleanupAudioHandler()
        try {
            room?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Release LiveKit room error", e)
        }
        room = null
    }

    fun release(preserveResumeHint: Boolean = true) {
        // Remember if screen share was active during an unexpected teardown/reconnect so UI can offer 1-tap resume
        if (preserveResumeHint && (isScreenSharePublished() || screenAudioController.isRunning())) {
            shouldSuggestResumeScreenShare = true
        } else if (!preserveResumeHint) {
            shouldSuggestResumeScreenShare = false
        }
        connectDeferred = null
        lastToken = ""
        releaseInternal()
    }

    fun destroy() {
        release(preserveResumeHint = false)
        scope.cancel()
    }
}
