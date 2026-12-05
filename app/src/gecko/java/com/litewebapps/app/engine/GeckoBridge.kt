package com.litewebapps.app.engine

import android.app.Dialog
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.annotation.UiThread
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litewebapps.app.R
import com.litewebapps.app.data.AppPreferences
import com.litewebapps.app.data.WebAppItem
import com.litewebapps.app.util.AdBlockFilter
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Mozilla GeckoView implementation for the 'gecko' product flavor.
 */
object GeckoBridge {
    private const val BRIDGE_EXT_URI = "resource://android/assets/webrift_gecko_bridge/"
    private const val BRIDGE_EXT_ID = "webrift-bridge@webrift.app"
    private const val NATIVE_APP_ID = "webrift"

    private val runtimeLock = Any()

    @Volatile
    private var runtime: GeckoRuntime? = null

    @Volatile
    private var bridgeExtension: WebExtension? = null

    @Volatile
    private var extensionFuture: GeckoResult<WebExtension>? = null

    fun isSupported(): Boolean = true

    private fun getOrCreateRuntime(context: Context): GeckoRuntime {
        runtime?.let { return it }
        synchronized(runtimeLock) {
            runtime?.let { return it }
            val blockingSettings = ContentBlocking.Settings.Builder()
                .antiTracking(ContentBlocking.AntiTracking.DEFAULT)
                .enhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.STRICT)
                .build()
            val settings = GeckoRuntimeSettings.Builder()
                .javaScriptEnabled(true)
                .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM)
                .contentBlocking(blockingSettings)
                .build()
            val created = GeckoRuntime.create(context.applicationContext, settings)
            val install = created.webExtensionController
                .ensureBuiltIn(BRIDGE_EXT_URI, BRIDGE_EXT_ID)
            install.accept(
                { ext -> bridgeExtension = ext },
                { _ -> }
            )
            extensionFuture = install
            runtime = created
            return created
        }
    }

    fun clearContextData(context: Context, profileName: String) {
        runCatching {
            val rt = getOrCreateRuntime(context)
            rt.storageController.clearDataForSessionContext(profileName)
        }
    }

    fun createController(
        activity: FragmentActivity,
        container: FrameLayout,
        app: WebAppItem,
        prefs: AppPreferences,
        resolvedCssProvider: () -> String,
        callbacks: GeckoHostCallbacks
    ): GeckoEngineController {
        val rt = getOrCreateRuntime(activity)
        return GeckoControllerImpl(
            activity = activity,
            runtime = rt,
            container = container,
            initialApp = app,
            prefs = prefs,
            resolvedCssProvider = resolvedCssProvider,
            callbacks = callbacks
        )
    }

    private class GeckoControllerImpl(
        private val activity: FragmentActivity,
        private val runtime: GeckoRuntime,
        container: FrameLayout,
        initialApp: WebAppItem,
        private val prefs: AppPreferences,
        private val resolvedCssProvider: () -> String,
        private val callbacks: GeckoHostCallbacks
    ) : GeckoEngineController {

        private var app: WebAppItem = initialApp

        @Volatile
        private var latestResolvedCss: String = resolvedCssProvider()
            .ifBlank {
                if (initialApp.customCss.contains("@import", ignoreCase = true) ||
                    initialApp.customCss.contains("url(", ignoreCase = true)
                ) "" else initialApp.customCss.trim()
            }

        private val geckoView = GeckoView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        private val session: GeckoSession
        private val popupDialogs = mutableListOf<Dialog>()
        private val activePorts = CopyOnWriteArrayList<WebExtension.Port>()
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var isDestroyed = false

        @Volatile
        private var delegateReady = false

        @Volatile
        private var pendingLoadUrl: String? = null

        @Volatile
        private var webrtcActive = false

        @Volatile
        private var webrtcHasMic = false

        @Volatile
        private var mediaPlaybackActive = false

        private var canGoBackFlag = false
        private var canGoForwardFlag = false
        private var currentUrlStr: String? = null
        private var currentTitleStr: String? = null

        private val reassertActiveRunnable = Runnable {
            if (!isDestroyed && (app.keepAwakeInBackground || webrtcActive || mediaPlaybackActive)) {
                runCatching { session.setActive(true) }
            }
        }

        override val view: View
            get() = geckoView

        init {
            container.addView(geckoView)
            session = GeckoSession(buildSessionSettings(app))
            attachDelegates(session)
            session.open(runtime)
            geckoView.setSession(session)
            applyRuntimePreferences(app)
            registerExtensionDelegate(session, isPrimarySession = true)
        }

        private fun buildSessionSettings(item: WebAppItem): GeckoSessionSettings {
            val builder = GeckoSessionSettings.Builder()
                .contextId(if (item.isolateEnvironment) item.profileName else null)
                .useTrackingProtection(prefs.globalAdBlock && item.adBlockEnabled)
                .userAgentMode(
                    if (item.desktopMode) {
                        GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                    } else {
                        GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                    }
                )
                .allowJavascript(item.javaScriptEnabled)
                .suspendMediaWhenInactive(false)
            if (item.customUserAgent.isNotBlank()) {
                builder.userAgentOverride(item.customUserAgent)
            }
            return builder.build()
        }

        private fun applyRuntimePreferences(item: WebAppItem) {
            runtime.settings.setPreferredColorScheme(
                if (item.forceDarkWeb) {
                    GeckoRuntimeSettings.COLOR_SCHEME_DARK
                } else {
                    GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
                }
            )
            runtime.settings.setAutomaticFontSizeAdjustment(false)
            runtime.settings.setFontSizeFactor(item.textZoom / 100f)
        }

        private fun effectiveCss(): String {
            val fromProvider = resolvedCssProvider().trim()
            if (fromProvider.isNotEmpty()) return fromProvider
            val fromCached = latestResolvedCss.trim()
            if (fromCached.isNotEmpty()) return fromCached
            val raw = app.customCss.trim()
            if (raw.isNotEmpty() &&
                !raw.contains("@import", ignoreCase = true) &&
                !raw.contains("url(", ignoreCase = true)
            ) {
                return raw
            }
            return ""
        }

        private fun buildConfigPayload(type: String = "config"): JSONObject {
            return JSONObject().apply {
                put("type", type)
                put("customCss", effectiveCss())
                put("customJs", app.customJs)
                put("keepVisible", app.keepAwakeInBackground || webrtcActive || mediaPlaybackActive)
                put("pullToRefresh", app.pullToRefresh)
            }
        }

        private fun syncCallOrMediaState() {
            val anyActive = webrtcActive || mediaPlaybackActive
            callbacks.onCallStateChanged(active = anyActive, hasMic = webrtcHasMic)
        }

        private fun handleIncomingMessage(message: Any): GeckoResult<Any>? {
            val obj = message as? JSONObject ?: return null
            return when (obj.optString("type")) {
                "getConfig" -> GeckoResult.fromValue(buildConfigPayload())
                "notify" -> {
                    callbacks.onWebNotification(
                        obj.optString("title"),
                        obj.optString("body")
                    )
                    null
                }
                "scrollTop" -> {
                    callbacks.onScrollAtTopChanged(obj.optBoolean("atTop", true))
                    null
                }
                "callState" -> {
                    webrtcActive = obj.optBoolean("active", false)
                    webrtcHasMic = obj.optBoolean("hasMic", false)
                    syncCallOrMediaState()
                    null
                }
                else -> null
            }
        }

        private fun createMessageDelegate(): WebExtension.MessageDelegate {
            val portDelegate = object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, port: WebExtension.Port) {
                    handleIncomingMessage(message)
                }

                override fun onDisconnect(port: WebExtension.Port) {
                    activePorts.remove(port)
                }
            }

            return object : WebExtension.MessageDelegate {
                override fun onMessage(
                    nativeApp: String,
                    message: Any,
                    sender: WebExtension.MessageSender
                ): GeckoResult<Any>? {
                    return handleIncomingMessage(message)
                }

                override fun onConnect(port: WebExtension.Port) {
                    activePorts.add(port)
                    port.setDelegate(portDelegate)
                    runCatching { port.postMessage(buildConfigPayload()) }
                }
            }
        }

        private fun pushConfigToActivePorts() {
            if (activePorts.isEmpty()) return
            val payload = buildConfigPayload()
            for (port in activePorts) {
                runCatching { port.postMessage(payload) }
                    .onFailure { activePorts.remove(port) }
            }
        }

        private fun registerExtensionDelegate(
            targetSession: GeckoSession,
            isPrimarySession: Boolean
        ) {
            val delegate = createMessageDelegate()
            val finishPrimaryReady = {
                if (isPrimarySession) {
                    delegateReady = true
                    val queued = pendingLoadUrl
                    pendingLoadUrl = null
                    if (queued != null && !isDestroyed) {
                        targetSession.loadUri(queued)
                    }
                }
            }

            val existing = bridgeExtension
            if (existing != null) {
                targetSession.webExtensionController.setMessageDelegate(existing, delegate, NATIVE_APP_ID)
                finishPrimaryReady()
                return
            }

            val installResult = extensionFuture ?: runtime.webExtensionController
                .ensureBuiltIn(BRIDGE_EXT_URI, BRIDGE_EXT_ID)
                .also { extensionFuture = it }

            installResult.accept(
                { ext ->
                    if (ext != null) {
                        bridgeExtension = ext
                        if (!isDestroyed) {
                            targetSession.webExtensionController.setMessageDelegate(ext, delegate, NATIVE_APP_ID)
                        }
                    }
                    finishPrimaryReady()
                },
                { _ ->
                    finishPrimaryReady()
                }
            )
        }

        private fun attachDelegates(targetSession: GeckoSession) {
            targetSession.progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(session: GeckoSession, url: String) {
                    currentUrlStr = url
                    callbacks.onPageStarted(url)
                }

                override fun onPageStop(session: GeckoSession, success: Boolean) {
                    callbacks.onPageFinished(currentUrlStr ?: app.normalizedUrl())
                    pushConfigToActivePorts()
                }

                override fun onProgressChange(session: GeckoSession, progress: Int) {
                    callbacks.onProgressChanged(progress)
                }
            }

            targetSession.navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                    canGoBackFlag = canGoBack
                    callbacks.onNavigationStateChanged(canGoBackFlag, canGoForwardFlag)
                }

                override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                    canGoForwardFlag = canGoForward
                    callbacks.onNavigationStateChanged(canGoBackFlag, canGoForwardFlag)
                }

                override fun onLocationChange(
                    session: GeckoSession,
                    url: String?,
                    perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                    hasUserGesture: Boolean
                ) {
                    if (!url.isNullOrBlank()) {
                        currentUrlStr = url
                        callbacks.onUrlChanged(url)
                    }
                }

                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest
                ): GeckoResult<AllowOrDeny> {
                    val uri = runCatching { Uri.parse(request.uri) }.getOrNull()
                        ?: return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                    val scheme = uri.scheme?.lowercase().orEmpty()
                    if (scheme != "http" && scheme != "https" && scheme != "about" &&
                        scheme != "blob" && scheme != "data"
                    ) {
                        callbacks.onHandleExternalUrl(uri)
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    if (prefs.globalAdBlock && app.adBlockEnabled &&
                        AdBlockFilter.shouldBlock(uri, prefs.customBlockedHosts)
                    ) {
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    if (callbacks.onHandleExternalUrl(uri)) {
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                }

                override fun onSubframeLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest
                ): GeckoResult<AllowOrDeny> {
                    val uri = runCatching { Uri.parse(request.uri) }.getOrNull()
                        ?: return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                    if (prefs.globalAdBlock && app.adBlockEnabled &&
                        AdBlockFilter.shouldBlock(uri, prefs.customBlockedHosts)
                    ) {
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                }

                override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                    if (!app.allowPopups) return null
                    val popupSession = GeckoSession(buildSessionSettings(app))
                    val popupView = GeckoView(activity)
                    attachDelegates(popupSession)
                    registerExtensionDelegate(popupSession, isPrimarySession = false)
                    popupView.setSession(popupSession)

                    val dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
                    dialog.setContentView(popupView)
                    popupDialogs.add(dialog)
                    dialog.setOnDismissListener {
                        popupDialogs.remove(dialog)
                        popupSession.close()
                    }
                    popupSession.contentDelegate = object : GeckoSession.ContentDelegate {
                        override fun onCloseRequest(session: GeckoSession) {
                            dialog.dismiss()
                        }
                    }
                    dialog.show()
                    return GeckoResult.fromValue(popupSession)
                }
            }

            targetSession.contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onTitleChange(session: GeckoSession, title: String?) {
                    if (!title.isNullOrBlank()) {
                        currentTitleStr = title
                        callbacks.onTitleChanged(title)
                    }
                }

                override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                    callbacks.onFullscreenChanged(fullScreen)
                }

                override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                    runCatching { response.body?.close() }
                    if (!app.allowDownloads) return
                    val disp = response.headers.entries
                        .firstOrNull { it.key.equals("content-disposition", ignoreCase = true) }
                        ?.value.orEmpty()
                    val mime = response.headers.entries
                        .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                        ?.value.orEmpty()
                    callbacks.onExternalDownload(response.uri, mime, disp)
                }
            }

            targetSession.mediaSessionDelegate = object : MediaSession.Delegate {
                @UiThread
                override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                    mediaPlaybackActive = true
                    syncCallOrMediaState()
                }

                @UiThread
                override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                    mediaPlaybackActive = false
                    syncCallOrMediaState()
                }

                @UiThread
                override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) {
                    mediaPlaybackActive = false
                    syncCallOrMediaState()
                }
            }

            targetSession.permissionDelegate = object : GeckoSession.PermissionDelegate {
                override fun onAndroidPermissionsRequest(
                    session: GeckoSession,
                    permissions: Array<out String>?,
                    callback: GeckoSession.PermissionDelegate.Callback
                ) {
                    if (permissions.isNullOrEmpty()) {
                        callback.grant()
                        return
                    }
                    val reqArray = Array(permissions.size) { i -> permissions[i] }
                    callbacks.onRequestAndroidPermissions(reqArray) { granted ->
                        if (granted) callback.grant() else callback.reject()
                    }
                }

                override fun onContentPermissionRequest(
                    session: GeckoSession,
                    perm: GeckoSession.PermissionDelegate.ContentPermission
                ): GeckoResult<Int> {
                    val allowed = when (perm.permission) {
                        GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION ->
                            app.allowLocation
                        GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION,
                        GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
                        GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
                        GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE ->
                            true
                        else -> true
                    }
                    return GeckoResult.fromValue(
                        if (allowed) {
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                        } else {
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                        }
                    )
                }

                override fun onMediaPermissionRequest(
                    session: GeckoSession,
                    uri: String,
                    video: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                    audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                    callback: GeckoSession.PermissionDelegate.MediaCallback
                ) {
                    if (!app.allowCameraMic) {
                        callback.reject()
                        return
                    }
                    val hasMic = !audio.isNullOrEmpty()
                    if (hasMic) {
                        webrtcActive = true
                        webrtcHasMic = true
                        syncCallOrMediaState()
                    }
                    callback.grant(video?.firstOrNull(), audio?.firstOrNull())
                }
            }

            targetSession.promptDelegate = object : GeckoSession.PromptDelegate {
                override fun onAlertPrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.AlertPrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                    val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(prompt.title?.ifBlank { app.name } ?: app.name)
                        .setMessage(prompt.message.orEmpty())
                        .setPositiveButton(android.R.string.ok) { _, _ -> res.complete(prompt.dismiss()) }
                        .setOnCancelListener { res.complete(prompt.dismiss()) }
                        .show()
                    return res
                }

                override fun onButtonPrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.ButtonPrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                    val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(prompt.title?.ifBlank { app.name } ?: app.name)
                        .setMessage(prompt.message.orEmpty())
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            res.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE))
                        }
                        .setNegativeButton(R.string.cancel) { _, _ ->
                            res.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                        }
                        .setOnCancelListener { res.complete(prompt.dismiss()) }
                        .show()
                    return res
                }

                override fun onTextPrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.TextPrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                    val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                    val input = EditText(activity).apply {
                        setText(prompt.defaultValue.orEmpty())
                    }
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(prompt.title?.ifBlank { app.name } ?: app.name)
                        .setMessage(prompt.message.orEmpty())
                        .setView(input)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            res.complete(prompt.confirm(input.text.toString()))
                        }
                        .setNegativeButton(R.string.cancel) { _, _ ->
                            res.complete(prompt.dismiss())
                        }
                        .setOnCancelListener { res.complete(prompt.dismiss()) }
                        .show()
                    return res
                }

                override fun onAuthPrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.AuthPrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                    val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                    val pad = (20 * activity.resources.displayMetrics.density).toInt()
                    val layout = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(pad, pad / 2, pad, 0)
                    }
                    val etUser = EditText(activity).apply { hint = "Username" }
                    val etPass = EditText(activity).apply {
                        hint = "Password"
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    }
                    layout.addView(etUser)
                    layout.addView(etPass)

                    MaterialAlertDialogBuilder(activity)
                        .setTitle(prompt.title?.ifBlank { "Sign In" } ?: "Sign In")
                        .setMessage(prompt.message.orEmpty())
                        .setView(layout)
                        .setPositiveButton("Sign In") { _, _ ->
                            res.complete(prompt.confirm(etUser.text.toString(), etPass.text.toString()))
                        }
                        .setNegativeButton(R.string.cancel) { _, _ ->
                            res.complete(prompt.dismiss())
                        }
                        .setOnCancelListener { res.complete(prompt.dismiss()) }
                        .show()
                    return res
                }

                override fun onFilePrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.FilePrompt
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                    if (!app.allowDownloads) {
                        return GeckoResult.fromValue(prompt.dismiss())
                    }
                    val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                    val mimes = prompt.mimeTypes?.let { Array(it.size) { i -> it[i] } } ?: arrayOf("*/*")
                    val multiple = prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
                    callbacks.onRequestFileChooser(mimes, multiple) { uris ->
                        if (uris.isNullOrEmpty()) {
                            res.complete(prompt.dismiss())
                        } else if (uris.size == 1) {
                            res.complete(prompt.confirm(activity, uris[0]))
                        } else {
                            res.complete(prompt.confirm(activity, uris))
                        }
                    }
                    return res
                }
            }
        }

        override fun loadUrl(url: String) {
            if (delegateReady) {
                session.loadUri(url)
            } else {
                pendingLoadUrl = url
            }
        }

        override fun reload() {
            session.reload()
        }

        override fun goBack() {
            session.goBack()
        }

        override fun goForward() {
            session.goForward()
        }

        override fun canGoBack(): Boolean = canGoBackFlag

        override fun canGoForward(): Boolean = canGoForwardFlag

        override fun currentUrl(): String? = currentUrlStr

        override fun currentTitle(): String? = currentTitleStr

        override fun setActive(active: Boolean) {
            session.setActive(active)
            mainHandler.removeCallbacks(reassertActiveRunnable)
            if (active && !isDestroyed) {
                // Re-assert after GeckoView's surfaceDestroyed() marks session inactive on backgrounding.
                mainHandler.post(reassertActiveRunnable)
                mainHandler.postDelayed(reassertActiveRunnable, 120L)
            }
        }

        override fun applySettings(app: WebAppItem, resolvedCss: String) {
            this.app = app
            if (app.customCss.isBlank()) {
                this.latestResolvedCss = ""
            } else if (resolvedCss.isNotBlank()) {
                this.latestResolvedCss = resolvedCss
            } else if (!app.customCss.contains("@import", ignoreCase = true) &&
                !app.customCss.contains("url(", ignoreCase = true)
            ) {
                this.latestResolvedCss = app.customCss.trim()
            }

            session.settings.useTrackingProtection = prefs.globalAdBlock && app.adBlockEnabled
            session.settings.userAgentMode = if (app.desktopMode) {
                GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
            } else {
                GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            }
            session.settings.userAgentOverride = app.customUserAgent.ifBlank { null }
            session.settings.allowJavascript = app.javaScriptEnabled
            applyRuntimePreferences(app)
            pushConfigToActivePorts()
        }

        override fun destroy() {
            isDestroyed = true
            mainHandler.removeCallbacks(reassertActiveRunnable)
            activePorts.clear()
            popupDialogs.toList().forEach { runCatching { it.dismiss() } }
            popupDialogs.clear()
            geckoView.releaseSession()
            session.close()
        }
    }
}
