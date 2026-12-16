package com.plugnmeet.sdk

/**
 * Optional lifecycle callbacks for host OA apps observing a meeting session.
 */
interface PlugNmeetListener {
    fun onMeetingOpened(joinUrl: String) {}
    fun onMeetingClosed(reason: String) {}
    fun onMeetingError(message: String, context: String?) {}
    fun onMeetingLog(tag: String, message: String) {}
}
