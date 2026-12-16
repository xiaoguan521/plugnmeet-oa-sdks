package com.plugnmeet.sdk.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.plugnmeet.sdk.PlugNmeetOptions
import com.plugnmeet.sdk.PlugNmeetOriginGuard
import com.plugnmeet.sdk.PlugNmeetSDK
import com.plugnmeet.sdk.bridge.BridgeProtocol
import com.plugnmeet.sdk.bridge.NativeBridge
import com.plugnmeet.sdk.service.LiveKitPublisherManager
import com.plugnmeet.sdk.service.PlugNmeetKeepAliveService
import io.livekit.android.room.track.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Full-screen native meeting Activity hosting the PlugNmeet web UI + Hybrid LiveKit publisher.
 * Requires no Jetpack Compose dependency and works seamlessly in Java & Kotlin OA apps.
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

    private val allowedOrigins = mutableSetOf<String>()
    private var explicitAllowList = false
    private var hasCompletedInitialLoad = false

    private val publisher = LiveKitPublisherManager()
    private var nativeBridge: NativeBridge? = null

    private var pendingNativePermissionCallback: ((Boolean) -> Unit)? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var isClosing = false
    private var closeProbeInFlight = false
    private val mainHandler = Handler(Looper.getMainLooper())

    // Dedicated launcher for Android 13+ notification permission so it never collides with mic/camera requests
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> /* Notification permission is optional for keep-alive audio */ }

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
            val needProjectionService =
                options.enableBackgroundKeepAlive || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            val readyDeferred = CompletableDeferred<Unit>()
            if (needProjectionService) {
                PlugNmeetKeepAliveService.onProjectionForegroundReady {
                    readyDeferred.complete(Unit)
                }
                PlugNmeetKeepAliveService.start(
                    context = this,
                    title = options.notificationTitle,
                    text = "正在共享屏幕，点击返回会议",
                    withScreenProjection = true
                )
            } else {
                readyDeferred.complete(Unit)
            }
            lifecycleScope.launch {
                // Wait for the foreground service to register MEDIA_PROJECTION (with 1.5s safety bound)
                withTimeoutOrNull(1500L) { readyDeferred.await() }
                try {
                    publisher.enableScreenShare(projectionData)
                    nativeBridge?.sendTrackPublished(
                        BridgeProtocol.KIND_VIDEO,
                        BridgeProtocol.SOURCE_SCREENSHARE
                    )
                } catch (e: Exception) {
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

        val bridge = NativeBridge(applicationContext, webView, publisher).apply {
            onRequestPermissions = { perms, callback ->
                ensureRuntimePermissions(perms, callback)
            }
            onScreenShareRequest = {
                launchScreenSharePrompt()
            }
            onSessionTeardown = {
                // Keep foreground service running until Activity closes
            }
            onCloseRequested = {
                finishMeeting("user-left")
            }
            onErrorReported = { msg, ctx ->
                PlugNmeetSDK.notifyError(msg, ctx)
            }
        }
        nativeBridge = bridge
        webView.addJavascriptInterface(bridge, NativeBridge.JS_INTERFACE_NAME)

        publisher.setCallbacks(object : LiveKitPublisherManager.Callbacks {
            override fun onLocalTrackUnpublished(source: Track.Source) {
                if (source == Track.Source.SCREEN_SHARE && options.enableBackgroundKeepAlive) {
                    PlugNmeetKeepAliveService.start(
                        context = this@PlugNmeetMeetingActivity,
                        title = options.notificationTitle,
                        text = options.notificationText,
                        withScreenProjection = false
                    )
                }
            }

            override fun onError(error: Throwable) {
                PlugNmeetSDK.notifyError(error.message ?: "LiveKit 异常", "LiveKitPublisher")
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
        setContentView(container)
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
            nativeBridge?.sendError("当前设备不支持屏幕共享", "SCREENSHARE")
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
            text = options.notificationText,
            withScreenProjection = false
        )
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
        PlugNmeetKeepAliveService.stop(this)
        publisher.release()
        PlugNmeetSDK.notifyClosed(reason)
        finish()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        PlugNmeetKeepAliveService.stop(this)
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
