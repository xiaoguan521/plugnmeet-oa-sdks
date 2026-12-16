package com.plugnmeet.sdk

import android.os.Parcel
import android.os.Parcelable

/**
 * Configuration options for opening a PlugNmeet meeting screen on Android.
 * Java callers can construct via {@link Builder}.
 */
data class PlugNmeetOptions(
    val title: String = "视频会议",
    val allowedOrigins: List<String> = emptyList(),
    val enableLeaveConfirm: Boolean = true,
    val keepScreenOn: Boolean = true,
    val enableBackgroundKeepAlive: Boolean = true,
    val openExternalLinks: Boolean = true,
    val debugWebView: Boolean = false,
    val notificationTitle: String = "视频会议进行中",
    val notificationText: String = "点击返回会议界面"
) : Parcelable {

    constructor(parcel: Parcel) : this(
        title = parcel.readString() ?: "视频会议",
        allowedOrigins = parcel.createStringArrayList() ?: emptyList(),
        enableLeaveConfirm = parcel.readByte() != 0.toByte(),
        keepScreenOn = parcel.readByte() != 0.toByte(),
        enableBackgroundKeepAlive = parcel.readByte() != 0.toByte(),
        openExternalLinks = parcel.readByte() != 0.toByte(),
        debugWebView = parcel.readByte() != 0.toByte(),
        notificationTitle = parcel.readString() ?: "视频会议进行中",
        notificationText = parcel.readString() ?: "点击返回会议界面"
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(title)
        parcel.writeStringList(allowedOrigins)
        parcel.writeByte(if (enableLeaveConfirm) 1 else 0)
        parcel.writeByte(if (keepScreenOn) 1 else 0)
        parcel.writeByte(if (enableBackgroundKeepAlive) 1 else 0)
        parcel.writeByte(if (openExternalLinks) 1 else 0)
        parcel.writeByte(if (debugWebView) 1 else 0)
        parcel.writeString(notificationTitle)
        parcel.writeString(notificationText)
    }

    override fun describeContents(): Int = 0

    class Builder {
        private var title: String = "视频会议"
        private var allowedOrigins: List<String> = emptyList()
        private var enableLeaveConfirm: Boolean = true
        private var keepScreenOn: Boolean = true
        private var enableBackgroundKeepAlive: Boolean = true
        private var openExternalLinks: Boolean = true
        private var debugWebView: Boolean = false
        private var notificationTitle: String = "视频会议进行中"
        private var notificationText: String = "点击返回会议界面"

        fun setTitle(title: String) = apply { this.title = title }
        fun setAllowedOrigins(origins: List<String>) = apply { this.allowedOrigins = origins }
        fun setEnableLeaveConfirm(enabled: Boolean) = apply { this.enableLeaveConfirm = enabled }
        fun setKeepScreenOn(enabled: Boolean) = apply { this.keepScreenOn = enabled }
        fun setEnableBackgroundKeepAlive(enabled: Boolean) = apply { this.enableBackgroundKeepAlive = enabled }
        fun setOpenExternalLinks(enabled: Boolean) = apply { this.openExternalLinks = enabled }
        fun setDebugWebView(enabled: Boolean) = apply { this.debugWebView = enabled }
        fun setNotification(title: String, text: String) = apply {
            this.notificationTitle = title
            this.notificationText = text
        }

        fun build(): PlugNmeetOptions = PlugNmeetOptions(
            title = title,
            allowedOrigins = allowedOrigins,
            enableLeaveConfirm = enableLeaveConfirm,
            keepScreenOn = keepScreenOn,
            enableBackgroundKeepAlive = enableBackgroundKeepAlive,
            openExternalLinks = openExternalLinks,
            debugWebView = debugWebView,
            notificationTitle = notificationTitle,
            notificationText = notificationText
        )
    }

    companion object CREATOR : Parcelable.Creator<PlugNmeetOptions> {
        override fun createFromParcel(parcel: Parcel): PlugNmeetOptions = PlugNmeetOptions(parcel)
        override fun newArray(size: Int): Array<PlugNmeetOptions?> = arrayOfNulls(size)
    }
}
