package com.litewebapps.app.data

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * Lightweight SharedPreferences wrapper for global app customization.
 */
class AppPreferences(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var themeMode: Int
        get() = prefs.getInt(KEY_THEME_MODE, THEME_SYSTEM)
        set(value) = prefs.edit().putInt(KEY_THEME_MODE, value).apply()

    var dynamicColors: Boolean
        get() = prefs.getBoolean(KEY_DYNAMIC_COLORS, true)
        set(value) = prefs.edit().putBoolean(KEY_DYNAMIC_COLORS, value).apply()

    var gridLayout: Boolean
        get() = prefs.getBoolean(KEY_GRID_LAYOUT, true)
        set(value) = prefs.edit().putBoolean(KEY_GRID_LAYOUT, value).apply()

    var sortOrder: Int
        get() = prefs.getInt(KEY_SORT_ORDER, SORT_CUSTOM)
        set(value) = prefs.edit().putInt(KEY_SORT_ORDER, value).apply()

    var separateWindows: Boolean
        get() = prefs.getBoolean(KEY_SEPARATE_WINDOWS, true)
        set(value) = prefs.edit().putBoolean(KEY_SEPARATE_WINDOWS, value).apply()

    var globalAdBlock: Boolean
        get() = prefs.getBoolean(KEY_GLOBAL_AD_BLOCK, true)
        set(value) = prefs.edit().putBoolean(KEY_GLOBAL_AD_BLOCK, value).apply()

    var customBlockedHosts: Set<String>
        get() = prefs.getStringSet(KEY_CUSTOM_BLOCKED_HOSTS, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_CUSTOM_BLOCKED_HOSTS, value).apply()

    var defaultEngine: String
        get() = prefs.getString(KEY_DEFAULT_ENGINE, ENGINE_WEBVIEW) ?: ENGINE_WEBVIEW
        set(value) = prefs.edit().putString(KEY_DEFAULT_ENGINE, value).apply()

    fun applyThemeMode() {
        val mode = when (themeMode) {
            THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    companion object {
        private const val PREFS_NAME = "litewebapps_prefs"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_DYNAMIC_COLORS = "dynamic_colors"
        private const val KEY_GRID_LAYOUT = "grid_layout"
        private const val KEY_SORT_ORDER = "sort_order"
        private const val KEY_SEPARATE_WINDOWS = "separate_windows"
        private const val KEY_GLOBAL_AD_BLOCK = "global_ad_block"
        private const val KEY_CUSTOM_BLOCKED_HOSTS = "custom_blocked_hosts"
        private const val KEY_DEFAULT_ENGINE = "default_engine"

        const val THEME_SYSTEM = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2

        const val SORT_CUSTOM = 0
        const val SORT_RECENT = 1
        const val SORT_NAME = 2
        const val SORT_FAVORITES = 3

        const val ENGINE_WEBVIEW = "webview"
        const val ENGINE_GECKO = "gecko"
    }
}
