package com.plugnmeet.sdk.bridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.plugnmeet.sdk.service.LiveKitPublisherManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Exposed as `window.PnmNative` inside the meeting WebView.
 * Implements both the PlugNmeet Hybrid Native Bridge (`postMessage`) and
 * desktop/mobile close-after-leave synchronization (`closeMeeting`).
 */
class NativeBridge(
    private val appContext: Context,
    private val webView: WebView,
    private val publisher: LiveKitPublisherManager
) {
    companion object {
        private const val TAG = "PlugNmeetNativeBridge"
        const val JS_INTERFACE_NAME = "PnmNative"
    }

    var onRequestPermissions: ((permissions: List<String>, onResult: (Boolean) -> Unit) -> Unit)? = null
    var onScreenShareRequest: (() -> Unit)? = null
    var onSessionTeardown: (() -> Unit)? = null
    var onCloseRequested: (() -> Unit)? = null
    var onErrorReported: ((msg: String, context: String?) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    @Volatile
    private var nativeUserId: String = ""

    fun getNativeUserId(): String = nativeUserId

    @JavascriptInterface
    fun postMessage(rawData: String) {
        val cmd = BridgeProtocol.parseIncoming(rawData) ?: return
        when (cmd) {
            is BridgeProtocol.IncomingCommand.Initialize -> handleInitialize(cmd)
            is BridgeProtocol.IncomingCommand.Publish -> handlePublish(cmd.source)
            is BridgeProtocol.IncomingCommand.Unpublish -> handleUnpublish(cmd.source)
            is BridgeProtocol.IncomingCommand.Mute -> handleMute(cmd.source, cmd.muted)
            is BridgeProtocol.IncomingCommand.HeartbeatPing -> {
                sendRawJson(BridgeProtocol.encodeHeartbeatPong(System.currentTimeMillis()))
            }
            BridgeProtocol.IncomingCommand.Teardown -> handleTeardown()
        }
    }

    /**
     * Called by `plugNmeet-client` after the user confirms Leave/End Meeting so the
     * host Activity closes cleanly without a second prompt.
     */
    @JavascriptInterface
    fun closeMeeting() {
        mainHandler.post {
            onCloseRequested?.invoke()
        }
    }

    private fun handleInitialize(cmd: BridgeProtocol.IncomingCommand.Initialize) {
        if (cmd.livekitUrl.isEmpty() || cmd.token.isEmpty()) {
            sendError("缺少媒体服务器地址或令牌", BridgeProtocol.ACTION_INITIALIZE)
            return
        }
        nativeUserId = cmd.nativeUserId
        scope.launch {
            try {
                val e2eeKey = if (cmd.e2eeEnabled) cmd.e2eeKey else null
                publisher.connect(appContext, cmd.livekitUrl, cmd.token, e2eeKey)
            } catch (e: Exception) {
                Log.e(TAG, "LiveKit connect failed", e)
                sendError(e.message ?: "媒体连接失败", "LiveKit connection")
            }
        }
    }

    private fun handlePublish(source: String) {
        when (source) {
            BridgeProtocol.SOURCE_MIC -> {
                requestPermissionsIfNeeded(listOf(android.Manifest.permission.RECORD_AUDIO)) { granted ->
                    if (!granted) {
                        sendError("未授予麦克风权限，无法开启语音", "Publishing MIC")
                        return@requestPermissionsIfNeeded
                    }
                    scope.launch {
                        try {
                            publisher.enableMic()
                            sendTrackPublished(BridgeProtocol.KIND_AUDIO, BridgeProtocol.SOURCE_MIC)
                        } catch (e: Exception) {
                            sendError(e.message ?: "开启麦克风失败", "Publishing MIC")
                        }
                    }
                }
            }
            BridgeProtocol.SOURCE_WEBCAM -> {
                requestPermissionsIfNeeded(listOf(android.Manifest.permission.CAMERA)) { granted ->
                    if (!granted) {
                        sendError("未授予摄像头权限，无法开启视频", "Publishing WEBCAM")
                        return@requestPermissionsIfNeeded
                    }
                    scope.launch {
                        try {
                            publisher.enableWebcam()
                            sendTrackPublished(BridgeProtocol.KIND_VIDEO, BridgeProtocol.SOURCE_WEBCAM)
                        } catch (e: Exception) {
                            sendError(e.message ?: "开启摄像头失败", "Publishing WEBCAM")
                        }
                    }
                }
            }
            BridgeProtocol.SOURCE_SCREENSHARE -> {
                if (publisher.isScreenSharePublished()) {
                    return
                }
                val launcher = onScreenShareRequest
                if (launcher != null) {
                    mainHandler.post { launcher() }
                } else {
                    sendError("当前容器未配置屏幕共享启动器", "Publishing SCREENSHARE")
                }
            }
        }
    }

    private fun handleUnpublish(source: String) {
        scope.launch {
            try {
                when (source) {
                    BridgeProtocol.SOURCE_MIC -> {
                        publisher.disableMic()
                        sendTrackUnpublished(BridgeProtocol.KIND_AUDIO, BridgeProtocol.SOURCE_MIC)
                    }
                    BridgeProtocol.SOURCE_WEBCAM -> {
                        publisher.disableWebcam()
                        sendTrackUnpublished(BridgeProtocol.KIND_VIDEO, BridgeProtocol.SOURCE_WEBCAM)
                    }
                    BridgeProtocol.SOURCE_SCREENSHARE -> {
                        publisher.disableScreenShare()
                        sendTrackUnpublished(BridgeProtocol.KIND_VIDEO, BridgeProtocol.SOURCE_SCREENSHARE)
                    }
                }
            } catch (e: Exception) {
                sendError(e.message ?: "关闭媒体失败", "Unpublishing $source")
            }
        }
    }

    private fun handleMute(source: String, muted: Boolean) {
        scope.launch {
            try {
                when (source) {
                    BridgeProtocol.SOURCE_MIC -> {
                        if (muted) publisher.muteMic() else publisher.unmuteMic()
                        sendMediaMuted(BridgeProtocol.SOURCE_MIC, muted)
                    }
                    BridgeProtocol.SOURCE_WEBCAM -> {
                        if (muted) publisher.muteWebcam() else publisher.unmuteWebcam()
                        sendMediaMuted(BridgeProtocol.SOURCE_WEBCAM, muted)
                    }
                }
            } catch (e: Exception) {
                sendError(e.message ?: "切换静音状态失败", "Mute $source")
            }
        }
    }

    private fun handleTeardown() {
        scope.launch {
            try {
                publisher.release()
            } finally {
                onSessionTeardown?.invoke()
            }
        }
    }

    private fun requestPermissionsIfNeeded(
        permissions: List<String>,
        onResult: (Boolean) -> Unit
    ) {
        val requester = onRequestPermissions
        if (requester == null) {
            onResult(true)
            return
        }
        mainHandler.post { requester(permissions, onResult) }
    }

    fun sendTrackPublished(kind: String, source: String) {
        sendRawJson(BridgeProtocol.encodeTrackState(true, nativeUserId, kind, source))
    }

    fun sendTrackUnpublished(kind: String, source: String) {
        sendRawJson(BridgeProtocol.encodeTrackState(false, nativeUserId, kind, source))
    }

    fun sendMediaMuted(source: String, muted: Boolean) {
        sendRawJson(BridgeProtocol.encodeMediaMuted(source, muted))
    }

    fun sendError(msg: String, context: String? = null) {
        onErrorReported?.invoke(msg, context)
        sendRawJson(BridgeProtocol.encodeNativeError(msg, context))
    }

    private fun sendRawJson(json: String) {
        val js = BridgeProtocol.buildDispatchJs(json)
        mainHandler.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun destroy() {
        scope.cancel()
    }
}
