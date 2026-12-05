package com.litewebapps.app.util

import android.content.Context
import android.net.Uri
import android.util.LruCache
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/**
 * Resolves @import rules and rewrites external url(...) assets to same-origin virtual endpoints
 * so custom CSS themes (like BetterDiscord/Vencord themes) work even under strict site CSPs.
 */
object CssThemeResolver {
    const val ASSET_PATH = "/__liteweb_asset__"
    private const val QUERY_URL = "u"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val IMPORT_REGEX = Regex(
        """@import\s+(?:url\(\s*(['"]?)([^'")]+)\1\s*\)|(['"])([^'"]+)\3)([^;]*);""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val URL_FUNC_REGEX = Regex(
        """url\(\s*(['"]?)([^'")]+)\1\s*\)""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val CHARSET_REGEX = Regex("""@charset\s+(['"])[^'"]+\1\s*;""", RegexOption.IGNORE_CASE)

    private val resolvedCache = object : LruCache<String, String>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: String): Int = value.length * 2
    }

    fun resolveCss(
        context: Context,
        rawCss: String,
        forceRefresh: Boolean = false,
        inlineExternalUrlsAsData: Boolean = false
    ): String {
        val trimmed = rawCss.trim()
        if (trimmed.isEmpty()) return ""
        val key = sha256("${if (inlineExternalUrlsAsData) "data:" else "proxy:"}$trimmed")
        if (!forceRefresh) {
            synchronized(resolvedCache) { resolvedCache.get(key) }?.let { return it }
        }
        val visited = HashSet<String>()
        val resolved = resolveRecursive(
            context,
            trimmed,
            baseUri = null,
            depth = 0,
            visited = visited,
            inlineExternalUrlsAsData = inlineExternalUrlsAsData
        ).replace(CHARSET_REGEX, "")
        if (resolved.length * 2 <= 3 * 1024 * 1024) {
            synchronized(resolvedCache) { resolvedCache.put(key, resolved) }
        }
        return resolved
    }

    fun clearCache(context: Context) {
        synchronized(resolvedCache) { resolvedCache.evictAll() }
        File(context.cacheDir, "css_assets").deleteRecursively()
    }

    fun isVirtualAssetRequest(uri: Uri): Boolean = uri.path == ASSET_PATH

    fun serveVirtualAsset(context: Context, uri: Uri): WebResourceResponse {
        val targetUrl = uri.getQueryParameter(QUERY_URL)
            ?: return emptyNotFound()
        return try {
            val cacheDir = File(context.cacheDir, "css_assets").apply { if (!exists()) mkdirs() }
            val hash = sha256(targetUrl)
            val dataFile = File(cacheDir, "$hash.bin")
            val mimeFile = File(cacheDir, "$hash.mime")

            if (!dataFile.exists() || dataFile.length() == 0L) {
                val downloaded = fetchBytes(targetUrl, accept = "*/*", maxBytes = 8 * 1024 * 1024)
                    ?: return emptyNotFound()
                val mime = inferMimeType(targetUrl, downloaded.first)
                dataFile.writeBytes(downloaded.second)
                mimeFile.writeText(mime)
            }

            val mime = if (mimeFile.exists()) mimeFile.readText().trim().ifEmpty { "application/octet-stream" } else "application/octet-stream"
            val headers = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "public, max-age=86400"
            )
            WebResourceResponse(mime, null, 200, "OK", headers, FileInputStream(dataFile))
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun resolveRecursive(
        context: Context,
        css: String,
        baseUri: URI?,
        depth: Int,
        visited: MutableSet<String>,
        inlineExternalUrlsAsData: Boolean
    ): String {
        if (depth > 4) return css

        // First rewrite non-@import url(...) references inside this stylesheet
        val sb = StringBuilder()
        var lastIndex = 0
        for (match in IMPORT_REGEX.findAll(css)) {
            val before = css.substring(lastIndex, match.range.first)
            sb.append(rewriteUrls(context, before, baseUri, inlineExternalUrlsAsData))
            lastIndex = match.range.last + 1

            val rawImportUrl = (match.groupValues[2].ifEmpty { match.groupValues[4] }).trim()
            val mediaQuery = match.groupValues[5].trim()
            // Skip @import rules that sit inside a /* ... */ block comment
            val openComment = sb.lastIndexOf("/*")
            val closeComment = sb.lastIndexOf("*/")
            if (openComment > closeComment) {
                sb.append(match.value)
                continue
            }
            val resolvedUrl = resolveAgainst(baseUri, rawImportUrl)
            if (resolvedUrl == null || !visited.add(resolvedUrl)) {
                continue
            }

            val fetchedCss = fetchCssText(context, resolvedUrl)
            if (fetchedCss != null) {
                val childBase = runCatching { URI(resolvedUrl) }.getOrNull()
                val inlined = resolveRecursive(
                    context,
                    fetchedCss,
                    childBase,
                    depth + 1,
                    visited,
                    inlineExternalUrlsAsData
                ).replace(CHARSET_REGEX, "")
                if (mediaQuery.isNotEmpty()) {
                    sb.append("@media ").append(mediaQuery).append(" {\n").append(inlined).append("\n}\n")
                } else {
                    sb.append(inlined).append('\n')
                }
            }
        }
        sb.append(rewriteUrls(context, css.substring(lastIndex), baseUri, inlineExternalUrlsAsData))
        return sb.toString()
    }

    private fun rewriteUrls(
        context: Context,
        cssChunk: String,
        baseUri: URI?,
        inlineExternalUrlsAsData: Boolean
    ): String {
        return URL_FUNC_REGEX.replace(cssChunk) { match ->
            val raw = match.groupValues[2].trim()
            if (raw.isEmpty() ||
                raw.startsWith("data:", ignoreCase = true) ||
                raw.startsWith("blob:", ignoreCase = true) ||
                raw.startsWith("#") ||
                raw.startsWith(ASSET_PATH)
            ) {
                match.value
            } else {
                val abs = resolveAgainst(baseUri, raw) ?: return@replace match.value
                if (abs.startsWith("http://", ignoreCase = true) ||
                    abs.startsWith("https://", ignoreCase = true)
                ) {
                    if (inlineExternalUrlsAsData) {
                        fetchAsDataUri(context, abs)?.let { "url('$it')" } ?: "url('$abs')"
                    } else {
                        "url('$ASSET_PATH?$QUERY_URL=${Uri.encode(abs)}')"
                    }
                } else {
                    match.value
                }
            }
        }
    }

    private fun fetchAsDataUri(context: Context, targetUrl: String): String? {
        return try {
            val cacheDir = File(context.cacheDir, "css_assets").apply { if (!exists()) mkdirs() }
            val hash = sha256(targetUrl)
            val dataFile = File(cacheDir, "$hash.bin")
            val mimeFile = File(cacheDir, "$hash.mime")
            if (!dataFile.exists() || dataFile.length() == 0L) {
                val downloaded = fetchBytes(targetUrl, accept = "*/*", maxBytes = 3 * 1024 * 1024)
                    ?: return null
                val mime = inferMimeType(targetUrl, downloaded.first)
                dataFile.writeBytes(downloaded.second)
                mimeFile.writeText(mime)
            }
            if (dataFile.length() > 3 * 1024 * 1024) return null
            val mime = if (mimeFile.exists()) mimeFile.readText().trim().ifEmpty { "application/octet-stream" } else "application/octet-stream"
            val b64 = android.util.Base64.encodeToString(dataFile.readBytes(), android.util.Base64.NO_WRAP)
            "data:$mime;base64,$b64"
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveAgainst(baseUri: URI?, rawUrl: String): String? {
        return try {
            val cleaned = rawUrl.trim()
            if (cleaned.startsWith("//")) {
                "https:$cleaned"
            } else if (baseUri != null) {
                baseUri.resolve(cleaned).toString()
            } else {
                cleaned
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchCssText(context: Context, urlStr: String): String? {
        return try {
            val cacheDir = File(context.cacheDir, "css_assets").apply { if (!exists()) mkdirs() }
            val file = File(cacheDir, "${sha256(urlStr)}.css")
            if (file.exists() && (System.currentTimeMillis() - file.lastModified()) < 15 * 60 * 1000L) {
                return file.readText(Charsets.UTF_8)
            }
            val downloaded = fetchBytes(urlStr, accept = "text/css,*/*;q=0.1", maxBytes = 1536 * 1024)
                ?: return if (file.exists()) file.readText(Charsets.UTF_8) else null
            val text = String(downloaded.second, Charsets.UTF_8)
            file.writeText(text, Charsets.UTF_8)
            text
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchBytes(
        startUrl: String,
        accept: String,
        maxBytes: Int
    ): Pair<String?, ByteArray>? {
        var current = startUrl
        repeat(5) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 7000
                    readTimeout = 7000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", BROWSER_UA)
                    setRequestProperty("Accept", accept)
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    current = URI(current).resolve(loc).toString()
                    return@repeat
                }
                if (code in 200..299) {
                    val ct = conn.contentType?.substringBefore(';')?.trim()
                    conn.inputStream.use { input ->
                        val buf = ByteArray(8192)
                        val out = java.io.ByteArrayOutputStream()
                        var total = 0
                        while (total < maxBytes) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                            total += r
                        }
                        return ct to out.toByteArray()
                    }
                }
                return null
            } catch (_: Exception) {
                return null
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    private fun inferMimeType(urlStr: String, contentType: String?): String {
        if (!contentType.isNullOrBlank() && contentType != "application/octet-stream") {
            return contentType
        }
        val path = urlStr.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".png") -> "image/png"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".webp") -> "image/webp"
            path.endsWith(".gif") -> "image/gif"
            path.endsWith(".svg") -> "image/svg+xml"
            path.endsWith(".woff2") -> "font/woff2"
            path.endsWith(".woff") -> "font/woff"
            path.endsWith(".ttf") -> "font/ttf"
            path.endsWith(".otf") -> "font/otf"
            path.endsWith(".css") -> "text/css"
            else -> "application/octet-stream"
        }
    }

    private fun emptyNotFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
