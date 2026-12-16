package com.plugnmeet.sdk

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.plugnmeet.sdk.ui.PlugNmeetMeetingActivity
import java.lang.ref.WeakReference

/**
 * Main entry point for integrating PlugNmeet Hybrid meetings into native Android OA apps.
 * Fully compatible with both Kotlin and Java callers.
 */
object PlugNmeetSDK {

    @Volatile
    private var listenerRef: WeakReference<PlugNmeetListener>? = null

    /**
     * Register an optional global listener for meeting lifecycle events.
     */
    @JvmStatic
    fun setListener(listener: PlugNmeetListener?) {
        listenerRef = if (listener != null) WeakReference(listener) else null
    }

    /**
     * Launch the full-screen PlugNmeet meeting screen.
     *
     * @param context Activity or Application context
     * @param joinUrl Full meeting join URL (`https://meet.example.com/?access_token=...`)
     * @param options Optional UI/permission/keep-alive configuration
     */
    @JvmStatic
    @JvmOverloads
    fun openMeeting(
        context: Context,
        joinUrl: String,
        options: PlugNmeetOptions = PlugNmeetOptions()
    ) {
        require(PlugNmeetOriginGuard.normalizeOrigin(joinUrl).isNotEmpty()) {
            "PlugNmeetSDK.openMeeting: joinUrl must be a valid http(s) URL"
        }
        val intent = Intent(context, PlugNmeetMeetingActivity::class.java).apply {
            putExtra(PlugNmeetMeetingActivity.EXTRA_JOIN_URL, joinUrl.trim())
            putExtra(PlugNmeetMeetingActivity.EXTRA_OPTIONS, options)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(intent)
    }

    internal fun notifyOpened(joinUrl: String) {
        listenerRef?.get()?.onMeetingOpened(joinUrl)
    }

    internal fun notifyClosed(reason: String) {
        listenerRef?.get()?.onMeetingClosed(reason)
    }

    internal fun notifyError(message: String, context: String?) {
        listenerRef?.get()?.onMeetingError(message, context)
    }

    internal fun notifyLog(tag: String, message: String) {
        listenerRef?.get()?.onMeetingLog(tag, message)
    }
}
