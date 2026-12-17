package com.plugnmeet.sdk.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import com.plugnmeet.sdk.PlugNmeetOptions
import com.plugnmeet.sdk.PlugNmeetOriginGuard
import com.plugnmeet.sdk.PlugNmeetSDK
import com.plugnmeet.sdk.bridge.BridgeProtocol
import com.plugnmeet.sdk.bridge.NativeBridge
import com.plugnmeet.sdk.service.LiveKitPublisherManager
import com.plugnmeet.sdk.service.HeartbeatSession
import com.plugnmeet.sdk.service.PlugNmeetKeepAliveService
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.Track
import kotlinx.coroutines.launch

/**
 * Full-screen native meeting Activity hosting the PlugNmeet web UI + Hybrid LiveKit publisher.
 * Provides native audio route switching (Bluetooth/Speaker/Earpiece), front/back camera flip,
 * and Android 10+ screen-share application audio toggle via an unobtrusive floating pill.
 */
class PlugNmeetMeetingActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_JOIN_URL = "pnm_extra_join_url"
        const val EXTRA_OPTIONS = "pnm_extra_options"

        private const val INJECT_SDK_MARKER_JS = "window.__PNM_MOBILE_SDK__ = true;"
        private const val PROBE_CLOSE_JS = """(function(){
          try {
            if (window.__PNM_ALLOW_WINDOW_CLOSE__) return 'allow-direct';
            var ev = new CustomEvent('pnm:request-close', { cancelable: true });
            return window.dispatchEvent(ev) ? 'unhandled' : 'handled';
          } catch (e) {
            return 'unhandled';
          }
        })()"""
    }

    private lateinit var webView: WebView
    private lateinit var options: PlugNmeetOptions
    private var joinUrl: String = ""
    private var currentSessionKey: String = ""

    // Floating native controls pill (audio route / camera flip / screen-share app audio)
    private lateinit var nativeControlsPill: LinearLayout
    private lateinit var btnAudioRoute: TextView
    private lateinit var dividerAfterAudio: View
    private lateinit var btnFlipCamera: TextView
    private lateinit var dividerAfterCamera: View
    private lateinit var btnScreenAudio: TextView

    private val allowedOrigins = mutableSetOf<String>()
    private var explicitAllowList = false
    private var hasCompletedInitialLoad = false

    private val publisher = LiveKitPublisherManager()
    private var nativeBridge: NativeBridge? = null

    private var pendingNativePermissionCallback: ((Boolean) -> Unit)? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingBluetoothAction: (() -> Unit)? = null
    private var isClosing = false
    private var keepAliveStarted = false
    private var closeProbeInFlight = false
    private val mainHandler = Handler(Looper.getMainLooper())

    // Dedicated launcher for Android 13+ notification permission so it never collides with mic/camera requests
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> /* Notification permission is optional for keep-alive audio */ }

    // Dedicated launcher for Android 12+ Bluetooth connect permission
    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            publisher.refreshAudioDevices()
        }
        val action = pendingBluetoothAction
        pendingBluetoothAction = null
        action?.invoke()
    }

    private val nativePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        val cb = pendingNativePermissionCallback
        pendingNativePermissionCallback = null
        cb?.invoke(allGranted)
    }

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        val webReq = pendingWebPermissionRequest
        pendingWebPermissionRequest = null
        if (webReq != null) {
            if (allGranted) {
                webReq.grant(webReq.resources)
            } else {
                webReq.deny()
            }
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val projectionData = result.data!!
            val notification = PlugNmeetKeepAliveService.buildScreenShareNotification(
                context = this,
                title = options.notificationTitle,
                text = "正在共享屏幕，点击返回会议"
            )
            lifecycleScope.launch {
                try {
                    publisher.enableScreenShare(
                        mediaProjectionData = projectionData,
                        notificationId = PlugNmeetKeepAliveService.SCREEN_SHARE_NOTIFICATION_ID,
                        notification = notification,
                        onStop = {
                            nativeBridge?.sendTrackUnpublished(
                                BridgeProtocol.KIND_VIDEO,
                                BridgeProtocol.SOURCE_SCREENSHARE
                            )
                        }
                    )
                    nativeBridge?.sendTrackPublished(
                        BridgeProtocol.KIND_VIDEO,
                        BridgeProtocol.SOURCE_SCREENSHARE
                    )
                } catch (e: Exception) {
                    nativeBridge?.sendTrackUnpublished(
                        BridgeProtocol.KIND_VIDEO,
                        BridgeProtocol.SOURCE_SCREENSHARE
                    )
                    nativeBridge?.sendError(e.message ?: "启动屏幕共享失败", "SCREENSHARE")
                }
            }
        } else {
            nativeBridge?.sendTrackUnpublished(
                BridgeProtocol.KIND_VIDEO,
                BridgeProtocol.SOURCE_SCREENSHARE
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        joinUrl = intent.getStringExtra(EXTRA_JOIN_URL).orEmpty().trim()
        options = readOptionsFromIntent(intent)
        if (PlugNmeetOriginGuard.normalizeOrigin(joinUrl).isEmpty()) {
            PlugNmeetSDK.notifyError("无效的会议地址", "openMeeting")
            finish()
            return
        }

        currentSessionKey = PlugNmeetOriginGuard.buildSessionKey(joinUrl)
        initAllowedOrigins()

        // Android 15 enforces Edge-to-Edge; explicitly configure dark system bars and let container consume insets.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        if (options.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        window.decorView.setBackgroundColor(Color.parseColor("#14161A"))
        title = options.title

        setupWebViewAndBridge()
        setupBackNavigation()

        if (options.enableBackgroundKeepAlive) {
            startKeepAliveIfPermitted()
        }

        PlugNmeetSDK.notifyOpened(joinUrl)
        webView.loadUrl(joinUrl)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextUrl = intent.getStringExtra(EXTRA_JOIN_URL).orEmpty().trim()
        val nextKey = PlugNmeetOriginGuard.buildSessionKey(nextUrl)
        // Same (room_id, user_id) -> keep existing live meeting uninterrupted
        if (nextKey.isNotEmpty() && nextKey == currentSessionKey) {
            return
        }
        if (PlugNmeetOriginGuard.normalizeOrigin(nextUrl).isNotEmpty()) {
            PlugNmeetKeepAliveService.setHeartbeat(null)
            joinUrl = nextUrl
            currentSessionKey = nextKey
            val norm = PlugNmeetOriginGuard.normalizeOrigin(nextUrl)
            if (!explicitAllowList && norm.isNotEmpty()) {
                allowedOrigins.add(norm)
            }
            webView.loadUrl(nextUrl)
        }
    }

    @Suppress("DEPRECATION")
    private fun readOptionsFromIntent(intent: Intent): PlugNmeetOptions {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_OPTIONS, PlugNmeetOptions::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_OPTIONS)
        } ?: PlugNmeetOptions()
    }

    private fun initAllowedOrigins() {
        allowedOrigins.clear()
        explicitAllowList = options.allowedOrigins.isNotEmpty()
        for (raw in options.allowedOrigins) {
            val norm = PlugNmeetOriginGuard.normalizeOrigin(raw)
            if (norm.isNotEmpty()) allowedOrigins.add(norm)
        }
        val initialOrigin = PlugNmeetOriginGuard.normalizeOrigin(joinUrl)
        if (initialOrigin.isNotEmpty()) {
            allowedOrigins.add(initialOrigin)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun buildNativeControlsOverlay(): LinearLayout {
        val pillBg = GradientDrawable().apply {
            setColor(Color.parseColor("#D91E222A"))
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), Color.parseColor("#33FFFFFF"))
        }

        fun makeActionText(initialText: String): TextView = TextView(this).apply {
            text = initialText
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
        }

        fun makeDivider(): View = View(this).apply {
            setBackgroundColor(Color.parseColor("#33FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(14)).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            visibility = View.GONE
        }

        btnAudioRoute = makeActionText("扬声器 ▾").apply {
            setOnClickListener { onAudioRouteButtonClicked() }
        }
        dividerAfterAudio = makeDivider()
        btnFlipCamera = makeActionText("翻转 · 前").apply {
            visibility = View.GONE
            setOnClickListener { onFlipCameraClicked() }
        }
        dividerAfterCamera = makeDivider()
        btnScreenAudio = makeActionText("应用声: 开").apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#60A5FA"))
            setOnClickListener { onToggleScreenAudioClicked() }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            elevation = dp(4).toFloat()
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(52)
                marginEnd = dp(10)
            }
            addView(btnAudioRoute)
            addView(dividerAfterAudio)
            addView(btnFlipCamera)
            addView(dividerAfterCamera)
            addView(btnScreenAudio)
        }
    }

    private var nativeConnected = false
    private var nativeAudioRouteLabel = "扬声器"
    private var nativeCameraActive = false
    private var nativeCameraIsFront = true
    private var nativeScreenShareActive = false
    private var nativeScreenAudioAvailable = false
    private var nativeScreenAudioEnabled = false

    private fun pushNativeControlsStateToWeb() {
        if (isFinishing || isDestroyed) return
        val json = org.json.JSONObject().apply {
            put("connected", nativeConnected)
            put("audioRouteLabel", nativeAudioRouteLabel)
            put("cameraActive", nativeCameraActive)
            put("cameraIsFront", nativeCameraIsFront)
            put("screenShareActive", nativeScreenShareActive)
            put("screenAudioAvailable", nativeScreenAudioAvailable)
            put("screenAudioEnabled", nativeScreenAudioEnabled)
        }.toString()
        val js = "window.dispatchEvent(new CustomEvent('pnm:native-controls-state', { detail: $json }));"
        webView.evaluateJavascript(js, null)
    }

    private fun updateControlsPillVisibility() {
        // Native floating overlay pill is hidden now that controls live in the web header bar.
        nativeControlsPill.visibility = View.GONE
    }

    private fun onAudioRouteButtonClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingBluetoothAction = { showAudioDevicePickerDialog() }
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        showAudioDevicePickerDialog()
    }

    private fun showAudioDevicePickerDialog() {
        if (isFinishing || isDestroyed) return
        val devices = publisher.getAvailableAudioDevices()
        if (devices.isEmpty()) {
            Toast.makeText(this, "当前暂无可切换的音频设备", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = devices.map { it.label }.toTypedArray()
        val checkedIndex = devices.indexOfFirst { it.selected }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("选择音频设备（蓝牙 / 手机）")
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val ok = publisher.selectAudioDevice(which)
                if (ok) {
                    val chosen = devices.getOrNull(which)
                    if (chosen != null) {
                        Toast.makeText(this, "已切换至：${chosen.label}", Toast.LENGTH_SHORT).show()
                    }
                }
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun onFlipCameraClicked() {
        val next = publisher.switchCamera()
        if (next != null) {
            val label = if (next == CameraPosition.FRONT) "前置摄像头" else "后置摄像头"
            Toast.makeText(this, "已切换为$label", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "切换摄像头失败，请确认摄像头已开启", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onToggleScreenAudioClicked() {
        val nextEnabled = !publisher.isScreenShareAudioEnabled()
        lifecycleScope.launch {
            publisher.setScreenShareAudioEnabled(nextEnabled)
            Toast.makeText(
                this@PlugNmeetMeetingActivity,
                if (nextEnabled) "已开启共享应用声音" else "已静音共享应用声音",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebViewAndBridge() {
        if (options.debugWebView) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#14161A"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Apply safe-area padding for status bar, display cutout, navigation bar and IME (Android 15 Edge-to-Edge).
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#14161A"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = true
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(true)
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
        }

        nativeControlsPill = buildNativeControlsOverlay()

        val bridge = NativeBridge(applicationContext, webView, publisher).apply {
            onRequestPermissions = { perms, callback ->
                ensureRuntimePermissions(perms, callback)
            }
            onScreenShareRequest = {
                launchScreenSharePrompt()
            }
            onSessionTeardown = {
                stopMeetingKeepAlive()
                mainHandler.post {
                    nativeConnected = false
                    nativeCameraActive = false
                    nativeScreenShareActive = false
                    nativeScreenAudioAvailable = false
                    nativeScreenAudioEnabled = false
                    nativeControlsPill.visibility = View.GONE
                    pushNativeControlsStateToWeb()
                }
            }
            onControlCommand = { cmd ->
                when (cmd) {
                    "SWITCH_AUDIO_ROUTE" -> onAudioRouteButtonClicked()
                    "SWITCH_CAMERA" -> onFlipCameraClicked()
                    "TOGGLE_SCREEN_AUDIO" -> onToggleScreenAudioClicked()
                }
            }
            onCloseRequested = {
                finishMeeting("user-left")
            }
            onErrorReported = { msg, ctx ->
                PlugNmeetSDK.notifyError(msg, ctx)
            }
            onDiagnosticLog = { tag, msg ->
                PlugNmeetSDK.notifyLog(tag, msg)
            }
        }
        nativeBridge = bridge
        webView.addJavascriptInterface(bridge, NativeBridge.JS_INTERFACE_NAME)

        publisher.setCallbacks(object : LiveKitPublisherManager.Callbacks {
            override fun onConnected() {
                mainHandler.post {
                    val sid = publisher.connectedParticipantSid ?: return@post
                    if (isFinishing || isDestroyed || isClosing) return@post
                    if (options.enableBackgroundKeepAlive) {
                        // A new room can reuse this Activity after a terminal TEARDOWN.
                        if (!keepAliveStarted && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            startKeepAliveIfPermitted()
                        }
                        val page = webView.url.orEmpty()
                        val session = if (PlugNmeetOriginGuard.isOriginAllowed(page, allowedOrigins)) {
                            HeartbeatSession.fromPage(page, sid)
                                ?: if (PlugNmeetOriginGuard.normalizeOrigin(page) == PlugNmeetOriginGuard.normalizeOrigin(joinUrl)) {
                                    HeartbeatSession.fromPage(joinUrl, sid)
                                } else null
                        } else null
                        if (session == null) {
                            PlugNmeetSDK.notifyLog("Heartbeat", "No authenticated HTTPS meeting page")
                        }
                        PlugNmeetKeepAliveService.setHeartbeat(session)
                    }
                    nativeConnected = true
                    updateControlsPillVisibility()
                    pushNativeControlsStateToWeb()
                }
            }

            override fun onDisconnected(reason: String?) {
                mainHandler.post {
                    if (publisher.connectedParticipantSid != null || isDestroyed) return@post
                    nativeConnected = false
                    PlugNmeetKeepAliveService.setHeartbeat(null)
                    if (reason in setOf("PARTICIPANT_REMOVED", "ROOM_DELETED", "ROOM_CLOSED", "DUPLICATE_IDENTITY")) {
                        stopMeetingKeepAlive()
                    }
                }
            }

            override fun onAudioDevicesChanged(
                devices: List<LiveKitPublisherManager.AudioDeviceOption>,
                selected: LiveKitPublisherManager.AudioDeviceOption?
            ) {
                mainHandler.post {
                    nativeAudioRouteLabel = selected?.shortLabel ?: "扬声器"
                    if (devices.isNotEmpty()) {
                        nativeConnected = true
                    }
                    updateControlsPillVisibility()
                    pushNativeControlsStateToWeb()
                }
            }

            override fun onCameraStateChanged(active: Boolean, position: CameraPosition) {
                mainHandler.post {
                    nativeCameraActive = active
                    nativeCameraIsFront = (position == CameraPosition.FRONT)
                    updateControlsPillVisibility()
                    pushNativeControlsStateToWeb()
                }
            }

            override fun onScreenShareStateChanged(
                active: Boolean,
                audioCaptureAvailable: Boolean,
                audioEnabled: Boolean
            ) {
                mainHandler.post {
                    nativeScreenShareActive = active
                    nativeScreenAudioAvailable = active && audioCaptureAvailable
                    nativeScreenAudioEnabled = active && audioCaptureAvailable && audioEnabled
                    updateControlsPillVisibility()
                    pushNativeControlsStateToWeb()
                }
            }

            override fun onScreenShareResumeSuggested() {
                mainHandler.post {
                    if (isFinishing || isDestroyed || isClosing) return@post
                    AlertDialog.Builder(this@PlugNmeetMeetingActivity)
                        .setTitle("网络已恢复")
                        .setMessage("检测到断网前您正在共享屏幕，是否立即继续共享？")
                        .setNegativeButton("暂不共享", null)
                        .setPositiveButton("继续共享") { _, _ ->
                            launchScreenSharePrompt()
                        }
                        .show()
                }
            }

            override fun onLocalTrackUnpublished(source: Track.Source) {
                if (source == Track.Source.SCREEN_SHARE) {
                    nativeBridge?.sendTrackUnpublished(
                        BridgeProtocol.KIND_VIDEO,
                        BridgeProtocol.SOURCE_SCREENSHARE
                    )
                }
            }

            override fun onError(error: Throwable) {
                PlugNmeetSDK.notifyError(error.message ?: "LiveKit 异常", "LiveKitPublisher")
            }

            override fun onLog(message: String) {
                PlugNmeetSDK.notifyLog("LiveKit", message)
            }
        })

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!hasCompletedInitialLoad) {
                    hasCompletedInitialLoad = true
                    if (!explicitAllowList && !url.isNullOrEmpty()) {
                        val norm = PlugNmeetOriginGuard.normalizeOrigin(url)
                        if (norm.isNotEmpty()) allowedOrigins.add(norm)
                    }
                }
                view?.evaluateJavascript(INJECT_SDK_MARKER_JS, null)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // Never intercept subframes / iframes
                if (request == null || !request.isForMainFrame) return false
                val target = request.url?.toString().orEmpty()
                if (target.isEmpty()) return false

                // Trust server-side 302 redirects during initial OA relay -> meeting host handoff
                val isServerRedirect = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && request.isRedirect
                if (!explicitAllowList && (isServerRedirect || !hasCompletedInitialLoad)) {
                    val norm = PlugNmeetOriginGuard.normalizeOrigin(target)
                    if (norm.isNotEmpty()) allowedOrigins.add(norm)
                }
                if (PlugNmeetOriginGuard.isOriginAllowed(target, allowedOrigins)) {
                    return false
                }
                if (options.openExternalLinks && (target.startsWith("http://") || target.startsWith("https://"))) {
                    openExternalBrowser(target)
                    return true
                }
                return false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // Standard WebView WebRTC fallback when OA issues a STANDARD_WEB token
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val reqOrigin = request.origin?.toString().orEmpty()
                if (!PlugNmeetOriginGuard.isOriginAllowed(reqOrigin, allowedOrigins)) {
                    request.deny()
                    return
                }
                val needed = mutableListOf<String>()
                for (res in request.resources) {
                    if (res == PermissionRequest.RESOURCE_AUDIO_CAPTURE) {
                        needed.add(Manifest.permission.RECORD_AUDIO)
                    } else if (res == PermissionRequest.RESOURCE_VIDEO_CAPTURE) {
                        needed.add(Manifest.permission.CAMERA)
                    }
                }
                if (needed.isEmpty()) {
                    request.grant(request.resources)
                    return
                }
                val missing = needed.filter {
                    ContextCompat.checkSelfPermission(this@PlugNmeetMeetingActivity, it) != PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    request.grant(request.resources)
                } else {
                    pendingWebPermissionRequest?.deny()
                    pendingWebPermissionRequest = request
                    webPermissionLauncher.launch(missing.toTypedArray())
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                val href = view?.hitTestResult?.extra
                if (options.openExternalLinks && !href.isNullOrEmpty() &&
                    (href.startsWith("http://") || href.startsWith("https://"))
                ) {
                    openExternalBrowser(href)
                }
                return false
            }
        }

        container.addView(webView)
        container.addView(nativeControlsPill)
        setContentView(container)
        ViewCompat.requestApplyInsets(container)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!options.enableLeaveConfirm) {
                    finishMeeting("back-pressed")
                    return
                }
                requestGracefulClose()
            }
        })
    }

    private fun requestGracefulClose() {
        if (closeProbeInFlight || isClosing) return
        closeProbeInFlight = true

        var settled = false
        val timeoutRunnable = Runnable {
            if (!settled) {
                settled = true
                closeProbeInFlight = false
                showNativeLeaveFallbackDialog()
            }
        }
        mainHandler.postDelayed(timeoutRunnable, 600)

        webView.evaluateJavascript(PROBE_CLOSE_JS) { raw ->
            if (settled) return@evaluateJavascript
            settled = true
            closeProbeInFlight = false
            mainHandler.removeCallbacks(timeoutRunnable)
            val result = raw?.trim()?.trim('"')
            when (result) {
                "handled" -> Unit // Web built-in Leave/End modal is now open
                "allow-direct" -> finishMeeting("user-left")
                else -> showNativeLeaveFallbackDialog()
            }
        }
    }

    private fun showNativeLeaveFallbackDialog() {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("离开会议确认")
            .setMessage("您当前仍在视频会议中，确认要退出吗？")
            .setNegativeButton("留在会议", null)
            .setPositiveButton("退出会议") { _, _ ->
                finishMeeting("native-fallback-leave")
            }
            .show()
    }

    private fun ensureRuntimePermissions(
        permissions: List<String>,
        onResult: (Boolean) -> Unit
    ) {
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            onResult(true)
            return
        }
        pendingNativePermissionCallback?.invoke(false)
        pendingNativePermissionCallback = onResult
        nativePermissionLauncher.launch(missing.toTypedArray())
    }

    private fun launchScreenSharePrompt() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (manager == null) {
            nativeBridge?.sendTrackUnpublished(
                BridgeProtocol.KIND_VIDEO,
                BridgeProtocol.SOURCE_SCREENSHARE
            )
            nativeBridge?.sendError("当前设备不支持屏幕共享", "SCREENSHARE")
            return
        }
        // On Android 10+, request RECORD_AUDIO once so AudioPlaybackCapture can share app audio too.
        // Even if the user denies audio, screen video sharing still proceeds normally.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            ensureRuntimePermissions(listOf(Manifest.permission.RECORD_AUDIO)) { _ ->
                screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
            }
            return
        }
        screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun startKeepAliveIfPermitted() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        PlugNmeetKeepAliveService.start(
            context = this,
            title = options.notificationTitle,
            text = options.notificationText
        )
        keepAliveStarted = true
    }

    private fun stopMeetingKeepAlive() {
        keepAliveStarted = false
        PlugNmeetKeepAliveService.stop(this)
    }

    private fun openExternalBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            // Ignore if no browser installed
        }
    }

    private fun finishMeeting(reason: String) {
        if (isClosing) return
        isClosing = true
        stopMeetingKeepAlive()
        publisher.release(preserveResumeHint = false)
        PlugNmeetSDK.notifyClosed(reason)
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (!isClosing && !keepAliveStarted && publisher.connectedParticipantSid != null &&
            options.enableBackgroundKeepAlive
        ) {
            startKeepAliveIfPermitted()
        }
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopMeetingKeepAlive()
        nativeBridge?.destroy()
        nativeBridge = null
        publisher.destroy()
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface(NativeBridge.JS_INTERFACE_NAME)
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        }
        if (!isClosing) {
            PlugNmeetSDK.notifyClosed("activity-destroyed")
        }
        super.onDestroy()
    }
}
