package com.zhizhi.reader

import com.zhizhi.reader.data.AtomicFileStore
import com.zhizhi.reader.data.BookRepository
import com.zhizhi.reader.data.HtmlMetadataParser
import com.zhizhi.reader.model.BookAnnotations
import com.zhizhi.reader.model.CorruptDataException
import com.zhizhi.reader.model.InkStroke
import com.zhizhi.reader.model.StrokePoint
import com.zhizhi.reader.model.TextAnnotation
import com.zhizhi.reader.ui.reader.AnnotatedImageExporter
import com.zhizhi.reader.ui.reader.BookAssetPathHandler
import com.zhizhi.reader.ui.shelf.GrowthArt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class BookRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val sampleZhizhiHtml = """
        <!DOCTYPE html>
        <html lang="zh-CN">
        <head>
          <meta charset="utf-8">
          <meta name="generator" content="zhizhi-study-handbook-v2.4">
          <meta name="description" content="系统分析与设计精讲">
          <title>知枝-信息系统分析与设计</title>
        </head>
        <body>
          <main class="main">
            <article class="unit" data-uid="u1-1"><h2>1.1 信息系统基础</h2><p>核心正文内容。</p></article>
            <article class="unit" data-uid="u1-2"><h2>1.2 生命周期</h2><p>迭代模型说明。</p></article>
          </main>
          <script type="application/json" id="hb-data">
            {"id":"isad-2026","title":"知枝-信息系统分析与设计","subtitle":"武大信管全12章精讲","mode":"standard","units":[{"id":"u1-1"},{"id":"u1-2"}]}
          </script>
        </body>
        </html>
    """.trimIndent()

    private val sampleBilingualHtml = """
        <!DOCTYPE html>
        <html lang="zh-CN">
        <head><title>Business Rules Modeling</title></head>
        <body>
          <script id="hb-data" type="application/json">
            {"id":"brm-en","title":"商务规则建模","mode":"bilingual-en","units":[{"id":"u1"}]}
          </script>
        </body>
        </html>
    """.trimIndent()

    @Test
    fun parsesZhizhiAndDistinctGenericHtmlIdentity() {
        val meta = HtmlMetadataParser.parse(sampleZhizhiHtml, "fallback.html")
        assertEquals("hb:isad-2026", meta.courseId)
        assertEquals("知枝-信息系统分析与设计", meta.title)
        assertEquals("standard", meta.mode)
        assertEquals(2, meta.unitCount)
        assertTrue(BookAssetPathHandler.isVerifiedZhizhiHandbook(sampleZhizhiHtml))

        val g1 = HtmlMetadataParser.parse("<html><head><title>复习笔记</title></head><body><p>A</p></body></html>", "a.html")
        val g2 = HtmlMetadataParser.parse("<html><head><title>复习笔记</title></head><body><p>B</p></body></html>", "b.html")
        assertNotEquals(g1.courseId, g2.courseId)
        assertFalse(BookAssetPathHandler.isVerifiedZhizhiHandbook("<html><body>plain</body></html>"))
    }

    @Test
    fun rejectsUnsafeIdsAndPathTraversal() {
        assertFalse(AtomicFileStore.isSafeId("../secret"))
        assertFalse(AtomicFileStore.isSafeId("foo/bar"))
        assertFalse(AtomicFileStore.isSafeId(".."))
        assertFalse(AtomicFileStore.isSafeId(""))
        assertTrue(AtomicFileStore.isSafeId("isad-2026"))

        val root = tempFolder.newFolder("books-sec")
        try {
            AtomicFileStore.resolveSafeChild(root, "../escape")
            fail("Expected traversal to throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun exactBaseRevisionOccPreventsStaleSessionOverwrite() {
        val repo = BookRepository(tempFolder.newFolder("books-occ"))
        val book = repo.importHtml(sampleZhizhiHtml.toByteArray(StandardCharsets.UTF_8), "isad.html").book
        val gen1 = book.generation

        // Reader A saves from baseRevision=0 -> commits revision 1
        val r1 = repo.saveAnnotations(
            bookId = book.id,
            annotations = BookAnnotations(
                bookId = book.id,
                highlights = listOf(TextAnnotation(id = "hl_a1", unitId = "u1-1", startOffset = 0, endOffset = 4, exact = "核心正文", note = "A1"))
            ),
            expectedGeneration = gen1,
            expectedBaseRevision = 0L
        )
        assertTrue(r1.accepted)
        assertEquals(1L, r1.committedRevision)

        // Stale Reader B (still on baseRevision=0) tries to save -> MUST be rejected even on second attempt!
        val staleB1 = repo.saveAnnotations(
            bookId = book.id,
            annotations = BookAnnotations(
                revision = 2L,
                bookId = book.id,
                highlights = listOf(TextAnnotation(id = "hl_b1", unitId = "u1-1", startOffset = 0, endOffset = 4, exact = "核心正文", note = "B1"))
            ),
            expectedGeneration = gen1,
            expectedBaseRevision = 0L
        )
        assertFalse(staleB1.accepted)
        assertEquals(1L, staleB1.committedRevision)
        assertEquals("hl_a1", repo.loadAnnotationsStrict(book.id).highlights[0].id)

        // Delete & re-import allocates a FRESH incarnation ID so stale sessions can never match!
        assertTrue(repo.deleteBook(book.id))
        val reincarnated = repo.importHtml(sampleZhizhiHtml.toByteArray(StandardCharsets.UTF_8), "isad.html").book
        assertNotEquals(book.id, reincarnated.id)
        assertEquals("book.g1.html", reincarnated.htmlFile)
    }

    @Test
    fun versionedHtmlReplacementAndCorruptRecovery() {
        val root = tempFolder.newFolder("books-corrupt-recover")
        val repo = BookRepository(root)
        val first = repo.importHtml(sampleZhizhiHtml.toByteArray(StandardCharsets.UTF_8), "isad.html").book
        assertEquals("book.g1.html", first.htmlFile)

        val updated = repo.importHtml(
            sampleZhizhiHtml.replace("核心正文内容。", "修订版正文。").toByteArray(StandardCharsets.UTF_8),
            "isad_v2.html"
        ).book
        assertEquals(2L, updated.generation)
        assertEquals("book.g2.html", updated.htmlFile)

        // Export valid backup first, then corrupt annotations.json
        repo.saveAnnotations(
            updated.id,
            BookAnnotations(
                bookId = updated.id,
                highlights = listOf(TextAnnotation(id = "hl_good", unitId = "u1-1", startOffset = 0, endOffset = 4, exact = "修订版正", note = "备份"))
            ),
            expectedGeneration = updated.generation,
            expectedBaseRevision = 0L
        )
        val backup = repo.exportBookBackupJson(updated.id)

        val bookDir = File(root, updated.id)
        val annFile = File(bookDir, BookRepository.ANNOTATIONS_JSON_FILE)
        annFile.writeText("{broken-json", StandardCharsets.UTF_8)

        try {
            repo.loadAnnotationsStrict(updated.id)
            fail("Expected CorruptDataException")
        } catch (_: CorruptDataException) {
            // expected
        }

        // Recovery with replaceCorruptTarget=true archives damaged file and restores cleanly!
        val summary = repo.importBackupJson(backup, targetBookId = updated.id, replaceCorruptTarget = true)
        assertEquals(1, summary.matchedBooks)
        assertEquals(1, summary.addedHighlights)
        assertTrue(bookDir.listFiles()!!.any { it.name.startsWith("annotations.corrupt.") && it.name.endsWith(".bak") })
        assertEquals("hl_good", repo.loadAnnotationsStrict(updated.id).highlights[0].id)
    }

    @Test
    fun mergedBackupAggregateLimitAndWrongBookRejectedBeforeWrite() {
        val repo = BookRepository(tempFolder.newFolder("books-merge-cap"))
        val bookA = repo.importHtml(sampleZhizhiHtml.toByteArray(StandardCharsets.UTF_8), "a.html").book
        val bookB = repo.importHtml(sampleBilingualHtml.toByteArray(StandardCharsets.UTF_8), "b.html").book

        // Seed bookA with 4,000 highlights
        val existing4k = (1..4000).map { i ->
            TextAnnotation(id = "ex_$i", unitId = "u1-1", startOffset = 0, endOffset = 2, exact = "核心")
        }
        repo.saveAnnotations(bookA.id, BookAnnotations(bookId = bookA.id, highlights = existing4k), expectedBaseRevision = 0L)

        // Incoming backup has 1,500 NEW highlights -> valid alone (<=5000), but merged = 5,500 (>5000)!
        val incoming1500 = (1..1500).map { i ->
            TextAnnotation(id = "in_$i", unitId = "u1-1", startOffset = 0, endOffset = 2, exact = "核心")
        }
        val oversizedBackup = org.json.JSONObject().apply {
            put("format", BookRepository.BACKUP_FORMAT)
            put("version", BookRepository.BACKUP_VERSION)
            put("books", org.json.JSONArray().apply {
                put(org.json.JSONObject().apply {
                    put("bookId", bookA.id)
                    put("courseId", bookA.courseId)
                    put("title", bookA.title)
                    put("annotations", BookAnnotations(bookId = bookA.id, highlights = incoming1500).toJson())
                })
            })
        }.toString()

        try {
            repo.importBackupJson(oversizedBackup, targetBookId = bookA.id)
            fail("Merged aggregate > 5000 must be rejected before write")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertEquals(4000, repo.loadAnnotationsStrict(bookA.id).highlights.size)

        // Wrong-book restore must fail
        val backupB = repo.exportBookBackupJson(bookB.id)
        try {
            repo.importBackupJson(backupB, targetBookId = bookA.id)
            fail("Wrong-book restore must fail")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun parserSafeInjectionAndMarkdownEscaping() {
        val trickyHtml = """
            <!DOCTYPE html>
            <html>
            <head>
              <style>/* </head> */</style>
              <script>var fakeHead = "</head>"; var fakeBody = "</body>";</script>
            </head>
            <body>
              <p>正文</p>
              <script>var tail = "</body>";</script>
            </body>
            </html>
        """.trimIndent()

        val injected = BookAssetPathHandler.injectReaderAssets(trickyHtml, "book-1", "tok123", includeScriptTag = true)
        assertTrue(injected.startsWith("<!DOCTYPE html>"))
        assertNotEquals(BookAssetPathHandler.bookDomain("book-1"), BookAssetPathHandler.bookDomain("book-2"))
        assertTrue(BookAssetPathHandler.bookOrigin("book-1").startsWith("https://b-book-1."))

        val cssPos = injected.indexOf("/reader/annotator.css")
        val fakeHeadPos = injected.indexOf("fakeHead")
        val realHeadClose = injected.indexOf("</head>", fakeHeadPos + 20)
        assertTrue(cssPos in (fakeHeadPos + 1) until realHeadClose)

        // Fallback annotator.js is inserted right after <head> so it locks the bridge BEFORE any book script runs
        val jsPos = injected.indexOf("/reader/annotator.js")
        val headOpenEnd = injected.indexOf("<head>") + "<head>".length
        assertTrue(jsPos in headOpenEnd until fakeHeadPos)
        // Session token must NOT leak into script src URL
        assertFalse(injected.contains("tok123"))

        // When document-start JS is supported, includeScriptTag=false omits the <script> tag completely
        val docStartHtml = BookAssetPathHandler.injectReaderAssets(trickyHtml, "book-1", "tok123", includeScriptTag = false)
        assertFalse(docStartHtml.contains("/reader/annotator.js"))
        assertTrue(docStartHtml.contains("/reader/annotator.css"))

        val repo = BookRepository(tempFolder.newFolder("books-md"))
        val b = repo.importHtml(sampleZhizhiHtml.toByteArray(StandardCharsets.UTF_8), "m.html").book
        repo.saveAnnotations(
            b.id,
            BookAnnotations(
                bookId = b.id,
                highlights = listOf(
                    TextAnnotation(
                        id = "hl_md",
                        unitId = "u1-1",
                        unitTitle = "1.1 <script>",
                        startOffset = 0,
                        endOffset = 4,
                        exact = "核心_正文*",
                        note = "行1\n行2 `x`"
                    )
                ),
                strokes = listOf(InkStroke(id = "st_1", unitId = "u1-1", points = listOf(StrokePoint(0.1, 10.0), StrokePoint(0.2, 20.0))))
            ),
            expectedBaseRevision = 0L
        )
        val md = repo.exportMarkdownNotes(b.id)
        assertTrue(md.contains("""核心\_正文\*"""))
        assertTrue(md.contains("""\<script\>"""))
        assertTrue(md.contains("  > 批注：行1\n  > 行2 \\`x\\`"))

        // U-03: Per-stroke smooth field round-trip & backward compatibility for legacy strokes missing smooth
        val legacyJson = org.json.JSONObject("""
            {
              "version": 1,
              "revision": 2,
              "bookId": "${b.id}",
              "highlights": [],
              "strokes": [
                {"id":"st_legacy","unitId":"u1-1","color":"red","width":2.6,"points":[[0.1,10.0],[0.2,20.0]]},
                {"id":"st_raw","unitId":"u1-1","color":"blue","width":2.6,"smooth":"off","points":[[0.1,10.0],[0.2,20.0]]},
                {"id":"st_light","unitId":"u1-1","color":"green","width":2.6,"smooth":"light","points":[[0.1,10.0],[0.2,20.0]]},
                {"id":"st_strong","unitId":"u1-1","color":"red","width":2.6,"smooth":"strong","points":[[0.1,10.0],[0.2,20.0]]}
              ]
            }
        """.trimIndent())
        val parsed = BookAnnotations.fromJsonStrict(legacyJson, b.id)
        assertEquals("legacy", parsed.strokes[0].smooth)
        assertEquals("off", parsed.strokes[1].smooth)
        assertEquals("light", parsed.strokes[2].smooth)
        assertEquals("strong", parsed.strokes[3].smooth)
        val saveRes = repo.saveAnnotations(b.id, parsed, expectedBaseRevision = 1L)
        assertTrue(saveRes.accepted)
        val reloaded = repo.loadAnnotationsStrict(b.id)
        assertEquals(listOf("legacy", "off", "light", "strong"), reloaded.strokes.map { it.smooth })
    }

    @Test
    fun growthArtNeverMarks199Of200Completed() {
        assertFalse(GrowthArt.isCompleted(progressPercent = 100, readUnitCount = 199, unitCount = 200))
        assertEquals(99, GrowthArt.displayPercent(progressPercent = 100, readUnitCount = 199, unitCount = 200))
        assertEquals(2, GrowthArt.stageIndex(progressPercent = 100, readUnitCount = 199, unitCount = 200))

        assertTrue(GrowthArt.isCompleted(progressPercent = 100, readUnitCount = 200, unitCount = 200))
        assertEquals(100, GrowthArt.displayPercent(progressPercent = 100, readUnitCount = 200, unitCount = 200))
        assertEquals(3, GrowthArt.stageIndex(progressPercent = 100, readUnitCount = 200, unitCount = 200))
    }

    @Test
    fun longCanvasSpecEnforcesMemoryBudgetOn2560pxTablet() {
        val spec = AnnotatedImageExporter.computeLongCanvasSpec(
            sliceWidthPx = 2560,
            sliceHeightPx = 1600,
            rawTargetHeightPx = 16000
        )
        assertTrue(spec.outWidthPx <= AnnotatedImageExporter.MAX_LONG_WIDTH_PX)
        val totalBytes = spec.outWidthPx.toLong() * spec.outHeightPx.toLong() * 4L
        assertTrue(totalBytes <= AnnotatedImageExporter.MAX_STITCHED_BYTES)
        assertTrue(spec.truncated)
    }

    @Test
    fun healthyLibraryBackupSkipsCorruptBookAndDirectSingleBookRestoreRecoversIt() {
        val booksRoot = tempFolder.newFolder("books-corrupt-recovery")
        val repo = BookRepository(booksRoot)
        val healthy = repo.importHtml(sampleZhizhiHtml.toByteArray(StandardCharsets.UTF_8), "ok.html").book
        val corrupt = repo.importHtml(sampleBilingualHtml.toByteArray(StandardCharsets.UTF_8), "bad.html").book

        // Seed backup for the soon-to-be-corrupt book
        val validBackup = repo.exportBookBackupJson(corrupt.id)

        // Corrupt annotations.json for `corrupt`
        val corruptFile = File(File(booksRoot, corrupt.id), "annotations.json")
        corruptFile.writeText("{not-valid-json", Charsets.UTF_8)

        // Healthy library export must still succeed for `healthy` while reporting `corrupt`
        val (json, skipped) = repo.exportAllHealthyBackupsJson()
        assertEquals(listOf(corrupt.title), skipped)
        assertTrue(json.contains(healthy.id))
        assertFalse(json.contains(corrupt.id))

        // Direct per-book restore with targetBookId + replaceCorruptTarget=true must recover cleanly
        val summary = repo.importBackupJson(
            jsonText = validBackup,
            targetBookId = corrupt.id,
            replaceCorruptTarget = true
        )
        assertEquals(1, summary.matchedBooks)
        // Reloading strictly must now succeed!
        val recovered = repo.loadAnnotationsStrict(corrupt.id)
        assertEquals(corrupt.id, recovered.bookId)
    }
}
