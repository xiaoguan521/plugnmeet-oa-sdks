package com.plugnmeet.sdk.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.plugnmeet.sdk.ui.PlugNmeetMeetingActivity

/**
 * Foreground service keeping audio alive in background and satisfying Android 10–15
 * MediaProjection foreground-service requirements.
 */
class PlugNmeetKeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "plugnmeet_meeting_channel"
        private const val CHANNEL_NAME = "视频会议通知"
        private const val NOTIFICATION_ID = 0x504E4D

        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_TEXT = "extra_text"
        private const val EXTRA_WITH_PROJECTION = "extra_with_projection"

        private val projectionLock = Any()
        @Volatile
        private var projectionForegroundReady = false
        private val projectionWaiters = mutableListOf<() -> Unit>()

        @JvmStatic
        fun start(
            context: Context,
            title: String,
            text: String,
            withScreenProjection: Boolean = false
        ) {
            if (!withScreenProjection) {
                synchronized(projectionLock) {
                    projectionForegroundReady = false
                }
            }
            val intent = Intent(context, PlugNmeetKeepAliveService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_WITH_PROJECTION, withScreenProjection)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        @JvmStatic
        fun stop(context: Context) {
            synchronized(projectionLock) {
                projectionForegroundReady = false
                projectionWaiters.clear()
            }
            context.stopService(Intent(context, PlugNmeetKeepAliveService::class.java))
        }

        internal fun onProjectionForegroundReady(callback: () -> Unit) {
            val alreadyReady: Boolean
            synchronized(projectionLock) {
                alreadyReady = projectionForegroundReady
                if (!alreadyReady) {
                    projectionWaiters.add(callback)
                }
            }
            if (alreadyReady) {
                callback()
            }
        }

        private fun notifyProjectionReady() {
            val callbacks: List<() -> Unit>
            synchronized(projectionLock) {
                projectionForegroundReady = true
                callbacks = projectionWaiters.toList()
                projectionWaiters.clear()
            }
            callbacks.forEach { it() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifEmpty { "视频会议进行中" }
        val text = intent?.getStringExtra(EXTRA_TEXT).orEmpty().ifEmpty { "点击返回会议界面" }
        val withProjection = intent?.getBooleanExtra(EXTRA_WITH_PROJECTION, false) ?: false

        val notification = buildNotification(title, text)
        val serviceTypes = resolveForegroundServiceTypes(withProjection)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceTypes)
        if (withProjection) {
            notifyProjectionReady()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        synchronized(projectionLock) {
            projectionForegroundReady = false
            projectionWaiters.clear()
        }
        super.onDestroy()
    }

    private fun resolveForegroundServiceTypes(withProjection: Boolean): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return 0
        }
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (withProjection) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        return types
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
