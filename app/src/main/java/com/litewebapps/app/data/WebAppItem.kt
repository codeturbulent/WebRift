package com.litewebapps.app.data

import org.json.JSONObject
import java.net.URI
import java.util.UUID

enum class ExternalLinkMode(val key: String) {
    IN_APP("in_app"),
    ASK_OUTSIDE_HOST("ask_outside"),
    EXTERNAL_OUTSIDE_HOST("external_outside");

    companion object {
        fun fromKey(key: String?): ExternalLinkMode =
            entries.firstOrNull { it.key == key } ?: IN_APP
    }
}

enum class IconMode(val key: String) {
    FAVICON("favicon"),
    MONOGRAM("monogram"),
    CUSTOM_SVG("custom_svg");

    companion object {
        fun fromKey(key: String?): IconMode =
            entries.firstOrNull { it.key == key } ?: FAVICON
    }
}

enum class WebEngine(val key: String) {
    FOLLOW_DEFAULT("default"),
    WEBVIEW("webview"),
    GECKO("gecko");

    companion object {
        fun fromKey(key: String?): WebEngine =
            entries.firstOrNull { it.key == key } ?: FOLLOW_DEFAULT
    }
}

/**
 * Represents a single saved web app entry and its isolated environment settings.
 */
data class WebAppItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val category: String = "General",
    val isFavorite: Boolean = false,
    val requireBiometricLock: Boolean = false,
    val accentColor: Int = DEFAULT_ACCENT_COLOR,
    val iconMode: IconMode = IconMode.FAVICON,
    val customIconText: String = "",
    val customSvg: String = "",
    val profileName: String = "app_$id",
    val isolateEnvironment: Boolean = true,
    val desktopMode: Boolean = false,
    val customUserAgent: String = "",
    val javaScriptEnabled: Boolean = true,
    val domStorageEnabled: Boolean = true,
    val allowThirdPartyCookies: Boolean = true,
    val allowPopups: Boolean = true,
    val allowCameraMic: Boolean = true,
    val allowLocation: Boolean = true,
    val allowDownloads: Boolean = true,
    val adBlockEnabled: Boolean = true,
    val forceDarkWeb: Boolean = false,
    val immersiveMode: Boolean = false,
    val showToolbar: Boolean = true,
    val pullToRefresh: Boolean = true,
    val keepAwakeInBackground: Boolean = false,
    val engine: WebEngine = WebEngine.FOLLOW_DEFAULT,
    val externalLinkMode: ExternalLinkMode = ExternalLinkMode.IN_APP,
    val customCss: String = "",
    val customJs: String = "",
    val textZoom: Int = 100,
    val createdAt: Long = System.currentTimeMillis(),
    val lastOpenedAt: Long = 0L
) {
    fun hostName(): String {
        return try {
            val uri = URI(normalizeUrl(url))
            uri.host?.removePrefix("www.") ?: url
        } catch (_: Exception) {
            url
        }
    }

    fun normalizedUrl(): String = normalizeUrl(url)

    fun shouldUseGecko(prefs: AppPreferences, geckoSupported: Boolean): Boolean {
        if (!geckoSupported) return false
        return when (engine) {
            WebEngine.GECKO -> true
            WebEngine.WEBVIEW -> false
            WebEngine.FOLLOW_DEFAULT -> prefs.defaultEngine == AppPreferences.ENGINE_GECKO
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("url", url)
        put("category", category)
        put("isFavorite", isFavorite)
        put("requireBiometricLock", requireBiometricLock)
        put("accentColor", accentColor)
        put("iconMode", iconMode.key)
        put("customIconText", customIconText)
        put("customSvg", customSvg)
        put("profileName", profileName)
        put("isolateEnvironment", isolateEnvironment)
        put("desktopMode", desktopMode)
        put("customUserAgent", customUserAgent)
        put("javaScriptEnabled", javaScriptEnabled)
        put("domStorageEnabled", domStorageEnabled)
        put("allowThirdPartyCookies", allowThirdPartyCookies)
        put("allowPopups", allowPopups)
        put("allowCameraMic", allowCameraMic)
        put("allowLocation", allowLocation)
        put("allowDownloads", allowDownloads)
        put("adBlockEnabled", adBlockEnabled)
        put("forceDarkWeb", forceDarkWeb)
        put("immersiveMode", immersiveMode)
        put("showToolbar", showToolbar)
        put("pullToRefresh", pullToRefresh)
        put("keepAwakeInBackground", keepAwakeInBackground)
        put("engine", engine.key)
        put("externalLinkMode", externalLinkMode.key)
        put("customCss", customCss)
        put("customJs", customJs)
        put("textZoom", textZoom)
        put("createdAt", createdAt)
        put("lastOpenedAt", lastOpenedAt)
    }

    companion object {
        const val DEFAULT_ACCENT_COLOR = 0xFF6750A4.toInt()

        val ACCENT_PALETTE = intArrayOf(
            0xFF6750A4.toInt(), // M3 Purple
            0xFF0061A4.toInt(), // Ocean Blue
            0xFF006A60.toInt(), // Teal
            0xFF2E6C00.toInt(), // Forest Green
            0xFFB3261E.toInt(), // Crimson
            0xFF984061.toInt(), // Berry Rose
            0xFF8C5000.toInt(), // Amber
            0xFF475D92.toInt()  // Slate Indigo
        )

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
        }

        fun fromJson(obj: JSONObject): WebAppItem {
            val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
            return WebAppItem(
                id = id,
                name = obj.optString("name", "Web App"),
                url = obj.optString("url", "https://example.com"),
                category = obj.optString("category", "General").ifBlank { "General" },
                isFavorite = obj.optBoolean("isFavorite", false),
                requireBiometricLock = obj.optBoolean("requireBiometricLock", false),
                accentColor = obj.optInt("accentColor", DEFAULT_ACCENT_COLOR),
                iconMode = IconMode.fromKey(obj.optString("iconMode")),
                customIconText = obj.optString("customIconText", ""),
                customSvg = obj.optString("customSvg", ""),
                profileName = obj.optString("profileName").ifBlank { "app_$id" },
                isolateEnvironment = obj.optBoolean("isolateEnvironment", true),
                desktopMode = obj.optBoolean("desktopMode", false),
                customUserAgent = obj.optString("customUserAgent", ""),
                javaScriptEnabled = obj.optBoolean("javaScriptEnabled", true),
                domStorageEnabled = obj.optBoolean("domStorageEnabled", true),
                allowThirdPartyCookies = obj.optBoolean("allowThirdPartyCookies", true),
                allowPopups = obj.optBoolean("allowPopups", true),
                allowCameraMic = obj.optBoolean("allowCameraMic", true),
                allowLocation = obj.optBoolean("allowLocation", true),
                allowDownloads = obj.optBoolean("allowDownloads", true),
                adBlockEnabled = obj.optBoolean("adBlockEnabled", true),
                forceDarkWeb = obj.optBoolean("forceDarkWeb", false),
                immersiveMode = obj.optBoolean("immersiveMode", false),
                showToolbar = obj.optBoolean("showToolbar", true),
                pullToRefresh = obj.optBoolean("pullToRefresh", true),
                keepAwakeInBackground = obj.optBoolean("keepAwakeInBackground", false),
                engine = WebEngine.fromKey(obj.optString("engine")),
                externalLinkMode = ExternalLinkMode.fromKey(obj.optString("externalLinkMode")),
                customCss = obj.optString("customCss", ""),
                customJs = obj.optString("customJs", ""),
                textZoom = obj.optInt("textZoom", 100).coerceIn(50, 200),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                lastOpenedAt = obj.optLong("lastOpenedAt", 0L)
            )
        }
    }
}
