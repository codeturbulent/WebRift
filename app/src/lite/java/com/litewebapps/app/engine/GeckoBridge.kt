package com.litewebapps.app.engine

import android.content.Context
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import com.litewebapps.app.data.AppPreferences
import com.litewebapps.app.data.WebAppItem

/**
 * Lightweight stub for the 'lite' flavor (no GeckoView binary bundled).
 */
object GeckoBridge {
    fun isSupported(): Boolean = false

    fun createController(
        activity: FragmentActivity,
        container: FrameLayout,
        app: WebAppItem,
        prefs: AppPreferences,
        resolvedCssProvider: () -> String,
        callbacks: GeckoHostCallbacks
    ): GeckoEngineController? = null

    fun clearContextData(context: Context, profileName: String) = Unit
}
