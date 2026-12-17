package com.plugnmeet.sdk.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.plugnmeet.sdk.PlugNmeetSDK
import com.plugnmeet.sdk.ui.PlugNmeetMeetingActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Foreground service keeping audio alive in background and providing a compliant notification
 * builder for LiveKit's built-in ScreenCaptureService on Android 10–15.
 */
class PlugNmeetKeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "plugnmeet_meeting_channel"
        private const val CHANNEL_NAME = "视频会议通知"
        private const val NOTIFICATION_ID = 0x504E4D
        const val SCREEN_SHARE_NOTIFICATION_ID = 0x504E4E

        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_TEXT = "extra_text"
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L // 6h safety cap

        @Volatile
        private var isRunning = false
        @Volatile
        private var lastTitle = "视频会议进行中"
        @Volatile
        private var lastText = "点击返回会议界面"
        // Keep credentials in process memory only. Never include them in an Intent.
        private val heartbeatSession = MutableStateFlow<HeartbeatSession?>(null)

        internal fun setHeartbeat(session: HeartbeatSession?) {
            session?.inheritRenewal(heartbeatSession.value)
            heartbeatSession.value = session
        }

        @JvmStatic
        fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        CHANNEL_NAME,
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        setShowBadge(false)
                    }
                    manager.createNotificationChannel(channel)
                }
            }
        }

        /**
         * Build a valid notification (with required smallIcon & channel) for LiveKit's
         * `ScreenCaptureService` so Android 14/15 / HyperOS never rejects the foreground service.
         */
        @JvmStatic
        fun buildScreenShareNotification(
            context: Context,
            title: String,
            text: String = "正在共享屏幕，点击返回会议"
        ): Notification {
            ensureNotificationChannel(context)
            val returnIntent = Intent(context, PlugNmeetMeetingActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val pendingIntent = PendingIntent.getActivity(context, 1, returnIntent, pendingFlags)

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle(title.ifEmpty { "视频会议进行中" })
                .setContentText(text)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pendingIntent)
                .build()
        }

        @JvmStatic
        fun start(
            context: Context,
            title: String,
            text: String
        ) {
            lastTitle = title.ifEmpty { "视频会议进行中" }
            lastText = text.ifEmpty { "点击返回会议界面" }
            val intent = Intent(context, PlugNmeetKeepAliveService::class.java).apply {
                putExtra(EXTRA_TITLE, lastTitle)
                putExtra(EXTRA_TEXT, lastText)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /**
         * Re-promotes an active keep-alive foreground service so Android 11–15 attaches
         * `FOREGROUND_SERVICE_TYPE_MICROPHONE` once RECORD_AUDIO permission has been granted.
         */
        @JvmStatic
        fun upgradeForMicrophoneIfRunning(context: Context) {
            if (!isRunning) return
            try {
                start(context, lastTitle, lastText)
            } catch (_: Exception) {
                // Ignore if background-start restricted; service stays alive with existing type.
            }
        }

        @JvmStatic
        fun stop(context: Context) {
            setHeartbeat(null)
            isRunning = false
            context.stopService(Intent(context, PlugNmeetKeepAliveService::class.java))
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private val heartbeatScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
        heartbeatScope.launch {
            NativeMeetingHeartbeat().follow(heartbeatSession) { PlugNmeetSDK.notifyLog("Heartbeat", it) }
        }
    }

    private fun acquireWakeLock() {
        try {
            val current = wakeLock
            if (current != null && current.isHeld) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PlugNmeet::MeetingKeepAlive").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (_: Exception) {
            // Ignore if OEM restricts wake locks
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Exception) {
            // Ignore
        } finally {
            wakeLock = null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        acquireWakeLock()
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifEmpty { "视频会议进行中" }
        val text = intent?.getStringExtra(EXTRA_TEXT).orEmpty().ifEmpty { "点击返回会议界面" }

        val notification = buildNotification(title, text)
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val serviceTypes = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPerm ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            else -> 0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceTypes)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        heartbeatScope.cancel()
        setHeartbeat(null)
        releaseWakeLock()
        super.onDestroy()
    }

    private fun buildNotification(title: String, text: String): Notification {
        val returnIntent = Intent(this, PlugNmeetMeetingActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pendingIntent = PendingIntent.getActivity(this, 0, returnIntent, pendingFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(pendingIntent)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
