package com.zhizhi.reader.data

import com.zhizhi.reader.model.BookMeta
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files

enum class ScanStatus {
    NEW,
    UPDATABLE,
    IMPORTED
}

data class ScannedHtmlFile(
    val file: File,
    val sourceLabel: String,
    val title: String,
    val courseId: String,
    val isZhizhi: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
    val status: ScanStatus
)

/**
 * Automatically scans common WeChat, QQ, Download, and Documents directories for HTML handbooks.
 * Uses lazy DirectoryStream traversal with strict entry/file/byte bounds and symlink loop protection.
 */
object LocalScanner {

    private data class ScanTarget(val relPath: String, val label: String, val maxDepth: Int)

    private val DEFAULT_TARGETS = listOf(
        ScanTarget("Download/WeiXin", "微信下载", 2),
        ScanTarget("Download/QQ", "QQ下载", 2),
        ScanTarget("Tencent/QQfile_recv", "QQ接收", 2),
        ScanTarget("Tencent/MicroMsg/Download", "微信接收", 2),
        ScanTarget("Download", "下载目录", 2),
        ScanTarget("Documents", "文档目录", 2)
    )

    private const val MIN_HTML_BYTES = 128L
    private const val MAX_SCAN_FILES = 120
    private const val MAX_ENTRIES_PER_DIR = 500
    private const val MAX_ENTRIES_VISITED = 4000
    private const val MAX_GENERIC_FULL_HASH_BYTES = 8 * 1024 * 1024
    private const val SNIPPET_HEAD_BYTES = 16 * 1024
    private const val SNIPPET_TAIL_BYTES = 64 * 1024
    private const val SNIPPET_DIRECT_MAX_BYTES = 96 * 1024

    fun scanForHtmlHandbooks(
        storageRoot: File,
        existingBooks: List<BookMeta>
    ): List<ScannedHtmlFile> {
        if (!storageRoot.isDirectory) return emptyList()

        val existingByCourseId = existingBooks.associateBy { it.courseId }
        val seenFiles = HashSet<String>()
        val seenDirs = HashSet<String>()
        val results = ArrayList<ScannedHtmlFile>()
        val visitedCounter = IntArray(1)

        for (target in DEFAULT_TARGETS) {
            if (results.size >= MAX_SCAN_FILES || visitedCounter[0] >= MAX_ENTRIES_VISITED) break
            val dir = File(storageRoot, target.relPath)
            if (!dir.isDirectory || !dir.canRead()) continue
            walkBounded(
                dir = dir,
                depthRemaining = target.maxDepth,
                seenDirs = seenDirs,
                visitedCounter = visitedCounter,
                shouldStop = { results.size >= MAX_SCAN_FILES || visitedCounter[0] >= MAX_ENTRIES_VISITED }
            ) { file ->
                if (!file.isFile || !file.canRead()) return@walkBounded
                val lower = file.name.lowercase()
                if (!lower.endsWith(".html") && !lower.endsWith(".htm")) return@walkBounded
                val size = file.length()
                if (size < MIN_HTML_BYTES || size > BookRepository.MAX_HTML_BYTES) return@walkBounded

                val canon = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
                if (!seenFiles.add(canon)) return@walkBounded

                val snippet = readHeadAndTailUtf8(file) ?: return@walkBounded
                if (!HtmlMetadataParser.looksLikeHtml(snippet)) return@walkBounded

                val parsed = HtmlMetadataParser.parse(snippet, file.name)
                val isZhizhi = parsed.courseId.startsWith("hb:")
                // For generic HTML without hb-data, compute exact courseId using bounded stream read
                val fullCourseId = if (!isZhizhi && size <= MAX_GENERIC_FULL_HASH_BYTES) {
                    runCatching {
                        val bounded = readFileBytesBounded(file, MAX_GENERIC_FULL_HASH_BYTES)
                        HtmlMetadataParser.parse(String(bounded, StandardCharsets.UTF_8), file.name).courseId
                    }.getOrDefault(parsed.courseId)
                } else {
                    parsed.courseId
                }

                val existing = existingByCourseId[fullCourseId]
                val status = when {
                    existing == null -> ScanStatus.NEW
                    file.lastModified() > existing.importedAt + 2_000L -> ScanStatus.UPDATABLE
                    else -> ScanStatus.IMPORTED
                }

                results.add(
                    ScannedHtmlFile(
                        file = file,
                        sourceLabel = target.label,
                        title = parsed.title.ifBlank { HtmlMetadataParser.cleanFallbackName(file.name) },
                        courseId = fullCourseId,
                        isZhizhi = isZhizhi,
                        sizeBytes = size,
                        lastModified = file.lastModified(),
                        status = status
                    )
                )
            }
        }

        return results.sortedWith(
            compareBy<ScannedHtmlFile> {
                when (it.status) {
                    ScanStatus.NEW -> 0
                    ScanStatus.UPDATABLE -> 1
                    ScanStatus.IMPORTED -> 2
                }
            }.thenByDescending { it.isZhizhi }
                .thenByDescending { it.lastModified }
        )
    }

    /**
     * Reads bytes from an opened FileInputStream while strictly enforcing [maxBytes],
     * eliminating TOCTOU heap growth if the file expands after a prior length() check.
     */
    fun readFileBytesBounded(file: File, maxBytes: Int): ByteArray {
        FileInputStream(file).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                require(total <= maxBytes) { "文件体积超过 ${maxBytes / (1024 * 1024)} MB 上限" }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun walkBounded(
        dir: File,
        depthRemaining: Int,
        seenDirs: MutableSet<String>,
        visitedCounter: IntArray,
        shouldStop: () -> Boolean,
        onFile: (File) -> Unit
    ) {
        if (depthRemaining < 0 || shouldStop()) return
        val dirCanon = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
        if (!seenDirs.add(dirCanon)) return

        val subDirs = ArrayList<File>()
        runCatching {
            Files.newDirectoryStream(dir.toPath()).use { stream ->
                var perDir = 0
                for (entry in stream) {
                    if (shouldStop() || perDir >= MAX_ENTRIES_PER_DIR) break
                    perDir++
                    visitedCounter[0]++
                    val child = entry.toFile()
                    val name = child.name
                    if (name.startsWith(".")) continue
                    if (Files.isSymbolicLink(entry)) continue
                    if (child.isFile) {
                        onFile(child)
                    } else if (child.isDirectory && depthRemaining > 0) {
                        subDirs.add(child)
                    }
                }
            }
        }

        for (sub in subDirs) {
            if (shouldStop()) break
            walkBounded(sub, depthRemaining - 1, seenDirs, visitedCounter, shouldStop, onFile)
        }
    }

    /**
     * Reads at most 96 KB (or first 16 KB + last 64 KB for larger files) from a single opened
     * RandomAccessFile so TOCTOU file growth can never allocate unbounded memory.
     */
    private fun readHeadAndTailUtf8(file: File): String? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < MIN_HTML_BYTES || len > BookRepository.MAX_HTML_BYTES) return@runCatching null
            if (len <= SNIPPET_DIRECT_MAX_BYTES) {
                val buf = ByteArray(len.toInt())
                var offset = 0
                while (offset < buf.size) {
                    val n = raf.read(buf, offset, buf.size - offset)
                    if (n <= 0) break
                    offset += n
                }
                return@runCatching String(buf, 0, offset, StandardCharsets.UTF_8)
            }
            val headBytes = ByteArray(SNIPPET_HEAD_BYTES)
            val hRead = raf.read(headBytes).coerceAtLeast(0)
            val tailSize = SNIPPET_TAIL_BYTES
            raf.seek((len - tailSize).coerceAtLeast(0L))
            val tailBytes = ByteArray(tailSize)
            val tRead = raf.read(tailBytes).coerceAtLeast(0)
            String(headBytes, 0, hRead, StandardCharsets.UTF_8) +
                "\n" +
                String(tailBytes, 0, tRead, StandardCharsets.UTF_8)
        }
    }.getOrNull()
}
