package com.zhizhi.reader.ui.reader

import android.content.Context
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import com.zhizhi.reader.data.AtomicFileStore
import com.zhizhi.reader.data.BookRepository
import com.zhizhi.reader.data.ThemePackRepository
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Strictly scoped offline asset handler for a single open ReaderActivity session:
 * - Uses a per-book isolated virtual origin (https://b-<bookId>.zhizhi.invalid) so DOM localStorage
 *   is isolated between books and never shared across imported HTML files.
 * - Serves ONLY the currently opened bookId at /books/<allowedBookId>/index.html
 * - Serves ONLY explicit allowlisted reader assets (/reader/annotator.css, fallback /reader/annotator.js,
 *   and dynamic validated theme override CSS at /reader/theme/<themeId>/<rev>.css)
 * - Applies strict offline CSP + Permissions-Policy blocking frames, media, workers, objects, forms, and network egress.
 */
class BookAssetPathHandler(
    private val context: Context,
    private val repository: BookRepository,
    private val allowedBookId: String,
    private val sessionToken: String,
    private val injectScriptTagFallback: Boolean = false,
    private val themePacks: ThemePackRepository? = null,
    private val activeThemeIdProvider: () -> String = { ThemePackRepository.DEFAULT_THEME_ID }
) : WebViewAssetLoader.PathHandler {

    override fun handle(path: String): WebResourceResponse {
        val cleanPath = path.trimStart('/')
        return when {
            cleanPath == "books/$allowedBookId/index.html" -> serveBookHtml()
            cleanPath == "reader/annotator.css" -> servePackagedAsset("reader/annotator.css", "text/css")
            cleanPath == "reader/annotator.js" && injectScriptTagFallback ->
                servePackagedAsset("reader/annotator.js", "application/javascript")
            cleanPath.startsWith("reader/theme/") -> serveThemeOverrideCss(cleanPath)
            else -> blocked(404, "Not Found")
        }
    }

    private fun serveThemeOverrideCss(cleanPath: String): WebResourceResponse {
        val repo = themePacks ?: return blocked(404, "Not Found")
        val match = THEME_OVERRIDE_PATH_REGEX.matchEntire(cleanPath) ?: return blocked(404, "Not Found")
        val themeId = match.groupValues[1]
        val css = repo.buildOverrideCss(themeId)
        val headers = mapOf(
            "Cache-Control" to "no-store, no-cache, must-revalidate",
            "X-Content-Type-Options" to "nosniff"
        )
        return WebResourceResponse(
            "text/css",
            "UTF-8",
            200,
            "OK",
            headers,
            ByteArrayInputStream(css.toByteArray(StandardCharsets.UTF_8))
        )
    }

    private fun serveBookHtml(): WebResourceResponse {
        if (!AtomicFileStore.isSafeId(allowedBookId)) return blocked(403, "Forbidden")
        val htmlFile = repository.getBookHtmlFile(allowedBookId) ?: return blocked(404, "Not Found")
        val rawHtml = runCatching { AtomicFileStore.readUtf8IfExists(htmlFile) }.getOrNull()
            ?: return blocked(404, "Not Found")
        val isVerifiedZhizhi = isVerifiedZhizhiHandbook(rawHtml)
        val effectiveTheme = themePacks?.resolveEffectiveThemeId(activeThemeIdProvider())
            ?: ThemePackRepository.BOOK_DEFAULT_ID
        val themeHref = if (themePacks != null && effectiveTheme != ThemePackRepository.BOOK_DEFAULT_ID) {
            themeOverrideUrl(allowedBookId, effectiveTheme, 1L)
        } else {
            null
        }
        val injected = injectReaderAssets(
            html = rawHtml,
            bookId = allowedBookId,
            sessionToken = sessionToken,
            includeScriptTag = injectScriptTagFallback,
            themeOverrideHref = themeHref
        )
        val bytes = injected.toByteArray(StandardCharsets.UTF_8)
        val headers = mapOf(
            "Cache-Control" to "no-store, no-cache, must-revalidate",
            "X-Content-Type-Options" to "nosniff",
            "Permissions-Policy" to OFFLINE_PERMISSIONS_POLICY,
            "Content-Security-Policy" to (if (isVerifiedZhizhi) BOOK_CSP_ZHIZHI else BOOK_CSP_GENERIC_STRICT)
        )
        return WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, ByteArrayInputStream(bytes))
    }

    private fun servePackagedAsset(assetPath: String, mime: String): WebResourceResponse {
        val finalBytes = if (assetPath.endsWith("annotator.js")) {
            buildWrappedAnnotatorJs(context, allowedBookId, sessionToken)
                ?.toByteArray(StandardCharsets.UTF_8)
                ?: return blocked(404, "Not Found")
        } else {
            runCatching {
                context.assets.open(assetPath).use { it.readBytes() }
            }.getOrNull() ?: return blocked(404, "Not Found")
        }

        val headers = mapOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff"
        )
        return WebResourceResponse(mime, "UTF-8", 200, "OK", headers, ByteArrayInputStream(finalBytes))
    }

    private fun blocked(code: Int, reason: String): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        code,
        reason,
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(reason.toByteArray(StandardCharsets.UTF_8))
    )

    companion object {
        private const val DOMAIN_SUFFIX = ".zhizhi.invalid"
        private const val OFFLINE_PERMISSIONS_POLICY =
            "camera=(), microphone=(), geolocation=(), usb=(), bluetooth=(), payment=()"

        // Verified Zhizhi handbooks require inline runtime.js + declarative calc Function()
        const val BOOK_CSP_ZHIZHI =
            "default-src 'self' 'unsafe-inline' data: blob:; " +
            "script-src 'self' 'unsafe-inline' 'unsafe-eval'; " +
            "style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data: blob:; " +
            "font-src 'self' data:; " +
            "media-src 'none'; frame-src 'none'; child-src 'none'; object-src 'none'; " +
            "connect-src 'none'; worker-src 'none'; manifest-src 'none'; " +
            "base-uri 'none'; form-action 'none';"

        // Unverified generic HTML: block ALL inline book scripts while still allowing packaged annotator
        const val BOOK_CSP_GENERIC_STRICT =
            "default-src 'self' data: blob:; " +
            "script-src 'self'; " +
            "style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data: blob:; " +
            "font-src 'self' data:; " +
            "media-src 'none'; frame-src 'none'; child-src 'none'; object-src 'none'; " +
            "connect-src 'none'; worker-src 'none'; manifest-src 'none'; " +
            "base-uri 'none'; form-action 'none';"

        /**
         * Early document-start egress lockdown: neutralizes non-HTTP renderer network transports
         * (WebRTC, WebSocket, EventSource, sendBeacon, ServiceWorker, BroadcastChannel) before
         * any imported book script can reference them.
         */
        private const val OFFLINE_EGRESS_LOCKDOWN_JS = """
(function(){
  'use strict';
  var blocked = ['RTCPeerConnection','webkitRTCPeerConnection','mozRTCPeerConnection','RTCDataChannel','WebSocket','EventSource','BroadcastChannel','SharedWorker','Worker'];
  for (var i = 0; i < blocked.length; i++) {
    try {
      Object.defineProperty(window, blocked[i], { value: undefined, writable: false, configurable: false });
    } catch (e) {}
  }
  try {
    if (navigator && typeof navigator.sendBeacon === 'function') {
      Object.defineProperty(navigator, 'sendBeacon', { value: function(){ return false; }, writable: false, configurable: false });
    }
  } catch (e) {}
  try {
    if (navigator && 'serviceWorker' in navigator) {
      Object.defineProperty(navigator, 'serviceWorker', { value: undefined, writable: false, configurable: false });
    }
  } catch (e) {}
})();
"""

        private val ZHIZHI_GENERATOR_REGEX = Regex(
            """<meta\b[^>]*name\s*=\s*["']generator["'][^>]*content\s*=\s*["']zhizhi-study-handbook""",
            RegexOption.IGNORE_CASE
        )
        private val HB_DATA_MARKER_REGEX = Regex(
            """<script\b[^>]*id\s*=\s*["']hb-data["']""",
            RegexOption.IGNORE_CASE
        )

        fun isVerifiedZhizhiHandbook(html: String): Boolean =
            ZHIZHI_GENERATOR_REGEX.containsMatchIn(html) || HB_DATA_MARKER_REGEX.containsMatchIn(html)

        private val DOCTYPE_REGEX = Regex("""^\s*<!DOCTYPE\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val SCRIPT_OR_COMMENT_REGEX = Regex(
            """<!--[\s\S]*?-->|<script\b[^>]*>[\s\S]*?</script\s*>|<style\b[^>]*>[\s\S]*?</style\s*>""",
            RegexOption.IGNORE_CASE
        )
        private val HEAD_OPEN_REGEX = Regex("""<head\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val HEAD_CLOSE_REGEX = Regex("""</head\s*>""", RegexOption.IGNORE_CASE)
        private val BODY_CLOSE_REGEX = Regex("""</body\s*>""", RegexOption.IGNORE_CASE)
        private val THEME_OVERRIDE_PATH_REGEX = Regex("""^reader/theme/([A-Za-z0-9_-]{2,48})/([0-9]{1,12})\.css$""")

        fun bookDomain(bookId: String): String {
            val cleaned = bookId.lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9-]"), "-")
                .replace(Regex("-+"), "-")
                .trim('-')
                .take(46)
                .ifBlank { "book" }
            return "b-$cleaned$DOMAIN_SUFFIX"
        }

        fun bookOrigin(bookId: String): String = "https://${bookDomain(bookId)}"

        fun bookUrl(bookId: String): String = "${bookOrigin(bookId)}/books/$bookId/index.html"

        fun themeOverrideUrl(bookId: String, themeId: String, rev: Long): String =
            "${bookOrigin(bookId)}/reader/theme/$themeId/${rev.coerceAtLeast(1L)}.css"

        fun buildWrappedAnnotatorJs(
            context: Context,
            allowedBookId: String,
            sessionToken: String
        ): String? {
            val raw = runCatching {
                context.assets.open("reader/annotator.js").use { it.readBytes() }
            }.getOrNull() ?: return null
            val body = String(raw, StandardCharsets.UTF_8)
            return OFFLINE_EGRESS_LOCKDOWN_JS +
                "\n(function(__ZZ_SESSION_TOKEN__,__ZZ_BOOK_ID__){\n" +
                body +
                "\n})(${JSONObject.quote(sessionToken)},${JSONObject.quote(allowedBookId)});"
        }

        /**
         * Parser-safe tag insertion:
         * - Masks HTML comments, <script>, and <style> bodies before locating <head>, </head>, and </body>.
         * - Preserves <!DOCTYPE html> at index 0 if </head> is absent.
         * - When includeScriptTag=true (legacy WebView fallback), places annotator.js at start of <head>
         *   so it captures and locks the native channel before any book script runs.
         */
        fun injectReaderAssets(
            html: String,
            bookId: String,
            sessionToken: String = "",
            includeScriptTag: Boolean = true,
            themeOverrideHref: String? = null
        ): String {
            val origin = bookOrigin(bookId)
            val themeLinkTag = if (!themeOverrideHref.isNullOrBlank()) {
                """<link id="zz-theme-override" rel="stylesheet" href="$themeOverrideHref">"""
            } else {
                ""
            }
            val cssTag = """<link rel="stylesheet" href="$origin/reader/annotator.css">$themeLinkTag"""
            val jsTag = """<script src="$origin/reader/annotator.js"></script>"""

            val masked = maskCommentsAndScripts(html)
            val headOpenEnd = HEAD_OPEN_REGEX.find(masked)?.range?.last?.plus(1)
            val headCloseIdx = HEAD_CLOSE_REGEX.find(masked)?.range?.first
            val bodyCloseIdx = BODY_CLOSE_REGEX.findAll(masked).lastOrNull()?.range?.first

            var out = html
            var shift = 0

            // Fallback script tag goes right after <head> so it executes before any inline book script
            if (includeScriptTag && headOpenEnd != null) {
                out = out.substring(0, headOpenEnd) + jsTag + out.substring(headOpenEnd)
                shift += jsTag.length
            }

            if (headCloseIdx != null) {
                val pos = (headCloseIdx + shift).coerceIn(0, out.length)
                out = out.substring(0, pos) + cssTag + out.substring(pos)
                shift += cssTag.length
            } else {
                val doctypeMatch = DOCTYPE_REGEX.find(out)
                val prefix = if (includeScriptTag && headOpenEnd == null) "$jsTag\n$cssTag" else cssTag
                if (doctypeMatch != null) {
                    val pos = doctypeMatch.range.last + 1
                    out = out.substring(0, pos) + "\n" + prefix + out.substring(pos)
                    shift += prefix.length + 1
                } else {
                    out = prefix + "\n" + out
                    shift += prefix.length + 1
                }
            }

            if (includeScriptTag && headOpenEnd == null && headCloseIdx != null) {
                if (bodyCloseIdx != null) {
                    val pos = (bodyCloseIdx + shift).coerceIn(0, out.length)
                    out = out.substring(0, pos) + jsTag + out.substring(pos)
                } else {
                    out = out + "\n" + jsTag
                }
            }
            return out
        }

        private fun maskCommentsAndScripts(html: String): String {
            val chars = html.toCharArray()
            for (m in SCRIPT_OR_COMMENT_REGEX.findAll(html)) {
                for (i in m.range.first..m.range.last) {
                    chars[i] = ' '
                }
            }
            return String(chars)
        }
    }
}
