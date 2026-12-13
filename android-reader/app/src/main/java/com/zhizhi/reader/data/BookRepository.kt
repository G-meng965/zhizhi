package com.zhizhi.reader.data

import com.zhizhi.reader.model.BackupImportSummary
import com.zhizhi.reader.model.BookAnnotations
import com.zhizhi.reader.model.BookMeta
import com.zhizhi.reader.model.CorruptDataException
import com.zhizhi.reader.model.ImportPreview
import com.zhizhi.reader.model.ImportResult
import com.zhizhi.reader.model.InkStroke
import com.zhizhi.reader.model.SaveResult
import com.zhizhi.reader.model.TextAnnotation
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class BookRepository(private val booksRootDir: File) {
    companion object {
        const val MAX_HTML_BYTES = 30 * 1024 * 1024 // 30 MB bounded offline handbook cap
        const val MAX_BACKUP_BYTES = 64 * 1024 * 1024 // 64 MB so multi-book backups always re-import cleanly
        const val BOOK_HTML_FILE = "book.html"
        const val META_JSON_FILE = "meta.json"
        const val ANNOTATIONS_JSON_FILE = "annotations.json"
        const val BACKUP_FORMAT = "zhizhi-reader-backup"
        const val BACKUP_VERSION = 1
    }

    init {
        if (!booksRootDir.exists()) {
            booksRootDir.mkdirs()
        }
    }

    @Synchronized
    fun listBooks(): List<BookMeta> {
        val children = booksRootDir.listFiles() ?: return emptyList()
        val result = ArrayList<BookMeta>()
        for (dir in children) {
            if (!dir.isDirectory || !AtomicFileStore.isSafeId(dir.name)) continue
            val meta = readMetaOrNullLocked(dir) ?: continue
            val htmlFile = resolveHtmlFileLocked(dir, meta) ?: continue
            if (!htmlFile.isFile) continue
            result.add(meta)
        }
        return result.sortedWith(
            compareByDescending<BookMeta> { maxOf(it.lastOpenedAt, it.importedAt) }
                .thenBy { it.title }
        )
    }

    @Synchronized
    fun getBook(bookId: String): BookMeta? {
        if (!AtomicFileStore.isSafeId(bookId)) return null
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        val meta = readMetaOrNullLocked(dir) ?: return null
        val html = resolveHtmlFileLocked(dir, meta) ?: return null
        return if (html.isFile) meta else null
    }

    @Synchronized
    fun getBookHtmlFile(bookId: String): File? {
        if (!AtomicFileStore.isSafeId(bookId)) return null
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        val meta = readMetaOrNullLocked(dir) ?: return null
        val html = resolveHtmlFileLocked(dir, meta) ?: return null
        return if (html.isFile) html else null
    }

    @Synchronized
    fun inspectHtmlForImport(rawHtmlBytes: ByteArray, fallbackFileName: String): ImportPreview {
        require(rawHtmlBytes.isNotEmpty()) { "导入文件为空" }
        require(rawHtmlBytes.size <= MAX_HTML_BYTES) { "HTML 文件过大（超过 30 MB）" }
        val htmlText = String(rawHtmlBytes, StandardCharsets.UTF_8)
        require(HtmlMetadataParser.looksLikeHtml(htmlText)) { "所选文件不是有效的 HTML 网页文档" }
        val parsed = HtmlMetadataParser.parse(htmlText, fallbackFileName)
        val existing = listBooks().firstOrNull { it.courseId == parsed.courseId }
        return ImportPreview(
            courseId = parsed.courseId,
            title = parsed.title,
            subtitle = parsed.subtitle,
            mode = parsed.mode,
            unitCount = parsed.unitCount,
            existingBook = existing
        )
    }

    /**
     * Stages HTML into a generation-versioned filename (`book.g<gen>.html`) and publishes
     * both generation & htmlFile pointer in ONE atomic `meta.json` commit.
     * Deleting and re-importing allocates a fresh unique local incarnation ID.
     */
    @Synchronized
    @Throws(IOException::class)
    fun importHtml(
        rawHtmlBytes: ByteArray,
        fallbackFileName: String,
        isSample: Boolean = false,
        overrideBookId: String? = null,
        replaceMatchingCourse: Boolean = true
    ): ImportResult {
        require(rawHtmlBytes.isNotEmpty()) { "导入文件为空" }
        require(rawHtmlBytes.size <= MAX_HTML_BYTES) { "HTML 文件过大（超过 30 MB）" }

        val htmlText = String(rawHtmlBytes, StandardCharsets.UTF_8)
        require(HtmlMetadataParser.looksLikeHtml(htmlText)) { "所选文件不是有效的 HTML 网页文档" }

        val parsed = HtmlMetadataParser.parse(htmlText, fallbackFileName)
        val existing = when {
            overrideBookId != null && AtomicFileStore.isSafeId(overrideBookId) -> getBook(overrideBookId)
            replaceMatchingCourse -> listBooks().firstOrNull { it.courseId == parsed.courseId }
            else -> null
        }

        val now = System.currentTimeMillis()
        val targetId = existing?.id ?: allocateFreshIncarnationIdLocked(parsed.storageSlug)
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, targetId)
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IOException("无法创建书籍存储目录：$targetId")
        }

        val existingAnnotations = if (existing != null) {
            loadAnnotationsStrictLocked(dir, targetId)
        } else {
            BookAnnotations.empty(targetId)
        }

        val nextGen = (existing?.generation ?: 0L) + 1L
        val versionedHtmlName = "book.g$nextGen.html"
        val prevHtmlName = existing?.htmlFile

        // 1. Stage new versioned HTML atomically (old generation's HTML remains untouched until meta.json commits!)
        AtomicFileStore.writeBytesAtomic(File(dir, versionedHtmlName), rawHtmlBytes)

        val annFile = File(dir, ANNOTATIONS_JSON_FILE)
        if (!annFile.exists()) {
            AtomicFileStore.writeUtf8Atomic(annFile, BookAnnotations.empty(targetId).toJson().toString())
        }

        val meta = if (existing != null) {
            existing.copy(
                courseId = parsed.courseId,
                title = parsed.title.ifBlank { existing.title },
                subtitle = parsed.subtitle.ifBlank { existing.subtitle },
                mode = parsed.mode,
                unitCount = if (parsed.unitCount > 0) parsed.unitCount else existing.unitCount,
                highlightCount = existingAnnotations.highlights.size,
                noteCount = existingAnnotations.highlights.count { it.note.isNotBlank() },
                strokeCount = existingAnnotations.strokes.size,
                importedAt = now,
                isSample = existing.isSample && isSample,
                generation = nextGen,
                htmlFile = versionedHtmlName
            )
        } else {
            BookMeta(
                id = targetId,
                courseId = parsed.courseId,
                title = parsed.title,
                subtitle = parsed.subtitle,
                mode = parsed.mode,
                unitCount = parsed.unitCount,
                importedAt = now,
                lastOpenedAt = 0L,
                isSample = isSample,
                generation = nextGen,
                htmlFile = versionedHtmlName
            )
        }

        // 2. Single atomic commit flipping both htmlFile pointer and generation
        writeMetaLocked(dir, meta)

        // 3. Best-effort cleanup of superseded HTML file after commit
        if (!prevHtmlName.isNullOrBlank() && prevHtmlName != versionedHtmlName && AtomicFileStore.isSafeId(prevHtmlName)) {
            runCatching { File(dir, prevHtmlName).delete() }
        }
        return ImportResult(book = meta, updatedExisting = existing != null)
    }

    @Synchronized
    @Throws(IOException::class)
    fun markOpened(bookId: String): BookMeta? {
        if (!AtomicFileStore.isSafeId(bookId)) return null
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        val cur = readMetaOrNullLocked(dir) ?: return null
        val updated = cur.copy(lastOpenedAt = System.currentTimeMillis())
        writeMetaLocked(dir, updated)
        return updated
    }

    @Synchronized
    @Throws(IOException::class)
    fun updateTitle(bookId: String, newTitle: String): BookMeta? {
        val cleaned = newTitle.trim().take(120)
        require(cleaned.isNotEmpty()) { "书名不能为空" }
        if (!AtomicFileStore.isSafeId(bookId)) return null
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        val cur = readMetaOrNullLocked(dir) ?: return null
        val updated = cur.copy(title = cleaned)
        writeMetaLocked(dir, updated)
        return updated
    }

    @Synchronized
    fun deleteBook(bookId: String): Boolean {
        if (!AtomicFileStore.isSafeId(bookId)) return false
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        if (!dir.exists()) return false
        return AtomicFileStore.deleteRecursivelySafe(booksRootDir, dir)
    }

    @Synchronized
    @Throws(IOException::class, CorruptDataException::class)
    fun loadAnnotationsStrict(bookId: String): BookAnnotations {
        require(AtomicFileStore.isSafeId(bookId)) { "无效书籍标识" }
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        return loadAnnotationsStrictLocked(dir, bookId)
    }

    @Synchronized
    fun loadAnnotations(bookId: String): BookAnnotations =
        runCatching { loadAnnotationsStrict(bookId) }.getOrElse { BookAnnotations.empty(bookId) }

    /**
     * Exact base-revision Optimistic Concurrency Control + generation guard.
     * - Rejects any save whose [expectedBaseRevision] does not match disk's committed revision,
     *   making it impossible for a stale reader instance to overwrite newer edits or restored data.
     * - Assigns `nextRevision = currentAnn.revision + 1L` authoritatively on disk.
     */
    @Synchronized
    @Throws(IOException::class, CorruptDataException::class)
    fun saveAnnotations(
        bookId: String,
        annotations: BookAnnotations,
        expectedGeneration: Long? = null,
        expectedBaseRevision: Long? = null
    ): SaveResult {
        if (!AtomicFileStore.isSafeId(bookId)) return SaveResult(false, 0L, null)
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        val curMeta = readMetaOrNullLocked(dir) ?: return SaveResult(false, 0L, null)
        if (resolveHtmlFileLocked(dir, curMeta)?.isFile != true) return SaveResult(false, 0L, null)
        if (expectedGeneration != null && curMeta.generation != expectedGeneration) {
            return SaveResult(false, 0L, null)
        }

        val currentAnn = loadAnnotationsStrictLocked(dir, bookId)
        if (expectedBaseRevision != null && expectedBaseRevision != currentAnn.revision) {
            return SaveResult(false, currentAnn.revision, curMeta)
        }

        require(annotations.highlights.size <= BookAnnotations.MAX_HIGHLIGHTS) {
            "单本书高亮数量超过上限 (${BookAnnotations.MAX_HIGHLIGHTS})"
        }
        require(annotations.strokes.size <= BookAnnotations.MAX_STROKES) {
            "单本书圈画数量超过上限 (${BookAnnotations.MAX_STROKES})"
        }

        val nextRevision = currentAnn.revision + 1L
        val normalized = annotations.copy(
            version = BookAnnotations.CURRENT_VERSION,
            revision = nextRevision,
            bookId = bookId,
            updatedAt = System.currentTimeMillis()
        )
        AtomicFileStore.writeUtf8Atomic(
            File(dir, ANNOTATIONS_JSON_FILE),
            normalized.toJson().toString()
        )
        val updatedMeta = curMeta.copy(
            highlightCount = normalized.highlights.size,
            noteCount = normalized.highlights.count { it.note.isNotBlank() },
            strokeCount = normalized.strokes.size
        )
        writeMetaLocked(dir, updatedMeta)
        return SaveResult(true, nextRevision, updatedMeta)
    }

    /**
     * Archives a damaged `annotations.json` to `annotations.corrupt.<ts>.bak` and initializes a fresh empty state
     * so users are never stuck in permanent read-only mode after file corruption.
     */
    @Synchronized
    @Throws(IOException::class)
    fun archiveCorruptAndResetAnnotations(bookId: String): BookAnnotations {
        require(AtomicFileStore.isSafeId(bookId)) { "无效书籍标识" }
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        val curMeta = readMetaOrNullLocked(dir) ?: throw IllegalArgumentException("未找到指定书籍")
        val annFile = File(dir, ANNOTATIONS_JSON_FILE)
        if (annFile.exists()) {
            val backupFile = File(dir, "annotations.corrupt.${System.currentTimeMillis()}.bak")
            AtomicFileStore.moveAtomically(annFile, backupFile)
        }
        val fresh = BookAnnotations(
            version = BookAnnotations.CURRENT_VERSION,
            revision = 1L,
            bookId = bookId,
            updatedAt = System.currentTimeMillis(),
            highlights = emptyList(),
            strokes = emptyList()
        )
        AtomicFileStore.writeUtf8Atomic(annFile, fresh.toJson().toString())
        writeMetaLocked(dir, curMeta.copy(highlightCount = 0, noteCount = 0, strokeCount = 0))
        return fresh
    }

    @Synchronized
    @Throws(IOException::class)
    fun updateReadingProgress(
        bookId: String,
        progressPercent: Int,
        readUnitCount: Int,
        totalUnitCount: Int,
        lastUnitId: String,
        lastUnitTitle: String,
        expectedGeneration: Long? = null
    ): BookMeta? {
        if (!AtomicFileStore.isSafeId(bookId)) return null
        val dir = AtomicFileStore.resolveSafeChild(booksRootDir, bookId)
        val cur = readMetaOrNullLocked(dir) ?: return null
        if (expectedGeneration != null && cur.generation != expectedGeneration) return null
        val updated = cur.copy(
            progressPercent = progressPercent.coerceIn(0, 100),
            readUnitCount = readUnitCount.coerceAtLeast(0),
            unitCount = if (totalUnitCount > 0) totalUnitCount else cur.unitCount,
            lastUnitId = lastUnitId.take(120).ifBlank { cur.lastUnitId },
            lastUnitTitle = lastUnitTitle.take(160).ifBlank { cur.lastUnitTitle },
            lastOpenedAt = System.currentTimeMillis()
        )
        writeMetaLocked(dir, updated)
        return updated
    }

    @Synchronized
    @Throws(IOException::class, CorruptDataException::class)
    fun exportBookBackupJson(bookId: String): String {
        val meta = getBook(bookId) ?: throw IllegalArgumentException("未找到指定书籍")
        val ann = loadAnnotationsStrict(bookId)
        val root = JSONObject().apply {
            put("format", BACKUP_FORMAT)
            put("version", BACKUP_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("books", JSONArray().apply {
                put(JSONObject().apply {
                    put("bookId", meta.id)
                    put("courseId", meta.courseId)
                    put("title", meta.title)
                    put("annotations", ann.toJson())
                })
            })
        }
        return root.toString(2)
    }

    @Synchronized
    @Throws(IOException::class, CorruptDataException::class)
    fun exportAllBackupsJson(): String {
        val books = listBooks()
        val arr = JSONArray()
        for (meta in books) {
            val ann = loadAnnotationsStrict(meta.id)
            arr.put(JSONObject().apply {
                put("bookId", meta.id)
                put("courseId", meta.courseId)
                put("title", meta.title)
                put("annotations", ann.toJson())
            })
        }
        val root = JSONObject().apply {
            put("format", BACKUP_FORMAT)
            put("version", BACKUP_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("books", arr)
        }
        return root.toString(2)
    }

    /**
     * Exports all healthy books' annotations even if one book has a corrupt annotations file,
     * returning (backupJson, skippedCorruptTitles) so one damaged file never blocks backing up healthy books.
     */
    @Synchronized
    @Throws(IOException::class)
    fun exportAllHealthyBackupsJson(): Pair<String, List<String>> {
        val books = listBooks()
        val arr = JSONArray()
        val skippedCorrupt = ArrayList<String>()
        for (meta in books) {
            val ann = try {
                loadAnnotationsStrict(meta.id)
            } catch (_: CorruptDataException) {
                skippedCorrupt.add(meta.title)
                continue
            }
            arr.put(JSONObject().apply {
                put("bookId", meta.id)
                put("courseId", meta.courseId)
                put("title", meta.title)
                put("annotations", ann.toJson())
            })
        }
        if (arr.length() == 0 && skippedCorrupt.isNotEmpty()) {
            throw CorruptDataException("所有书籍的批注文件均异常，无法导出备份")
        }
        val root = JSONObject().apply {
            put("format", BACKUP_FORMAT)
            put("version", BACKUP_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("books", arr)
        }
        return Pair(root.toString(2), skippedCorrupt)
    }

    /**
     * Strict two-phase preflight backup restore:
     * 1. Enforces courseId consistency on bookId matches (prevents cross-library bookId collision).
     * 2. Coalesces repeated entries for the same target book and validates FINAL merged aggregate
     *    limits (<= 5,000 highlights, <= 3,000 strokes) BEFORE writing a single byte to disk.
     * 3. Supports [replaceCorruptTarget] when recovering an unreadable local annotations file.
     */
    @Synchronized
    @Throws(IOException::class, CorruptDataException::class)
    fun importBackupJson(
        jsonText: String,
        targetBookId: String? = null,
        replaceCorruptTarget: Boolean = false
    ): BackupImportSummary {
        require(jsonText.toByteArray(StandardCharsets.UTF_8).size <= MAX_BACKUP_BYTES) {
            "备份文件超过 25 MB 限制"
        }
        val root = JSONObject(jsonText)
        require(root.optString("format", "") == BACKUP_FORMAT) { "不是有效的知枝批注备份文件" }
        val ver = root.optInt("version", -1)
        require(ver == BACKUP_VERSION) { "不支持的备份文件版本：$ver" }
        val arr = root.optJSONArray("books") ?: throw IllegalArgumentException("备份文件缺少 books 列表")

        val existingBooks = listBooks()
        val scopedTarget = if (targetBookId != null) {
            existingBooks.firstOrNull { it.id == targetBookId }
                ?: throw IllegalArgumentException("目标书籍不存在")
        } else null

        data class RawBackupEntry(
            val bookId: String,
            val courseId: String,
            val title: String,
            val annObj: JSONObject
        )

        val entries = ArrayList<RawBackupEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: throw IllegalArgumentException("备份第 ${i + 1} 项格式无效")
            val annObj = e.optJSONObject("annotations")
                ?: throw IllegalArgumentException("备份第 ${i + 1} 项缺少 annotations")
            entries.add(
                RawBackupEntry(
                    bookId = e.optString("bookId", "").trim(),
                    courseId = e.optString("courseId", "").trim(),
                    title = e.optString("title", "").trim(),
                    annObj = annObj
                )
            )
        }

        // Group matched incoming annotations per target book BEFORE any write
        val groupedIncoming = LinkedHashMap<String, MutableList<BookAnnotations>>()
        val targetMetaById = HashMap<String, BookMeta>()
        var skipped = 0

        if (scopedTarget != null) {
            val exactMatches = entries.filter {
                it.bookId.isNotEmpty() && it.bookId == scopedTarget.id &&
                    (it.courseId.isEmpty() || it.courseId == scopedTarget.courseId)
            }
            val chosen = when {
                exactMatches.size == 1 -> exactMatches
                exactMatches.size > 1 -> throw IllegalArgumentException("备份中包含多条重复指向当前书籍的记录，已中止恢复")
                else -> {
                    val courseMatches = entries.filter {
                        it.courseId.isNotEmpty() && it.courseId == scopedTarget.courseId
                    }
                    when (courseMatches.size) {
                        1 -> courseMatches
                        0 -> throw IllegalArgumentException("该备份文件中没有匹配《${scopedTarget.title}》的批注记录")
                        else -> throw IllegalArgumentException("备份中存在多个同课程副本记录，无法自动确定应恢复到当前哪一份，已中止以防串书")
                    }
                }
            }
            skipped = entries.size - chosen.size
            val parsed = BookAnnotations.fromJsonStrict(chosen[0].annObj, scopedTarget.id)
            groupedIncoming[scopedTarget.id] = mutableListOf(parsed)
            targetMetaById[scopedTarget.id] = scopedTarget
        } else {
            for (entry in entries) {
                // Course consistency required for any bookId match!
                val exactCopy = existingBooks.filter {
                    entry.bookId.isNotEmpty() && it.id == entry.bookId &&
                        (entry.courseId.isEmpty() || it.courseId == entry.courseId)
                }
                val byCourse = existingBooks.filter {
                    entry.courseId.isNotEmpty() && it.courseId == entry.courseId
                }
                val target: BookMeta? = when {
                    exactCopy.size == 1 -> exactCopy[0]
                    exactCopy.isEmpty() && byCourse.size == 1 -> byCourse[0]
                    exactCopy.isEmpty() && byCourse.isEmpty() -> null
                    else -> throw IllegalArgumentException(
                        "备份项「${entry.title.ifBlank { entry.bookId }}」在本地书架存在多义冲突，已中止恢复以防写错书籍"
                    )
                }
                if (target == null) {
                    skipped++
                    continue
                }
                val parsed = BookAnnotations.fromJsonStrict(entry.annObj, target.id)
                groupedIncoming.getOrPut(target.id) { mutableListOf() }.add(parsed)
                targetMetaById[target.id] = target
            }
        }

        // Phase 1: Build and strictly validate ALL final merged states BEFORE writing anything to disk
        data class FinalCommit(
            val target: BookMeta,
            val baseRevision: Long?,
            val needsCorruptArchive: Boolean,
            val merged: BookAnnotations,
            val addedHl: Int,
            val updatedHl: Int,
            val addedSt: Int
        )

        val commits = ArrayList<FinalCommit>(groupedIncoming.size)
        for ((bid, incomingList) in groupedIncoming) {
            val target = targetMetaById.getValue(bid)
            var needsArchive = false
            val current = try {
                loadAnnotationsStrict(bid)
            } catch (ce: CorruptDataException) {
                if (replaceCorruptTarget && bid == targetBookId) {
                    needsArchive = true
                    BookAnnotations.empty(bid)
                } else {
                    throw ce
                }
            }

            val hlMap = LinkedHashMap<String, TextAnnotation>()
            current.highlights.forEach { hlMap[it.id] = it }
            val stMap = LinkedHashMap<String, InkStroke>()
            current.strokes.forEach { stMap[it.id] = it }

            var addedHl = 0
            var updatedHl = 0
            var addedSt = 0

            for (incoming in incomingList) {
                for (hl in incoming.highlights) {
                    val prev = hlMap[hl.id]
                    if (prev == null) {
                        hlMap[hl.id] = hl
                        addedHl++
                    } else if (hl.updatedAt > prev.updatedAt) {
                        val mergedNote = hl.note.ifBlank { prev.note }
                        hlMap[hl.id] = hl.copy(note = mergedNote)
                        updatedHl++
                    } else if (prev.note.isBlank() && hl.note.isNotBlank()) {
                        hlMap[hl.id] = prev.copy(note = hl.note, updatedAt = maxOf(prev.updatedAt, hl.updatedAt))
                        updatedHl++
                    }
                }
                for (st in incoming.strokes) {
                    if (!stMap.containsKey(st.id)) {
                        stMap[st.id] = st
                        addedSt++
                    }
                }
            }

            // Final merged aggregate limit check BEFORE any file write!
            require(hlMap.size <= BookAnnotations.MAX_HIGHLIGHTS) {
                "合并后《${target.title}》高亮总数 (${hlMap.size}) 超过上限 (${BookAnnotations.MAX_HIGHLIGHTS})，已中止恢复"
            }
            require(stMap.size <= BookAnnotations.MAX_STROKES) {
                "合并后《${target.title}》圈画总数 (${stMap.size}) 超过上限 (${BookAnnotations.MAX_STROKES})，已中止恢复"
            }

            commits.add(
                FinalCommit(
                    target = target,
                    baseRevision = if (needsArchive) null else current.revision,
                    needsCorruptArchive = needsArchive,
                    merged = BookAnnotations(
                        version = BookAnnotations.CURRENT_VERSION,
                        revision = current.revision + 1L,
                        bookId = bid,
                        highlights = hlMap.values.toList(),
                        strokes = stMap.values.toList()
                    ),
                    addedHl = addedHl,
                    updatedHl = updatedHl,
                    addedSt = addedSt
                )
            )
        }

        // Phase 2: Commit validated plans
        var totalAddedHl = 0
        var totalUpdatedHl = 0
        var totalAddedSt = 0
        for (c in commits) {
            if (c.needsCorruptArchive) {
                archiveCorruptAndResetAnnotations(c.target.id)
            }
            val res = saveAnnotations(
                bookId = c.target.id,
                annotations = c.merged,
                expectedGeneration = c.target.generation,
                expectedBaseRevision = if (c.needsCorruptArchive) 1L else c.baseRevision
            )
            if (!res.accepted) {
                throw IllegalStateException("恢复《${c.target.title}》时发生并发变更，请重试")
            }
            totalAddedHl += c.addedHl
            totalUpdatedHl += c.updatedHl
            totalAddedSt += c.addedSt
        }

        return BackupImportSummary(
            matchedBooks = commits.size,
            addedHighlights = totalAddedHl,
            updatedHighlights = totalUpdatedHl,
            addedStrokes = totalAddedSt,
            skippedBooks = skipped
        )
    }

    @Synchronized
    @Throws(IOException::class, CorruptDataException::class)
    fun exportMarkdownNotes(bookId: String): String {
        val meta = getBook(bookId) ?: throw IllegalArgumentException("未找到指定书籍")
        val ann = loadAnnotationsStrict(bookId)
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
        val sb = StringBuilder()
        sb.append("# ").append(escapeMarkdownInline(meta.title)).append(" · 阅读批注笔记\n\n")
        sb.append("> 导出时间：").append(sdf.format(Date()))
            .append(" ｜ 高亮：").append(ann.highlights.size).append(" 处")
            .append(" ｜ 文字批注：").append(ann.highlights.count { it.note.isNotBlank() }).append(" 条\n\n")

        if (ann.highlights.isEmpty()) {
            sb.append("暂无高亮或文字批注。\n")
            return sb.toString()
        }

        val colorLabels = mapOf(
            "yellow" to "荧光黄",
            "green" to "薄荷绿",
            "blue" to "晴空蓝",
            "pink" to "重点红"
        )
        val styleLabels = mapOf(
            "highlight" to "荧光",
            "underline" to "下划线",
            "textcolor" to "改字色"
        )

        val grouped = ann.highlights
            .sortedWith(compareBy<TextAnnotation> { it.unitId }.thenBy { it.startOffset })
            .groupBy { it.unitId.ifBlank { "__main__" } }

        for ((unitId, items) in grouped) {
            val heading = items.firstNotNullOfOrNull { it.unitTitle.takeIf { t -> t.isNotBlank() } }
                ?: if (unitId == "__main__") "正文摘录" else unitId
            sb.append("## ").append(escapeMarkdownInline(heading)).append("\n\n")
            for (item in items) {
                val badge = "${colorLabels[item.color] ?: item.color} · ${styleLabels[item.style] ?: item.style}"
                val cleanExcerpt = escapeMarkdownInline(
                    item.exact.replace("\r\n", "\n").replace('\r', '\n').replace('\n', ' ').trim()
                )
                sb.append("- **[").append(badge).append("]** ").append(cleanExcerpt).append("\n")
                if (item.note.isNotBlank()) {
                    val noteLines = item.note
                        .replace("\r\n", "\n")
                        .replace('\r', '\n')
                        .trim()
                        .split('\n')
                    sb.append("  > 批注：")
                    noteLines.forEachIndexed { idx, line ->
                        if (idx > 0) sb.append("\n  > ")
                        sb.append(escapeMarkdownInline(line))
                    }
                    sb.append("\n")
                }
                sb.append("\n")
            }
        }
        return sb.toString()
    }

    private fun escapeMarkdownInline(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '\\', '`', '*', '_', '[', ']', '<', '>', '#', '~' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** Allocates a fresh random-suffixed incarnation ID so deleted/reimported books never collide. */
    private fun allocateFreshIncarnationIdLocked(slug: String): String {
        val base = HtmlMetadataParser.sanitizeSlug(slug).take(44)
        while (true) {
            val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
            val candidate = "$base-$suffix"
            if (AtomicFileStore.isSafeId(candidate) && !File(booksRootDir, candidate).exists()) {
                return candidate
            }
        }
    }

    private fun resolveHtmlFileLocked(dir: File, meta: BookMeta): File? {
        val name = meta.htmlFile.ifBlank { BOOK_HTML_FILE }
        if (AtomicFileStore.isSafeId(name)) {
            val f = AtomicFileStore.resolveSafeChild(dir, name)
            if (f.isFile) return f
        }
        val legacy = File(dir, BOOK_HTML_FILE)
        return if (legacy.isFile) legacy else null
    }

    private fun readMetaOrNullLocked(dir: File): BookMeta? {
        val raw = runCatching { AtomicFileStore.readUtf8IfExists(File(dir, META_JSON_FILE)) }.getOrNull()
            ?: return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val meta = BookMeta.fromJson(obj)
        return if (meta.id.isBlank()) meta.copy(id = dir.name) else meta
    }

    @Throws(IOException::class)
    private fun writeMetaLocked(dir: File, meta: BookMeta) {
        AtomicFileStore.writeUtf8Atomic(File(dir, META_JSON_FILE), meta.toJson().toString(2))
    }

    @Throws(IOException::class, CorruptDataException::class)
    private fun loadAnnotationsStrictLocked(dir: File, bookId: String): BookAnnotations {
        val file = File(dir, ANNOTATIONS_JSON_FILE)
        val raw = AtomicFileStore.readUtf8IfExists(file) ?: return BookAnnotations.empty(bookId)
        return try {
            val obj = JSONObject(raw)
            BookAnnotations.fromJsonStrict(obj, bookId)
        } catch (e: Exception) {
            throw CorruptDataException("批注文件已损坏或格式不受支持，已阻止覆盖以防数据丢失：${e.message}", e)
        }
    }
}
