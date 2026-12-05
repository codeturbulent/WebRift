package com.litewebapps.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.webkit.Profile
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litewebapps.app.R
import com.litewebapps.app.data.AppPreferences
import com.litewebapps.app.data.ExternalLinkMode
import com.litewebapps.app.data.WebAppItem
import com.litewebapps.app.data.WebAppRepository
import com.litewebapps.app.data.WebEngine
import com.litewebapps.app.databinding.ActivityWebAppBinding
import com.litewebapps.app.engine.GeckoBridge
import com.litewebapps.app.engine.GeckoEngineController
import com.litewebapps.app.engine.GeckoHostCallbacks
import com.litewebapps.app.service.KeepAliveService
import com.litewebapps.app.util.AdBlockFilter
import com.litewebapps.app.util.BiometricHelper
import com.litewebapps.app.util.CssThemeResolver
import com.litewebapps.app.util.FaviconManager
import com.litewebapps.app.util.ShortcutHelper
import com.litewebapps.app.util.SvgPickerHelper
import com.litewebapps.app.util.WebIsolationHelper
import java.net.URI
import java.util.concurrent.Executors

/**
 * Enclosed WebView container launching a single web app inside its own sandboxed profile & task.
 */
class WebAppActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWebAppBinding
    private lateinit var repository: WebAppRepository
    private lateinit var prefs: AppPreferences
    private lateinit var app: WebAppItem
    private lateinit var webView: WebView
    private val svgPicker = SvgPickerHelper(this)

    private var boundProfile: Profile? = null
    private var defaultUserAgent: String = ""

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val pendingWebPermissionRequests = ArrayDeque<PermissionRequest>()
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var pendingDownload: PendingDownload? = null

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private val popupDialogs = mutableListOf<android.app.Dialog>()
    private val cssExecutor = Executors.newSingleThreadExecutor()
    @Volatile
    private var resolvedCustomCss: String = ""
    @Volatile
    private var resolvedCustomCssSource: String = ""
    @Volatile
    private var preparedCssKey: String = ""
    @Volatile
    private var preparedCssJs: String = ""
    private var injectedCssKeyForPage: String = ""
    private var pageCommitted: Boolean = false
    private var shimsInjectedForPage: Boolean = false
    private var scrollBridgeAttached: Boolean = false
    @Volatile
    private var adBlockGlobalEnabled: Boolean = true
    @Volatile
    private var customBlockedHosts: Set<String> = emptySet()
    @Volatile
    private var pageAtScrollTop: Boolean = true
    @Volatile
    private var webMediaOrCallActive: Boolean = false
    private var micPermissionGrantedInSession: Boolean = false
    private var lastSavedState: Bundle? = null
    private var useGecko: Boolean = false
    private var geckoController: GeckoEngineController? = null
    private var pendingGeckoFileCallback: ((Array<Uri>?) -> Unit)? = null
    private var pendingGeckoPermCallback: ((Boolean) -> Unit)? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Enable notifications to see the background keep-alive status",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private data class PendingDownload(
        val url: String,
        val userAgent: String,
        val contentDisposition: String,
        val mimeType: String
    )

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val geckoCb = pendingGeckoFileCallback
        if (geckoCb != null) {
            pendingGeckoFileCallback = null
            val data = result.data
            val parsed = WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
            if (parsed != null) {
                geckoCb(parsed)
                return@registerForActivityResult
            }
            val clip = data?.clipData
            if (result.resultCode == RESULT_OK && clip != null && clip.itemCount > 0) {
                geckoCb(Array(clip.itemCount) { i -> clip.getItemAt(i).uri })
            } else {
                geckoCb(null)
            }
            return@registerForActivityResult
        }

        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val data = result.data
        val parsed = WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
        if (parsed != null) {
            callback.onReceiveValue(parsed)
            return@registerForActivityResult
        }
        val clip = data?.clipData
        if (result.resultCode == RESULT_OK && clip != null && clip.itemCount > 0) {
            val uris = Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
            callback.onReceiveValue(uris)
        } else {
            callback.onReceiveValue(null)
        }
    }

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        while (pendingWebPermissionRequests.isNotEmpty()) {
            val req = pendingWebPermissionRequests.removeFirst()
            val grantedResources = mutableListOf<String>()
            var grantedMic = false
            for (res in req.resources) {
                when (res) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                        if (grants[Manifest.permission.CAMERA] == true || hasPerm(Manifest.permission.CAMERA)) {
                            grantedResources.add(res)
                        }
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                        if (grants[Manifest.permission.RECORD_AUDIO] == true || hasPerm(Manifest.permission.RECORD_AUDIO)) {
                            grantedResources.add(res)
                            grantedMic = true
                        }
                    else -> grantedResources.add(res)
                }
            }
            if (grantedResources.isNotEmpty()) {
                if (grantedMic) {
                    micPermissionGrantedInSession = true
                    webMediaOrCallActive = true
                    syncKeepAliveState(promptNotifications = false)
                    updateRendererPriority()
                }
                req.grant(grantedResources.toTypedArray())
            } else {
                req.deny()
            }
        }

        pendingGeoCallback?.let { geoCb ->
            val origin = pendingGeoOrigin
            pendingGeoCallback = null
            pendingGeoOrigin = null
            val ok = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            if (origin != null) {
                geoCb.invoke(origin, ok, false)
            }
        }

        pendingDownload?.let { dl ->
            pendingDownload = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
                grants[Manifest.permission.WRITE_EXTERNAL_STORAGE] == true
            ) {
                enqueueDownload(dl)
            } else {
                Toast.makeText(this, "Storage permission denied", Toast.LENGTH_SHORT).show()
            }
        }

        pendingGeckoPermCallback?.let { gCb ->
            pendingGeckoPermCallback = null
            val allGranted = grants.values.all { it }
            gCb(allGranted)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityWebAppBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = WebAppRepository(this)
        prefs = AppPreferences(this)
        refreshAdBlockCache()
        lastSavedState = savedInstanceState

        val resolvedApp = resolveWebAppFromIntent(intent)
        if (resolvedApp == null) {
            Toast.makeText(this, "Web app not found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        app = resolvedApp

        setupTaskIdentity()
        setupInsets()
        setupNavigationControls()
        setupBackHandling()

        if (app.requireBiometricLock && !BiometricHelper.consumeRecentUnlock(app.id)) {
            binding.mainContent.visibility = View.INVISIBLE
            BiometricHelper.authenticate(
                activity = this,
                appName = app.name,
                onSuccess = {
                    binding.mainContent.visibility = View.VISIBLE
                    initializeWebViewAndLoad(lastSavedState)
                },
                onCancel = { finishAndRemoveTask() }
            )
        } else {
            initializeWebViewAndLoad(savedInstanceState)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) {
            webView.saveState(outState)
        }
    }

    private fun refreshAdBlockCache() {
        adBlockGlobalEnabled = prefs.globalAdBlock
        customBlockedHosts = prefs.customBlockedHosts
    }

    private fun shouldStayAwake(): Boolean =
        app.keepAwakeInBackground || webMediaOrCallActive

    private fun initializeWebViewAndLoad(savedInstanceState: Bundle?) {
        useGecko = app.shouldUseGecko(prefs, GeckoBridge.isSupported())
        if (useGecko) {
            setupGeckoEngine()
            applyUiVisibility()
            syncKeepAliveState(promptNotifications = app.keepAwakeInBackground)
            prepareCustomCss(forceRefresh = false)
            geckoController?.loadUrl(app.normalizedUrl())
            lastSavedState = null
            return
        }

        setupWebView()
        applyUiVisibility()
        syncKeepAliveState(promptNotifications = app.keepAwakeInBackground)
        updateRendererPriority()
        prepareCustomCss(forceRefresh = false)
        val restored = savedInstanceState?.let { webView.restoreState(it) }
        if (restored == null) {
            webView.loadUrl(app.normalizedUrl())
        }
        lastSavedState = null
    }

    private fun setupGeckoEngine() {
        binding.swipeRefresh.isEnabled = app.pullToRefresh
        binding.swipeRefresh.setOnRefreshListener { geckoController?.reload() }
        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ -> !pageAtScrollTop }

        geckoController = GeckoBridge.createController(
            activity = this,
            container = binding.webContainer,
            app = app,
            prefs = prefs,
            resolvedCssProvider = { resolvedCustomCss },
            callbacks = object : GeckoHostCallbacks {
                override fun onProgressChanged(progress: Int) {
                    binding.progressBar.progress = progress
                    if (progress >= 100) {
                        binding.progressBar.visibility = View.GONE
                        binding.swipeRefresh.isRefreshing = false
                    }
                }

                override fun onPageStarted(url: String) {
                    pageAtScrollTop = true
                    binding.progressBar.visibility = View.VISIBLE
                    updateNavButtons()
                }

                override fun onPageFinished(url: String) {
                    binding.progressBar.visibility = View.GONE
                    binding.swipeRefresh.isRefreshing = false
                    updateNavButtons()
                }

                override fun onNavigationStateChanged(canGoBack: Boolean, canGoForward: Boolean) {
                    updateNavButtons()
                }

                override fun onTitleChanged(title: String) = Unit

                override fun onUrlChanged(url: String) = Unit

                override fun onFullscreenChanged(fullscreen: Boolean) {
                    setSystemBarsVisible(!(fullscreen || app.immersiveMode))
                    if (fullscreen) {
                        binding.bottomNavCard.visibility = View.GONE
                        binding.fabImmersiveControls.visibility = View.GONE
                    } else {
                        applyUiVisibility()
                    }
                }

                override fun onExternalDownload(url: String, mimeType: String, contentDisposition: String) {
                    val dl = PendingDownload(url, DESKTOP_USER_AGENT, contentDisposition, mimeType)
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                        !hasPerm(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    ) {
                        pendingDownload = dl
                        runtimePermissionLauncher.launch(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
                    } else {
                        enqueueDownload(dl)
                    }
                }

                override fun onHandleExternalUrl(uri: Uri): Boolean = handleUrlNavigation(uri)

                override fun onRequestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) {
                    val missing = permissions.filter { !hasPerm(it) }
                    if (missing.isEmpty()) {
                        onResult(true)
                    } else {
                        pendingGeckoPermCallback = onResult
                        runtimePermissionLauncher.launch(missing.toTypedArray())
                    }
                }

                override fun onRequestFileChooser(
                    mimeTypes: Array<String>,
                    multiple: Boolean,
                    onResult: (Array<Uri>?) -> Unit
                ) {
                    pendingGeckoFileCallback = onResult
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (mimeTypes.size == 1) mimeTypes[0] else "*/*"
                        if (mimeTypes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
                        if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    try {
                        fileChooserLauncher.launch(Intent.createChooser(intent, "Choose File"))
                    } catch (_: Exception) {
                        pendingGeckoFileCallback = null
                        onResult(null)
                    }
                }

                override fun onWebNotification(title: String, body: String) {
                    postWebNotification(title, body)
                }

                override fun onCallStateChanged(active: Boolean, hasMic: Boolean) {
                    webMediaOrCallActive = active
                    micPermissionGrantedInSession = active && hasMic
                    runOnUiThread { syncKeepAliveState(promptNotifications = false) }
                }

                override fun onScrollAtTopChanged(atTop: Boolean) {
                    pageAtScrollTop = atTop
                }
            }
        )
    }

    private fun syncKeepAliveState(promptNotifications: Boolean = false) {
        if (!::app.isInitialized) return
        if (shouldStayAwake()) {
            if (promptNotifications &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasPerm(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            KeepAliveService.start(
                context = this,
                appId = app.id,
                appName = app.name,
                hasMic = micPermissionGrantedInSession && webMediaOrCallActive,
                hasMedia = webMediaOrCallActive || app.keepAwakeInBackground
            )
        } else {
            KeepAliveService.stop(this, app.id)
        }
    }

    private fun updateRendererPriority() {
        if (!::webView.isInitialized) return
        val waivedWhenNotVisible = !shouldStayAwake()
        runCatching {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, waivedWhenNotVisible)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val target = resolveWebAppFromIntent(intent) ?: return
        if (target.id != app.id) {
            if (target.shouldUseGecko(prefs, GeckoBridge.isSupported()) != useGecko) {
                recreate()
                return
            }
            KeepAliveService.stop(this, app.id)
            webMediaOrCallActive = false
            micPermissionGrantedInSession = false
            app = target
            setupTaskIdentity()
            applyUiVisibility()
            syncKeepAliveState(promptNotifications = app.keepAwakeInBackground)
            updateRendererPriority()
            prepareCustomCss(forceRefresh = true)
            if (useGecko) {
                geckoController?.applySettings(app, resolvedCustomCss)
                geckoController?.loadUrl(app.normalizedUrl())
            } else if (::webView.isInitialized) {
                webView.loadUrl(app.normalizedUrl())
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAdBlockCache()
        if (useGecko) {
            geckoController?.setActive(true)
        } else if (::webView.isInitialized) {
            webView.onResume()
            updateRendererPriority()
        }
    }

    override fun onPause() {
        if (useGecko) {
            geckoController?.setActive(shouldStayAwake())
        } else if (!shouldStayAwake() && ::webView.isInitialized) {
            webView.onPause()
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (useGecko && shouldStayAwake()) {
            geckoController?.setActive(true)
        }
    }

    override fun onDestroy() {
        if (::app.isInitialized) {
            KeepAliveService.stop(this, app.id)
        }
        while (pendingWebPermissionRequests.isNotEmpty()) {
            runCatching { pendingWebPermissionRequests.removeFirst().deny() }
        }
        popupDialogs.toList().forEach { runCatching { it.dismiss() } }
        popupDialogs.clear()
        geckoController?.destroy()
        geckoController = null
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        cssExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun resolveWebAppFromIntent(intent: Intent?): WebAppItem? {
        val byExtra = intent?.getStringExtra(ShortcutHelper.EXTRA_APP_ID)
        val byData = intent?.data?.lastPathSegment
        val id = byExtra ?: byData ?: return null
        return repository.getById(id)
    }

    private fun setupTaskIdentity() {
        title = app.name
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setTaskDescription(
                ActivityManager.TaskDescription.Builder()
                    .setLabel(app.name)
                    .setPrimaryColor(app.accentColor)
                    .build()
            )
        } else {
            val iconBmp = FaviconManager.getDisplayIconOrFallback(this, app)
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription(app.name, iconBmp, app.accentColor))
        }
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.webRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            if (app.immersiveMode) {
                binding.mainContent.updatePadding(top = 0, bottom = 0)
            } else {
                binding.mainContent.updatePadding(top = bars.top, bottom = bars.bottom)
            }
            insets
        }
    }

    private fun setupWebView() {
        scrollBridgeAttached = false
        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        binding.webContainer.addView(webView)

        // Bind enclosed Chromium profile BEFORE any settings/navigation
        boundProfile = WebIsolationHelper.bindProfile(webView, app)
        defaultUserAgent = webView.settings.userAgentString
        webView.addJavascriptInterface(WebNotificationBridge(), "LiteWebNotify")
        webView.addJavascriptInterface(WebCallBridge(), "LiteWebCall")
        ensureScrollBridge()

        configureWebViewSettings()
        configureWebClients()
        updateRendererPriority()
    }

    private fun ensureScrollBridge() {
        if (!app.pullToRefresh || scrollBridgeAttached || !::webView.isInitialized) return
        webView.addJavascriptInterface(WebScrollBridge(), "LiteWebScroll")
        scrollBridgeAttached = true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebViewSettings() {
        ensureScrollBridge()
        val cookieManager = boundProfile?.cookieManager ?: CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, app.allowThirdPartyCookies)

        webView.settings.apply {
            javaScriptEnabled = app.javaScriptEnabled
            domStorageEnabled = app.domStorageEnabled
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = app.allowPopups
            setSupportMultipleWindows(app.allowPopups)
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = app.textZoom
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

            userAgentString = when {
                app.customUserAgent.isNotBlank() -> app.customUserAgent
                app.desktopMode -> DESKTOP_USER_AGENT
                else -> defaultUserAgent
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, app.forceDarkWeb)
        }

        binding.swipeRefresh.isEnabled = app.pullToRefresh
        binding.swipeRefresh.setOnRefreshListener { webView.reload() }
        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            webView.scrollY > 0 || webView.canScrollVertically(-1) || (app.javaScriptEnabled && !pageAtScrollTop)
        }
    }

    private fun configureWebClients() {
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val req = request ?: return null
                if (req.isForMainFrame) {
                    return super.shouldInterceptRequest(view, req)
                }
                val uri = req.url
                if (app.customCss.isNotBlank() && CssThemeResolver.isVirtualAssetRequest(uri)) {
                    return CssThemeResolver.serveVirtualAsset(this@WebAppActivity, uri)
                }
                if (adBlockGlobalEnabled && app.adBlockEnabled &&
                    AdBlockFilter.shouldBlock(uri, customBlockedHosts)
                ) {
                    return AdBlockFilter.emptyResponse()
                }
                return super.shouldInterceptRequest(view, req)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                return handleUrlNavigation(uri)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                pageCommitted = false
                pageAtScrollTop = true
                injectedCssKeyForPage = ""
                shimsInjectedForPage = false
                binding.progressBar.visibility = View.VISIBLE
                updateNavButtons()
                if (favicon != null) {
                    FaviconManager.saveIconIfBetterAsync(this@WebAppActivity, app.id, favicon) {
                        if (!isDestroyed) setupTaskIdentity()
                    }
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                pageCommitted = true
                injectCustomCss()
                // Let the first frame paint before installing non-critical shims.
                view?.post {
                    if (pageCommitted && !isDestroyed && !shimsInjectedForPage) {
                        injectBackgroundAndNotificationShims()
                        shimsInjectedForPage = true
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                pageCommitted = true
                binding.progressBar.visibility = View.GONE
                binding.swipeRefresh.isRefreshing = false
                updateNavButtons()
                injectCustomCode()
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                if (view != webView || isFinishing || isDestroyed) return true
                val lastUrl = view.url ?: app.normalizedUrl()
                binding.webContainer.removeView(webView)
                runCatching { webView.destroy() }
                setupWebView()
                webView.loadUrl(lastUrl)
                return true
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                if (handler == null) return
                showHttpAuthDialog(host.orEmpty(), handler)
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                if (handler == null) return
                MaterialAlertDialogBuilder(this@WebAppActivity)
                    .setTitle("SSL Certificate Warning")
                    .setMessage("The certificate for ${error?.url ?: "this site"} is not trusted. Proceed anyway?")
                    .setNegativeButton(R.string.cancel) { _, _ -> handler.cancel() }
                    .setPositiveButton("Proceed") { _, _ -> handler.proceed() }
                    .setOnCancelListener { handler.cancel() }
                    .show()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                if (icon != null) {
                    FaviconManager.saveIconIfBetterAsync(this@WebAppActivity, app.id, icon) {
                        if (!isDestroyed) setupTaskIdentity()
                    }
                }
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progressBar.progress = newProgress
                if (newProgress >= 100) {
                    binding.progressBar.visibility = View.GONE
                    binding.swipeRefresh.isRefreshing = false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                if (!app.allowCameraMic) {
                    request.deny()
                    return
                }
                val needed = mutableListOf<String>()
                var wantsAudio = false
                for (res in request.resources) {
                    when (res) {
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                            if (!hasPerm(Manifest.permission.CAMERA)) {
                                needed.add(Manifest.permission.CAMERA)
                            }
                        }
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                            wantsAudio = true
                            if (!hasPerm(Manifest.permission.RECORD_AUDIO)) {
                                needed.add(Manifest.permission.RECORD_AUDIO)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                !hasPerm(Manifest.permission.BLUETOOTH_CONNECT)
                            ) {
                                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
                            }
                        }
                    }
                }
                if (needed.isEmpty()) {
                    if (wantsAudio) {
                        micPermissionGrantedInSession = true
                        webMediaOrCallActive = true
                        syncKeepAliveState(promptNotifications = false)
                        updateRendererPriority()
                    }
                    request.grant(request.resources)
                } else {
                    pendingWebPermissionRequests.addLast(request)
                    runtimePermissionLauncher.launch(needed.distinct().toTypedArray())
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (request != null) {
                    pendingWebPermissionRequests.remove(request)
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                if (origin == null || callback == null) return
                if (!app.allowLocation) {
                    callback.invoke(origin, false, false)
                    return
                }
                if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) ||
                    hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
                ) {
                    callback.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    runtimePermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (!app.allowDownloads) {
                    filePathCallback?.onReceiveValue(null)
                    return false
                }
                this@WebAppActivity.filePathCallback?.onReceiveValue(null)
                this@WebAppActivity.filePathCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    this@WebAppActivity.filePathCallback = null
                    false
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (!app.allowPopups || resultMsg == null) return false
                openPopupWindow(resultMsg)
                return true
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                binding.fullscreenContainer.addView(view)
                binding.fullscreenContainer.visibility = View.VISIBLE
                setSystemBarsVisible(false)
            }

            override fun onHideCustomView() {
                val view = customView ?: return
                binding.fullscreenContainer.removeView(view)
                binding.fullscreenContainer.visibility = View.GONE
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                setSystemBarsVisible(!app.immersiveMode)
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (!app.allowDownloads) {
                Toast.makeText(this, "Downloads disabled for this app", Toast.LENGTH_SHORT).show()
                return@setDownloadListener
            }
            val dl = PendingDownload(url, userAgent, contentDisposition, mimeType)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                !hasPerm(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            ) {
                pendingDownload = dl
                runtimePermissionLauncher.launch(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
            } else {
                enqueueDownload(dl)
            }
        }
    }

    private fun handleUrlNavigation(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https" && scheme != "about" && scheme != "blob" && scheme != "data") {
            return launchExternalIntent(uri)
        }

        val targetHost = uri.host?.lowercase()?.removePrefix("www.") ?: return false
        val homeHost = try {
            URI(app.normalizedUrl()).host?.lowercase()?.removePrefix("www.")
        } catch (_: Exception) {
            null
        }
        val isSameDomain = homeHost == null || targetHost == homeHost || targetHost.endsWith(".$homeHost")
        if (isSameDomain || app.externalLinkMode == ExternalLinkMode.IN_APP) {
            return false
        }

        return when (app.externalLinkMode) {
            ExternalLinkMode.EXTERNAL_OUTSIDE_HOST -> {
                launchExternalIntent(uri)
                true
            }
            ExternalLinkMode.ASK_OUTSIDE_HOST -> {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Open External Link?")
                    .setMessage(uri.toString())
                    .setNegativeButton("Stay in App") { _, _ -> loadUrlActiveEngine(uri.toString()) }
                    .setPositiveButton("Open Browser") { _, _ -> launchExternalIntent(uri) }
                    .show()
                true
            }
            ExternalLinkMode.IN_APP -> false
        }
    }

    private fun launchExternalIntent(uri: Uri): Boolean {
        return try {
            val intent = if (uri.scheme.equals("intent", ignoreCase = true)) {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, uri)
            }
            startActivity(intent)
            true
        } catch (_: Exception) {
            Toast.makeText(this, "No app available to open link", Toast.LENGTH_SHORT).show()
            true
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openPopupWindow(resultMsg: Message) {
        val popupWebView = WebView(this)
        WebIsolationHelper.bindProfile(popupWebView, app)
        popupWebView.settings.apply {
            javaScriptEnabled = app.javaScriptEnabled
            domStorageEnabled = app.domStorageEnabled
            javaScriptCanOpenWindowsAutomatically = true
            userAgentString = webView.settings.userAgentString
        }
        val cookieManager = boundProfile?.cookieManager ?: CookieManager.getInstance()
        cookieManager.setAcceptThirdPartyCookies(popupWebView, app.allowThirdPartyCookies)

        val dialog = android.app.Dialog(this, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        dialog.setContentView(popupWebView)
        popupDialogs.add(dialog)
        dialog.setOnDismissListener {
            popupDialogs.remove(dialog)
            popupWebView.destroy()
        }

        popupWebView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val req = request ?: return null
                if (req.isForMainFrame) {
                    return super.shouldInterceptRequest(view, req)
                }
                val uri = req.url
                if (adBlockGlobalEnabled && app.adBlockEnabled &&
                    AdBlockFilter.shouldBlock(uri, customBlockedHosts)
                ) {
                    return AdBlockFilter.emptyResponse()
                }
                return super.shouldInterceptRequest(view, req)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                if (scheme != "http" && scheme != "https") {
                    launchExternalIntent(uri)
                    return true
                }
                return false
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                runCatching { dialog.dismiss() }
                return true
            }
        }
        popupWebView.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                dialog.dismiss()
            }
        }

        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return
        transport.webView = popupWebView
        resultMsg.sendToTarget()
        dialog.show()
    }

    private fun prepareCustomCss(forceRefresh: Boolean) {
        val raw = app.customCss.trim()
        if (raw.isEmpty()) {
            resolvedCustomCss = ""
            resolvedCustomCssSource = ""
            preparedCssKey = ""
            preparedCssJs = ""
            return
        }

        val needsResolution = raw.contains("@import", ignoreCase = true) ||
            raw.contains("@charset", ignoreCase = true) ||
            raw.contains("url(", ignoreCase = true)
        if (!needsResolution) {
            resolvedCustomCss = raw
            resolvedCustomCssSource = raw
            updatePreparedCssPayload(raw)
            return
        }

        if (resolvedCustomCssSource != raw) {
            // Do not flash the previous app's theme while the new one resolves.
            preparedCssKey = ""
            preparedCssJs = ""
            injectedCssKeyForPage = ""
        } else if (resolvedCustomCss.isNotEmpty()) {
            updatePreparedCssPayload(resolvedCustomCss)
        }

        cssExecutor.execute {
            val resolved = CssThemeResolver.resolveCss(
                this@WebAppActivity,
                raw,
                forceRefresh,
                inlineExternalUrlsAsData = useGecko
            )
            resolvedCustomCssSource = raw
            updatePreparedCssPayload(resolved)
            runOnUiThread {
                if (useGecko) {
                    geckoController?.applySettings(app, resolved)
                } else if (pageCommitted && ::webView.isInitialized && !isDestroyed) {
                    injectCustomCss()
                }
            }
        }
    }

    private fun updatePreparedCssPayload(cssText: String) {
        resolvedCustomCss = cssText
        val trimmed = cssText.trim()
        if (trimmed.isEmpty()) {
            preparedCssKey = ""
            preparedCssJs = ""
            return
        }
        val b64 = Base64.encodeToString(trimmed.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val key = b64.hashCode().toString()
        preparedCssKey = key
        preparedCssJs = """
            (function() {
                var key = '$key';
                var b64 = '$b64';
                function decodeCss() {
                    var bytes = Uint8Array.from(atob(b64), function(c) { return c.charCodeAt(0); });
                    return new TextDecoder('utf-8').decode(bytes);
                }
                function isCssApplied() {
                    if (window.__litewebSheet && document.adoptedStyleSheets) {
                        return window.__litewebSheetKey === key &&
                            Array.prototype.indexOf.call(document.adoptedStyleSheets, window.__litewebSheet) !== -1;
                    }
                    var style = document.getElementById('litewebapps-custom-css');
                    return !!(style && style.dataset.lwKey === key);
                }
                function applyCss() {
                    try {
                        if (document.adoptedStyleSheets !== undefined && typeof CSSStyleSheet !== 'undefined') {
                            if (!window.__litewebSheet) {
                                window.__litewebSheet = new CSSStyleSheet();
                            }
                            if (window.__litewebSheetKey !== key) {
                                window.__litewebSheet.replaceSync(decodeCss());
                                window.__litewebSheetKey = key;
                            }
                            var sheets = Array.prototype.slice.call(document.adoptedStyleSheets);
                            if (sheets.indexOf(window.__litewebSheet) === -1) {
                                sheets.push(window.__litewebSheet);
                                document.adoptedStyleSheets = sheets;
                            }
                            return;
                        }
                    } catch (e) {}
                    var style = document.getElementById('litewebapps-custom-css');
                    if (!style) {
                        style = document.createElement('style');
                        style.id = 'litewebapps-custom-css';
                        (document.head || document.documentElement).appendChild(style);
                    }
                    if (style.dataset.lwKey !== key) {
                        style.textContent = decodeCss();
                        style.dataset.lwKey = key;
                    }
                }
                applyCss();
                if (!window.__litewebCssGuard && document.documentElement) {
                    window.__litewebCssGuard = true;
                    var timer = null;
                    new MutationObserver(function() {
                        if (isCssApplied()) return;
                        if (timer) return;
                        timer = setTimeout(function() {
                            timer = null;
                            if (!isCssApplied()) applyCss();
                        }, 300);
                    }).observe(document.head || document.documentElement, { childList: true });
                }
            })();
        """.trimIndent()
    }

    private fun injectCustomCss() {
        if (!app.javaScriptEnabled) return
        val key = preparedCssKey
        val js = preparedCssJs
        if (key.isEmpty() || js.isEmpty() || injectedCssKeyForPage == key) return
        injectedCssKeyForPage = key
        webView.evaluateJavascript(js, null)
    }

    private fun injectBackgroundAndNotificationShims() {
        if (!app.javaScriptEnabled || !::webView.isInitialized) return
        val keepVisible = shouldStayAwake()
        val scrollTrackingEnabled = app.pullToRefresh
        val shimJs = """
            (function() {
                window.__litewebKeepVisible = $keepVisible;
                if (!window.__litewebVisibilityPatched) {
                    window.__litewebVisibilityPatched = true;
                    try {
                        var docProto = Document.prototype;
                        var origHidden = Object.getOwnPropertyDescriptor(docProto, 'hidden');
                        var origVisState = Object.getOwnPropertyDescriptor(docProto, 'visibilityState');
                        var origWebkitHidden = Object.getOwnPropertyDescriptor(docProto, 'webkitHidden');
                        var origHasFocus = document.hasFocus.bind(document);

                        Object.defineProperty(document, 'hidden', {
                            configurable: true,
                            get: function() {
                                if (window.__litewebKeepVisible) return false;
                                return origHidden && origHidden.get ? origHidden.get.call(document) : false;
                            }
                        });
                        Object.defineProperty(document, 'visibilityState', {
                            configurable: true,
                            get: function() {
                                if (window.__litewebKeepVisible) return 'visible';
                                return origVisState && origVisState.get ? origVisState.get.call(document) : 'visible';
                            }
                        });
                        Object.defineProperty(document, 'webkitHidden', {
                            configurable: true,
                            get: function() {
                                if (window.__litewebKeepVisible) return false;
                                return origWebkitHidden && origWebkitHidden.get ? origWebkitHidden.get.call(document) : false;
                            }
                        });
                        document.hasFocus = function() {
                            return window.__litewebKeepVisible ? true : origHasFocus();
                        };
                        var swallowIfActive = function(e) {
                            if (window.__litewebKeepVisible) {
                                e.stopImmediatePropagation();
                            }
                        };
                        document.addEventListener('visibilitychange', swallowIfActive, true);
                        window.addEventListener('visibilitychange', swallowIfActive, true);
                        window.addEventListener('pagehide', swallowIfActive, true);
                    } catch (e) {}
                }

                if ($scrollTrackingEnabled && !window.__litewebScrollPatched && window.LiteWebScroll) {
                    window.__litewebScrollPatched = true;
                    var lastAtTop = null;
                    window.addEventListener('touchstart', function(e) {
                        try {
                            var atTop = (window.scrollY || document.documentElement.scrollTop || 0) <= 1;
                            if (atTop) {
                                var el = e.target;
                                while (el && el !== document && el !== document.documentElement) {
                                    if (el.scrollTop && el.scrollTop > 1) {
                                        atTop = false;
                                        break;
                                    }
                                    el = el.parentElement;
                                }
                            }
                            if (lastAtTop === atTop) return;
                            lastAtTop = atTop;
                            window.LiteWebScroll.setAtTop(!!atTop);
                        } catch (err) {}
                    }, { passive: true, capture: true });
                }

                if (!window.__litewebCallPatched && window.LiteWebCall) {
                    window.__litewebCallPatched = true;
                    try {
                        var activePeers = new Set();
                        var activeMicTracks = new Set();
                        var syncCall = function() {
                            var hasMic = activeMicTracks.size > 0;
                            var hasPeer = activePeers.size > 0;
                            try { window.LiteWebCall.setCallActive(hasMic || hasPeer, hasMic); } catch (e) {}
                        };
                        if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
                            var origGum = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                            navigator.mediaDevices.getUserMedia = function(constraints) {
                                return origGum(constraints).then(function(stream) {
                                    try {
                                        var tracks = stream.getAudioTracks ? stream.getAudioTracks() : [];
                                        tracks.forEach(function(t) {
                                            if (t.readyState === 'live') {
                                                activeMicTracks.add(t);
                                                t.addEventListener('ended', function() {
                                                    activeMicTracks.delete(t);
                                                    syncCall();
                                                });
                                            }
                                        });
                                        syncCall();
                                    } catch (e) {}
                                    return stream;
                                });
                            };
                        }
                        if (window.RTCPeerConnection) {
                            var OrigRtc = window.RTCPeerConnection;
                            window.RTCPeerConnection = function() {
                                var pc = new (Function.prototype.bind.apply(OrigRtc, [null].concat(Array.prototype.slice.call(arguments))))();
                                try {
                                    var updatePc = function() {
                                        var st = pc.connectionState || pc.iceConnectionState || '';
                                        if (st === 'connected' || st === 'connecting' || st === 'checking') {
                                            activePeers.add(pc);
                                        } else if (st === 'closed' || st === 'failed' || st === 'disconnected') {
                                            activePeers.delete(pc);
                                        }
                                        syncCall();
                                    };
                                    pc.addEventListener('connectionstatechange', updatePc);
                                    pc.addEventListener('iceconnectionstatechange', updatePc);
                                    var origClose = pc.close.bind(pc);
                                    pc.close = function() {
                                        activePeers.delete(pc);
                                        syncCall();
                                        return origClose();
                                    };
                                } catch (e) {}
                                return pc;
                            };
                            window.RTCPeerConnection.prototype = OrigRtc.prototype;
                        }
                    } catch (e) {}
                }

                if (window.LiteWebNotify && !window.__litewebNotifyPatched) {
                    window.__litewebNotifyPatched = true;
                    var LiteNotification = function(title, options) {
                        var body = (options && options.body) ? String(options.body) : '';
                        try { window.LiteWebNotify.show(String(title || ''), body); } catch (e) {}
                        this.title = title;
                        this.body = body;
                        this.close = function() {};
                    };
                    LiteNotification.permission = 'granted';
                    LiteNotification.requestPermission = function(cb) {
                        if (typeof cb === 'function') cb('granted');
                        return Promise.resolve('granted');
                    };
                    window.Notification = LiteNotification;
                }
            })();
        """.trimIndent()
        webView.evaluateJavascript(shimJs, null)
    }

    private fun injectCustomCode() {
        if (!app.javaScriptEnabled) return
        if (!shimsInjectedForPage) {
            injectBackgroundAndNotificationShims()
            shimsInjectedForPage = true
        }
        injectCustomCss()
        if (app.customJs.isNotBlank()) {
            webView.evaluateJavascript(app.customJs, null)
        }
    }

    private inner class WebScrollBridge {
        @JavascriptInterface
        fun setAtTop(atTop: Boolean) {
            pageAtScrollTop = atTop
        }
    }

    private inner class WebCallBridge {
        @JavascriptInterface
        fun setCallActive(active: Boolean, hasMic: Boolean) {
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val changed = (webMediaOrCallActive != active) || (hasMic && !micPermissionGrantedInSession)
                webMediaOrCallActive = active
                if (hasMic) micPermissionGrantedInSession = true
                if (changed) {
                    syncKeepAliveState(promptNotifications = false)
                    updateRendererPriority()
                    if (::webView.isInitialized && app.javaScriptEnabled) {
                        webView.evaluateJavascript("window.__litewebKeepVisible = ${shouldStayAwake()};", null)
                    }
                }
            }
        }
    }

    private inner class WebNotificationBridge {
        @JavascriptInterface
        fun show(title: String?, body: String?) {
            postWebNotification(title, body)
        }
    }

    private fun postWebNotification(title: String?, body: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPerm(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(KeepAliveService.WEB_NOTIFY_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                KeepAliveService.WEB_NOTIFY_CHANNEL_ID,
                "Web App Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(channel)
        }
        val openIntent = ShortcutHelper.buildLaunchIntent(this@WebAppActivity, app, AppPreferences(this@WebAppActivity).separateWindows)
        val pending = PendingIntent.getActivity(
            this@WebAppActivity,
            app.id.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this@WebAppActivity, KeepAliveService.WEB_NOTIFY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(title?.ifBlank { app.name } ?: app.name)
            .setContentText(body.orEmpty())
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        nm.notify((app.id + title).hashCode(), notification)
    }

    private fun enqueueDownload(dl: PendingDownload) {
        try {
            val uri = Uri.parse(dl.url)
            val fileName = URLUtil.guessFileName(dl.url, dl.contentDisposition, dl.mimeType)
            val request = DownloadManager.Request(uri).apply {
                setTitle(fileName)
                setDescription(app.name)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                addRequestHeader("User-Agent", dl.userAgent)
                val cookieManager = boundProfile?.cookieManager ?: CookieManager.getInstance()
                cookieManager.getCookie(dl.url)?.let { addRequestHeader("Cookie", it) }
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            Toast.makeText(this, "Downloading $fileName", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showHttpAuthDialog(host: String, handler: HttpAuthHandler) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etUser = EditText(this).apply { hint = "Username" }
        val etPass = EditText(this).apply {
            hint = "Password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        layout.addView(etUser)
        layout.addView(etPass)

        MaterialAlertDialogBuilder(this)
            .setTitle("Authentication Required ($host)")
            .setView(layout)
            .setNegativeButton(R.string.cancel) { _, _ -> handler.cancel() }
            .setPositiveButton("Sign In") { _, _ ->
                handler.proceed(etUser.text.toString(), etPass.text.toString())
            }
            .setOnCancelListener { handler.cancel() }
            .show()
    }

    private fun navigateOutWithoutClosing() {
        if (isTaskRoot) {
            moveTaskToBack(true)
        } else {
            finish()
        }
    }

    private fun reloadActiveEngine() {
        if (useGecko) geckoController?.reload() else if (::webView.isInitialized) webView.reload()
    }

    private fun loadUrlActiveEngine(url: String) {
        if (useGecko) geckoController?.loadUrl(url) else if (::webView.isInitialized) webView.loadUrl(url)
    }

    private fun canGoBackActive(): Boolean =
        if (useGecko) geckoController?.canGoBack() == true else ::webView.isInitialized && webView.canGoBack()

    private fun canGoForwardActive(): Boolean =
        if (useGecko) geckoController?.canGoForward() == true else ::webView.isInitialized && webView.canGoForward()

    private fun currentUrlActive(): String? =
        if (useGecko) geckoController?.currentUrl() else if (::webView.isInitialized) webView.url else null

    private fun currentTitleActive(): String? =
        if (useGecko) geckoController?.currentTitle() else if (::webView.isInitialized) webView.title else null

    private fun setupNavigationControls() {
        binding.btnBack.setOnClickListener {
            if (canGoBackActive()) {
                if (useGecko) geckoController?.goBack() else webView.goBack()
            } else {
                navigateOutWithoutClosing()
            }
        }
        binding.btnForward.setOnClickListener {
            if (canGoForwardActive()) {
                if (useGecko) geckoController?.goForward() else webView.goForward()
            }
        }
        binding.btnReload.setOnClickListener { reloadActiveEngine() }
        binding.btnShare.setOnClickListener { shareCurrentUrl() }
        binding.btnControls.setOnClickListener { showQuickControlsDialog() }
        binding.fabImmersiveControls.setOnClickListener { showQuickControlsDialog() }
    }

    private fun updateNavButtons() {
        val canFwd = canGoForwardActive()
        binding.btnBack.isEnabled = true
        binding.btnForward.isEnabled = canFwd
        binding.btnForward.alpha = if (canFwd) 1f else 0.38f
    }

    private fun applyUiVisibility() {
        val immersive = app.immersiveMode
        setSystemBarsVisible(!immersive)
        binding.bottomNavCard.visibility = if (app.showToolbar && !immersive) View.VISIBLE else View.GONE
        binding.fabImmersiveControls.visibility = if (immersive || !app.showToolbar) View.VISIBLE else View.GONE
        ViewCompat.requestApplyInsets(binding.webRoot)
    }

    private fun setSystemBarsVisible(visible: Boolean) {
        val controller = WindowCompat.getInsetsController(window, binding.webRoot)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (visible) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun shareCurrentUrl() {
        val currentUrl = currentUrlActive() ?: app.normalizedUrl()
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, currentTitleActive() ?: app.name)
            putExtra(Intent.EXTRA_TEXT, currentUrl)
        }
        startActivity(Intent.createChooser(shareIntent, "Share Link"))
    }

    private fun showQuickControlsDialog() {
        val currentUrl = currentUrlActive() ?: app.normalizedUrl()
        val engineLabel = if (useGecko) "Gecko (Firefox)" else "System WebView"
        val envBadge = when {
            useGecko && app.isolateEnvironment -> "Gecko Container (${app.profileName.take(12)})"
            useGecko -> "Gecko Default Session"
            app.isolateEnvironment && boundProfile != null -> "Isolated Sandbox (${app.profileName.take(12)})"
            app.isolateEnvironment -> "Isolated (Fallback WebView)"
            else -> "Shared Default Session"
        }

        val options = arrayOf(
            "Reload Page",
            "Go Home (${app.hostName()})",
            if (app.desktopMode) "Switch to Mobile Mode" else "Switch to Desktop Mode",
            if (app.adBlockEnabled) "Disable Ad Blocker" else "Enable Ad Blocker",
            if (app.keepAwakeInBackground) "Keep Awake in Background: ON" else "Keep Awake in Background: OFF",
            if (useGecko) "Engine: Gecko (Switch to WebView)" else "Engine: WebView (Switch to Gecko)",
            "Copy Current URL",
            "Open in External Browser",
            "Pin Shortcut to Home Screen",
            "Customize App Settings",
            "Clear Enclosed App Data",
            "Back to Catalog",
            "Close Window"
        )

        MaterialAlertDialogBuilder(this)
            .setTitle("${app.name}\n$engineLabel • $envBadge")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> reloadActiveEngine()
                    1 -> loadUrlActiveEngine(app.normalizedUrl())
                    2 -> {
                        app = app.copy(desktopMode = !app.desktopMode)
                        repository.save(app)
                        if (useGecko) {
                            binding.swipeRefresh.isEnabled = app.pullToRefresh
                            geckoController?.applySettings(app, resolvedCustomCss)
                        } else {
                            configureWebViewSettings()
                        }
                        reloadActiveEngine()
                    }
                    3 -> {
                        app = app.copy(adBlockEnabled = !app.adBlockEnabled)
                        repository.save(app)
                        if (useGecko) {
                            geckoController?.applySettings(app, resolvedCustomCss)
                        }
                        reloadActiveEngine()
                    }
                    4 -> {
                        app = app.copy(keepAwakeInBackground = !app.keepAwakeInBackground)
                        repository.save(app)
                        syncKeepAliveState(promptNotifications = app.keepAwakeInBackground)
                        if (useGecko) {
                            binding.swipeRefresh.isEnabled = app.pullToRefresh
                            geckoController?.applySettings(app, resolvedCustomCss)
                        } else {
                            updateRendererPriority()
                            if (::webView.isInitialized && app.javaScriptEnabled) {
                                webView.evaluateJavascript(
                                    "window.__litewebKeepVisible = ${shouldStayAwake()};",
                                    null
                                )
                            }
                        }
                        val msg = if (app.keepAwakeInBackground) {
                            "Keep Awake enabled (staying active in background)"
                        } else {
                            "Keep Awake disabled"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                    5 -> {
                        if (!GeckoBridge.isSupported()) {
                            Toast.makeText(
                                this,
                                "Gecko engine requires the WebRift Gecko APK",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            val nextEngine = if (useGecko) WebEngine.WEBVIEW else WebEngine.GECKO
                            app = app.copy(engine = nextEngine)
                            repository.save(app)
                            recreate()
                        }
                    }
                    6 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("URL", currentUrl))
                        Toast.makeText(this, "Copied URL", Toast.LENGTH_SHORT).show()
                    }
                    7 -> launchExternalIntent(Uri.parse(currentUrl))
                    8 -> ShortcutHelper.pinShortcut(this, app)
                    9 -> AddEditWebAppSheet.show(this, app, onPickSvg = svgPicker::pickSvg, onPickCss = svgPicker::pickCss) { updated ->
                        val engineChanged = updated.shouldUseGecko(prefs, GeckoBridge.isSupported()) != useGecko
                        val cssChanged = updated.customCss != app.customCss
                        app = updated
                        repository.save(updated)
                        if (engineChanged) {
                            recreate()
                            return@show
                        }
                        setupTaskIdentity()
                        applyUiVisibility()
                        syncKeepAliveState(promptNotifications = app.keepAwakeInBackground)
                        if (cssChanged) {
                            resolvedCustomCss = ""
                            resolvedCustomCssSource = ""
                            preparedCssKey = ""
                            preparedCssJs = ""
                            injectedCssKeyForPage = ""
                            prepareCustomCss(forceRefresh = true)
                        }
                        if (useGecko) {
                            binding.swipeRefresh.isEnabled = app.pullToRefresh
                            geckoController?.applySettings(app, resolvedCustomCss)
                        } else {
                            configureWebViewSettings()
                            updateRendererPriority()
                        }
                        reloadActiveEngine()
                    }
                    10 -> {
                        if (useGecko) {
                            geckoController?.destroy()
                            geckoController = null
                            WebIsolationHelper.clearAppEnvironment(app, context = this)
                            setupGeckoEngine()
                            geckoController?.loadUrl(app.normalizedUrl())
                        } else {
                            WebIsolationHelper.clearAppEnvironment(app, webView, context = this)
                            webView.loadUrl(app.normalizedUrl())
                        }
                        Toast.makeText(this, R.string.data_cleared, Toast.LENGTH_SHORT).show()
                    }
                    11 -> {
                        startActivity(
                            Intent(this, MainActivity::class.java).apply {
                                addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                                )
                            }
                        )
                    }
                    12 -> finishAndRemoveTask()
                }
            }
            .show()
    }

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null && ::webView.isInitialized) {
                    webView.webChromeClient?.onHideCustomView()
                    return
                }
                if (canGoBackActive()) {
                    if (useGecko) geckoController?.goBack() else webView.goBack()
                    return
                }
                navigateOutWithoutClosing()
            }
        })
    }

    private fun hasPerm(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
