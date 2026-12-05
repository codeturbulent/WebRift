package com.litewebapps.app.engine

import android.net.Uri
import android.view.View
import com.litewebapps.app.data.WebAppItem

/**
 * Callbacks from an active GeckoView session into WebAppActivity.
 */
interface GeckoHostCallbacks {
    fun onProgressChanged(progress: Int)
    fun onPageStarted(url: String)
    fun onPageFinished(url: String)
    fun onNavigationStateChanged(canGoBack: Boolean, canGoForward: Boolean)
    fun onTitleChanged(title: String)
    fun onUrlChanged(url: String)
    fun onFullscreenChanged(fullscreen: Boolean)
    fun onExternalDownload(url: String, mimeType: String, contentDisposition: String)
    fun onHandleExternalUrl(uri: Uri): Boolean
    fun onRequestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit)
    fun onRequestFileChooser(mimeTypes: Array<String>, multiple: Boolean, onResult: (Array<Uri>?) -> Unit)
    fun onWebNotification(title: String, body: String)
    fun onCallStateChanged(active: Boolean, hasMic: Boolean)
    fun onScrollAtTopChanged(atTop: Boolean)
}

/**
 * Lifecycle & navigation controller for a single GeckoView-backed WebAppActivity.
 */
interface GeckoEngineController {
    val view: View
    fun loadUrl(url: String)
    fun reload()
    fun goBack()
    fun goForward()
    fun canGoBack(): Boolean
    fun canGoForward(): Boolean
    fun currentUrl(): String?
    fun currentTitle(): String?
    fun setActive(active: Boolean)
    fun applySettings(app: WebAppItem, resolvedCss: String)
    fun destroy()
}
