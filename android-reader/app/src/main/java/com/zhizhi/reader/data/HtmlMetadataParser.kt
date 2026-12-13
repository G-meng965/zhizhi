package com.zhizhi.reader.data

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class ParsedHtmlMeta(
    val courseId: String,
    val storageSlug: String,
    val title: String,
    val subtitle: String,
    val mode: String,
    val unitCount: Int
)

object HtmlMetadataParser {
    private val HB_DATA_REGEX = Regex(
        pattern = """<script\b[^>]*\bid\s*=\s*["']hb-data["'][^>]*>(.*?)</script>""",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val TITLE_REGEX = Regex(
        pattern = """<title\b[^>]*>(.*?)</title>""",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val H1_REGEX = Regex(
        pattern = """<h1\b[^>]*>(.*?)</h1>""",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val DESC_REGEX = Regex(
        pattern = """<meta\b[^>]*\bname\s*=\s*["']description["'][^>]*\bcontent\s*=\s*["']([^"']*)["'][^>]*>""",
        options = setOf(RegexOption.IGNORE_CASE)
    )
    private val UNIT_ARTICLE_REGEX = Regex(
        pattern = """<article\b[^>]*\bclass\s*=\s*["'][^"']*\bunit\b[^"']*["']""",
        options = setOf(RegexOption.IGNORE_CASE)
    )
    private val TAG_STRIP_REGEX = Regex("""<[^>]+>""")

    fun looksLikeHtml(text: String): Boolean {
        val head = text.take(8192).lowercase()
        return head.contains("<!doctype html") ||
            head.contains("<html") ||
            head.contains("<head") ||
            head.contains("<body")
    }

    fun parse(html: String, fallbackFileName: String): ParsedHtmlMeta {
        val fallbackTitle = cleanFallbackName(fallbackFileName)
        val hbMatch = HB_DATA_REGEX.find(html)
        if (hbMatch != null) {
            val rawJson = hbMatch.groupValues[1].trim()
            val parsed = runCatching { JSONObject(rawJson) }.getOrNull()
            if (parsed != null) {
                val rawId = parsed.optString("id", "").trim()
                val title = parsed.optString("title", "").trim().ifBlank {
                    extractTitle(html) ?: fallbackTitle
                }
                val subtitle = parsed.optString("subtitle", "").trim().ifBlank {
                    parsed.optString("oneLiner", "").trim().ifBlank {
                        extractDescription(html).orEmpty()
                    }
                }
                val mode = parsed.optString("mode", "").trim().ifBlank { "standard" }
                val unitsArr = parsed.optJSONArray("units")
                val unitCount = unitsArr?.length() ?: UNIT_ARTICLE_REGEX.findAll(html).count()
                val exactCourseId = if (rawId.isNotEmpty()) {
                    "hb:$rawId"
                } else {
                    "digest:${sha256Hex(html).take(16)}"
                }
                val slug = sanitizeSlug(rawId.ifBlank { title })
                return ParsedHtmlMeta(
                    courseId = exactCourseId,
                    storageSlug = slug,
                    title = title,
                    subtitle = subtitle,
                    mode = mode,
                    unitCount = unitCount
                )
            }
        }

        val title = extractTitle(html) ?: extractH1(html) ?: fallbackTitle
        val desc = extractDescription(html).orEmpty()
        val unitCount = UNIT_ARTICLE_REGEX.findAll(html).count()
        // For generic HTML without hb-data, use content digest so distinct manuals sharing a title never collide
        val contentDigest = sha256Hex(html).take(16)
        val slug = sanitizeSlug(title.ifBlank { fallbackTitle })
        return ParsedHtmlMeta(
            courseId = "generic:$contentDigest",
            storageSlug = slug,
            title = title,
            subtitle = desc,
            mode = "generic",
            unitCount = unitCount
        )
    }

    fun sanitizeSlug(seed: String): String {
        val normalized = seed.trim().lowercase()
            .replace(Regex("""[^a-z0-9_-]+"""), "-")
            .trim('-', '_', '.')
        val hash = sha256Hex(seed.trim().ifBlank { "book" }).take(8)
        val base = when {
            normalized.length >= 3 -> "${normalized.take(36)}-$hash"
            normalized.isNotEmpty() -> "$normalized-$hash"
            else -> "book-$hash"
        }
        return if (AtomicFileStore.isSafeId(base)) base else "book-$hash"
    }

    fun cleanFallbackName(fileName: String): String {
        val stripped = fileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("""\.(html?|xhtml)$""", RegexOption.IGNORE_CASE), "")
            .trim()
        return stripped.ifBlank { "未命名学习手册" }
    }

    private fun extractTitle(html: String): String? {
        val m = TITLE_REGEX.find(html) ?: return null
        val t = unescapeHtml(TAG_STRIP_REGEX.replace(m.groupValues[1], "")).trim()
        return t.ifBlank { null }
    }

    private fun extractH1(html: String): String? {
        val m = H1_REGEX.find(html) ?: return null
        val t = unescapeHtml(TAG_STRIP_REGEX.replace(m.groupValues[1], "")).trim()
        return t.ifBlank { null }
    }

    private fun extractDescription(html: String): String? {
        val m = DESC_REGEX.find(html) ?: return null
        val d = unescapeHtml(m.groupValues[1]).trim()
        return d.ifBlank { null }
    }

    private fun unescapeHtml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
        .replace(Regex("""\s+"""), " ")

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }
}
