package com.litewebapps.app.util

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.litewebapps.app.data.WebAppItem
import com.litewebapps.app.engine.GeckoBridge

/**
 * Manages per-app isolated Chromium storage profiles (cookies, localStorage, IndexedDB, cache).
 */
object WebIsolationHelper {
    fun isMultiProfileSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /**
     * Binds the WebView to the app's dedicated isolated profile BEFORE any navigation occurs.
     * Returns the bound Profile when multi-profile is active, or null on fallback WebViews.
     */
    fun bindProfile(webView: WebView, app: WebAppItem): Profile? {
        if (!isMultiProfileSupported()) return null
        val targetName = if (app.isolateEnvironment) app.profileName else Profile.DEFAULT_PROFILE_NAME
        return try {
            val store = ProfileStore.getInstance()
            val profile = store.getOrCreateProfile(targetName)
            WebViewCompat.setProfile(webView, profile.name)
            profile
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Clears cookies & site storage strictly for this app's enclosed environment.
     */
    fun clearAppEnvironment(
        app: WebAppItem,
        activeWebView: WebView? = null,
        context: Context? = null
    ): Boolean {
        context?.let { GeckoBridge.clearContextData(it, app.profileName) }
        activeWebView?.clearCache(true)
        activeWebView?.clearHistory()
        activeWebView?.clearFormData()

        if (!isMultiProfileSupported() || !app.isolateEnvironment) {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            return true
        }

        return try {
            val store = ProfileStore.getInstance()
            val profile = store.getProfile(app.profileName)
            if (profile != null) {
                profile.cookieManager.removeAllCookies(null)
                profile.cookieManager.flush()
                profile.webStorage.deleteAllData()
                // Attempt full profile directory removal if no WebView is currently using it
                if (activeWebView == null) {
                    try {
                        store.deleteProfile(app.profileName)
                    } catch (_: IllegalStateException) {
                        // Profile currently attached to a live WebView; storage/cookies were already wiped
                    }
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
