package com.zhizhi.reader.model

import org.json.JSONArray
import org.json.JSONObject

data class BookMeta(
    val id: String,
    val courseId: String,
    val title: String,
    val subtitle: String = "",
    val mode: String = "standard",
    val unitCount: Int = 0,
    val readUnitCount: Int = 0,
    val progressPercent: Int = 0,
    val highlightCount: Int = 0,
    val noteCount: Int = 0,
    val strokeCount: Int = 0,
    val lastUnitId: String = "",
    val lastUnitTitle: String = "",
    val importedAt: Long = System.currentTimeMillis(),
    val lastOpenedAt: Long = 0L,
    val isSample: Boolean = false,
    val generation: Long = 1L,
    val htmlFile: String = "book.html"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("courseId", courseId)
        put("title", title)
        put("subtitle", subtitle)
        put("mode", mode)
        put("unitCount", unitCount)
        put("readUnitCount", readUnitCount)
        put("progressPercent", progressPercent.coerceIn(0, 100))
        put("highlightCount", highlightCount.coerceAtLeast(0))
        put("noteCount", noteCount.coerceAtLeast(0))
        put("strokeCount", strokeCount.coerceAtLeast(0))
        put("lastUnitId", lastUnitId)
        put("lastUnitTitle", lastUnitTitle)
        put("importedAt", importedAt)
        put("lastOpenedAt", lastOpenedAt)
        put("isSample", isSample)
        put("generation", generation.coerceAtLeast(1L))
        put("htmlFile", htmlFile.ifBlank { "book.html" })
    }

    companion object {
        fun fromJson(obj: JSONObject): BookMeta = BookMeta(
            id = obj.optString("id", ""),
            courseId = obj.optString("courseId", ""),
            title = obj.optString("title", "未命名手册"),
            subtitle = obj.optString("subtitle", ""),
            mode = obj.optString("mode", "standard"),
            unitCount = obj.optInt("unitCount", 0).coerceAtLeast(0),
            readUnitCount = obj.optInt("readUnitCount", 0).coerceAtLeast(0),
            progressPercent = obj.optInt("progressPercent", 0).coerceIn(0, 100),
            highlightCount = obj.optInt("highlightCount", 0).coerceAtLeast(0),
            noteCount = obj.optInt("noteCount", 0).coerceAtLeast(0),
            strokeCount = obj.optInt("strokeCount", 0).coerceAtLeast(0),
            lastUnitId = obj.optString("lastUnitId", ""),
            lastUnitTitle = obj.optString("lastUnitTitle", ""),
            importedAt = obj.optLong("importedAt", 0L),
            lastOpenedAt = obj.optLong("lastOpenedAt", 0L),
            isSample = obj.optBoolean("isSample", false),
            generation = obj.optLong("generation", 1L).coerceAtLeast(1L),
            htmlFile = obj.optString("htmlFile", "book.html").ifBlank { "book.html" }
        )
    }
}

data class TextAnnotation(
    val id: String,
    val unitId: String,
    val unitTitle: String = "",
    val startOffset: Int,
    val endOffset: Int,
    val exact: String,
    val prefix: String = "",
    val suffix: String = "",
    val style: String = "highlight", // highlight | underline | textcolor
    val color: String = "yellow",    // yellow | green | blue | pink
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val unresolved: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("unitId", unitId)
        put("unitTitle", unitTitle)
        put("startOffset", startOffset)
        put("endOffset", endOffset)
        put("exact", exact)
        put("prefix", prefix)
        put("suffix", suffix)
        put("style", sanitizeStyle(style))
        put("color", sanitizeColor(color))
        put("note", note)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        if (unresolved) put("unresolved", true)
    }

    companion object {
        const val MAX_ID_LEN = 80
        const val MAX_EXACT_LEN = 10_000
        const val MAX_NOTE_LEN = 20_000
        const val MAX_CONTEXT_LEN = 128
        const val MAX_OFFSET = 5_000_000

        private val VALID_STYLES = setOf("highlight", "underline", "textcolor")
        private val VALID_COLORS = setOf("yellow", "green", "blue", "pink")

        fun sanitizeStyle(raw: String?): String =
            if (raw != null && raw in VALID_STYLES) raw else "highlight"

        fun sanitizeColor(raw: String?): String =
            if (raw != null && raw in VALID_COLORS) raw else "yellow"

        fun clampTimestamp(ts: Long, nowMs: Long = System.currentTimeMillis()): Long {
            val maxAllowed = nowMs + 86_400_000L // allow +24h clock skew, prevent MAX_VALUE dominance
            return ts.coerceIn(0L, maxAllowed)
        }

        fun fromJson(obj: JSONObject): TextAnnotation? {
            val id = obj.optString("id", "").trim()
            val exact = obj.optString("exact", "")
            if (id.isEmpty() || id.length > MAX_ID_LEN || exact.isEmpty() || exact.length > MAX_EXACT_LEN) {
                return null
            }
            val start = obj.optInt("startOffset", 0).coerceIn(0, MAX_OFFSET)
            val end = obj.optInt("endOffset", start + exact.length).coerceIn(start, MAX_OFFSET)
            val nowMs = System.currentTimeMillis()
            val created = clampTimestamp(obj.optLong("createdAt", nowMs), nowMs)
            val updated = clampTimestamp(obj.optLong("updatedAt", created), nowMs)
            val note = obj.optString("note", "").take(MAX_NOTE_LEN)
            return TextAnnotation(
                id = id,
                unitId = obj.optString("unitId", "__doc__").take(120),
                unitTitle = obj.optString("unitTitle", "").take(160),
                startOffset = start,
                endOffset = end,
                exact = exact,
                prefix = obj.optString("prefix", "").take(MAX_CONTEXT_LEN),
                suffix = obj.optString("suffix", "").take(MAX_CONTEXT_LEN),
                style = sanitizeStyle(obj.optString("style", "highlight")),
                color = sanitizeColor(obj.optString("color", "yellow")),
                note = note,
                createdAt = created,
                updatedAt = updated,
                unresolved = obj.optBoolean("unresolved", false)
            )
        }
    }
}

data class StrokePoint(
    val x: Double, // normalized 0..1 relative to unit SVG width
    val y: Double  // CSS px relative to unit SVG top
) {
    fun toJson(): JSONArray = JSONArray().apply {
        put(x)
        put(y)
    }

    companion object {
        const val MAX_Y_PX = 250_000.0

        fun fromJson(arr: JSONArray): StrokePoint? {
            if (arr.length() < 2) return null
            val x = arr.optDouble(0, Double.NaN)
            val y = arr.optDouble(1, Double.NaN)
            if (!x.isFinite() || !y.isFinite()) return null
            return StrokePoint(x.coerceIn(0.0, 1.0), y.coerceIn(0.0, MAX_Y_PX))
        }
    }
}

data class InkStroke(
    val id: String,
    val unitId: String,
    val kind: String = "pen", // pen | hl (freehand persistent highlighter)
    val color: String = "red", // red | pink | blue | green | yellow
    val width: Double = 2.6,
    val opacity: Double = 0.88,
    val refWidth: Double = 900.0,
    val smooth: String = "legacy", // off | light | strong | legacy
    val points: List<StrokePoint>,
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("unitId", unitId)
        val cleanKind = sanitizeKind(kind)
        if (cleanKind != "pen") put("kind", cleanKind)
        put("color", sanitizeColor(color))
        put("width", width.coerceIn(1.0, 28.0))
        put("opacity", opacity.coerceIn(0.1, 1.0))
        put("refWidth", refWidth.coerceIn(100.0, 10_000.0))
        put("smooth", sanitizeSmooth(smooth))
        put("points", JSONArray().apply { points.forEach { put(it.toJson()) } })
        put("createdAt", createdAt)
    }

    companion object {
        const val MAX_POINTS_PER_STROKE = 600
        private val VALID_COLORS = setOf("red", "pink", "blue", "green", "yellow")
        private val VALID_SMOOTH = setOf("off", "light", "strong", "legacy")
        private val VALID_KINDS = setOf("pen", "hl")

        fun sanitizeColor(raw: String?): String =
            if (raw != null && raw in VALID_COLORS) raw else "red"

        fun sanitizeSmooth(raw: String?): String =
            if (raw != null && raw in VALID_SMOOTH) raw else "legacy"

        fun sanitizeKind(raw: String?): String =
            if (raw != null && raw in VALID_KINDS) raw else "pen"

        fun fromJson(obj: JSONObject): InkStroke? {
            val id = obj.optString("id", "").trim()
            if (id.isEmpty() || id.length > TextAnnotation.MAX_ID_LEN) return null
            val ptsArr = obj.optJSONArray("points") ?: return null
            if (ptsArr.length() < 2 || ptsArr.length() > MAX_POINTS_PER_STROKE) return null
            val pts = ArrayList<StrokePoint>(ptsArr.length())
            for (i in 0 until ptsArr.length()) {
                val pair = ptsArr.optJSONArray(i) ?: continue
                StrokePoint.fromJson(pair)?.let { pts.add(it) }
            }
            if (pts.size < 2) return null
            val nowMs = System.currentTimeMillis()
            val kind = sanitizeKind(obj.optString("kind", "pen"))
            val defaultWidth = if (kind == "hl") 20.0 else 2.6
            val defaultOpacity = if (kind == "hl") 0.42 else 0.88
            return InkStroke(
                id = id,
                unitId = obj.optString("unitId", "__doc__").take(120),
                kind = kind,
                color = sanitizeColor(obj.optString("color", if (kind == "hl") "yellow" else "red")),
                width = obj.optDouble("width", defaultWidth).takeIf { it.isFinite() }?.coerceIn(1.0, 28.0) ?: defaultWidth,
                opacity = obj.optDouble("opacity", defaultOpacity).takeIf { it.isFinite() }?.coerceIn(0.1, 1.0) ?: defaultOpacity,
                refWidth = obj.optDouble("refWidth", 900.0).takeIf { it.isFinite() }?.coerceIn(100.0, 10_000.0) ?: 900.0,
                smooth = sanitizeSmooth(obj.optString("smooth", "legacy")),
                points = pts,
                createdAt = TextAnnotation.clampTimestamp(obj.optLong("createdAt", nowMs), nowMs)
            )
        }
    }
}

data class BookAnnotations(
    val version: Int = CURRENT_VERSION,
    val revision: Long = 0L,
    val bookId: String,
    val updatedAt: Long = System.currentTimeMillis(),
    val highlights: List<TextAnnotation> = emptyList(),
    val strokes: List<InkStroke> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("version", version)
        put("revision", revision.coerceAtLeast(0L))
        put("bookId", bookId)
        put("updatedAt", updatedAt)
        put("highlights", JSONArray().apply { highlights.forEach { put(it.toJson()) } })
        put("strokes", JSONArray().apply { strokes.forEach { put(it.toJson()) } })
    }

    companion object {
        const val CURRENT_VERSION = 1
        const val MAX_HIGHLIGHTS = 5_000
        const val MAX_STROKES = 3_000

        fun empty(bookId: String): BookAnnotations = BookAnnotations(
            version = CURRENT_VERSION,
            revision = 0L,
            bookId = bookId,
            updatedAt = 0L,
            highlights = emptyList(),
            strokes = emptyList()
        )

        /**
         * Strict parser used for bridge payloads & backup preflight.
         * Rejects unknown schema versions, missing required arrays, oversized counts, and duplicate IDs.
         */
        fun fromJsonStrict(obj: JSONObject, expectedBookId: String): BookAnnotations {
            val ver = obj.optInt("version", -1)
            require(ver == CURRENT_VERSION) { "不支持的批注数据版本：$ver" }
            val hlArr = obj.optJSONArray("highlights")
                ?: throw IllegalArgumentException("批注数据缺少 highlights 字段")
            val stArr = obj.optJSONArray("strokes")
                ?: throw IllegalArgumentException("批注数据缺少 strokes 字段")
            require(hlArr.length() <= MAX_HIGHLIGHTS) { "单本书高亮数量超过上限 ($MAX_HIGHLIGHTS)" }
            require(stArr.length() <= MAX_STROKES) { "单本书圈画数量超过上限 ($MAX_STROKES)" }

            val seenHl = HashSet<String>(hlArr.length())
            val hlList = ArrayList<TextAnnotation>(hlArr.length())
            for (i in 0 until hlArr.length()) {
                val item = hlArr.optJSONObject(i)
                    ?: throw IllegalArgumentException("highlights[$i] 格式无效")
                val parsed = TextAnnotation.fromJson(item)
                    ?: throw IllegalArgumentException("highlights[$i] 缺少必要字段或超长")
                require(seenHl.add(parsed.id)) { "highlights 存在重复 ID: ${parsed.id}" }
                hlList.add(parsed)
            }

            val seenSt = HashSet<String>(stArr.length())
            val stList = ArrayList<InkStroke>(stArr.length())
            for (i in 0 until stArr.length()) {
                val item = stArr.optJSONObject(i)
                    ?: throw IllegalArgumentException("strokes[$i] 格式无效")
                val parsed = InkStroke.fromJson(item)
                    ?: throw IllegalArgumentException("strokes[$i] 坐标无效或点数超限")
                require(seenSt.add(parsed.id)) { "strokes 存在重复 ID: ${parsed.id}" }
                stList.add(parsed)
            }

            val rev = obj.optLong("revision", 0L).coerceAtLeast(0L)
            val nowMs = System.currentTimeMillis()
            val updatedAt = TextAnnotation.clampTimestamp(obj.optLong("updatedAt", nowMs), nowMs)
            return BookAnnotations(
                version = ver,
                revision = rev,
                bookId = expectedBookId,
                updatedAt = updatedAt,
                highlights = hlList,
                strokes = stList
            )
        }
    }
}

class CorruptDataException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class ImportPreview(
    val courseId: String,
    val title: String,
    val subtitle: String,
    val mode: String,
    val unitCount: Int,
    val existingBook: BookMeta?
)

data class ImportResult(
    val book: BookMeta,
    val updatedExisting: Boolean
)

data class SaveResult(
    val accepted: Boolean,
    val committedRevision: Long,
    val updatedMeta: BookMeta?
)

data class BackupImportSummary(
    val matchedBooks: Int,
    val addedHighlights: Int,
    val updatedHighlights: Int,
    val addedStrokes: Int,
    val skippedBooks: Int
)
