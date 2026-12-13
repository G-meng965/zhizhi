package com.zhizhi.reader

import com.zhizhi.reader.data.DirectoryBuiltInThemeAssetProvider
import com.zhizhi.reader.data.ThemePackRepository
import com.zhizhi.reader.model.BookAnnotations
import com.zhizhi.reader.model.InkStroke
import com.zhizhi.reader.model.StrokePoint
import com.zhizhi.reader.ui.reader.BookAssetPathHandler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ThemePackRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun builtInAssetsDir(): File {
        val direct = File("src/main/assets/themes")
        if (direct.isDirectory) return direct
        val fromRoot = File("app/src/main/assets/themes")
        if (fromRoot.isDirectory) return fromRoot
        throw IllegalStateException("Cannot locate app/src/main/assets/themes from ${File(".").absolutePath}")
    }

    private fun makeZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    // Minimal valid 1x1 transparent PNG
    private val tinyPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
        0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41, 0x54,
        0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00, 0x05, 0x00, 0x01,
        0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00, 0x00, 0x00, 0x00,
        0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte()
    )

    @Test
    fun loadsAllThreeBuiltInThemePacksAndGeneratesSafeOverrideCss() {
        val repo = ThemePackRepository(
            customThemesDir = tempFolder.newFolder("themes-builtin"),
            builtInProvider = DirectoryBuiltInThemeAssetProvider(builtInAssetsDir())
        )
        val themes = repo.listThemes()
        assertEquals(listOf("the-tree", "sketch-board", "editorial-ink"), themes.map { it.id })
        assertEquals("", repo.buildOverrideCss(ThemePackRepository.BOOK_DEFAULT_ID))

        val treeCss = repo.buildOverrideCss("the-tree")
        assertTrue(treeCss.contains("--slot-box-sage:url(\"data:image/png;base64,"))
        assertTrue(treeCss.contains("--slot-arrow-loop:url(\"data:image/png;base64,"))
        assertTrue(treeCss.contains("--bg:#FAF7F2"))

        val sketchCss = repo.buildOverrideCss("sketch-board")
        assertTrue(sketchCss.contains("--slot-box-sage:url(\"data:image/svg+xml;base64,"))
        assertTrue(sketchCss.contains("--slot-box-sky:var(--slot-box-sage)"))
        assertTrue(sketchCss.contains("border-style:dashed"))

        val inkCss = repo.buildOverrideCss("editorial-ink")
        assertTrue(inkCss.contains("--accent:#1F4E5F"))
        assertTrue(inkCss.contains("--slot-box-coral:url(\"data:image/svg+xml;base64,"))
    }

    @Test
    fun importsSingleFolderWrappedCustomThemeZipWithFallbackAndDeletesCleanly() {
        val repo = ThemePackRepository(
            customThemesDir = tempFolder.newFolder("themes-custom"),
            builtInProvider = DirectoryBuiltInThemeAssetProvider(builtInAssetsDir())
        )
        val manifest = """
            {
              "schemaVersion": 1,
              "themeId": "forest-pastel",
              "name": "森系淡彩手账",
              "description": "测试导入单层目录包裹的主题包",
              "box9Slice": { "slice": "49 49 fill", "width": "22px", "borderWidth": "11px" },
              "slots": {
                "box.sage": "box_sage.png"
              },
              "tokens": {
                "light": { "--bg": "#F4F8F2", "--accent": "#2E6A4E" },
                "dark": { "--bg": "#151A16", "--accent": "#7CC7A2" }
              },
              "app": {
                "growth": { "stage0": "app/g0.png" },
                "icons": { "highlighter": "app/ic_hl.png" }
              }
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val zip = makeZip(
            mapOf(
                "forest-pastel/manifest.json" to manifest,
                "forest-pastel/box_sage.png" to tinyPng,
                "forest-pastel/app/g0.png" to tinyPng,
                "forest-pastel/app/ic_hl.png" to tinyPng,
                "__MACOSX/forest-pastel/._manifest.json" to byteArrayOf(1, 2, 3)
            )
        )

        val imported = repo.importThemePackZip(zip)
        assertEquals("forest-pastel", imported.id)
        assertEquals("森系淡彩手账", imported.name)
        assertFalse(imported.isBuiltIn)
        assertTrue(imported.hasAppGrowth)
        assertTrue(imported.hasAppIcons)

        // Missing slots (e.g. box.sky, arrow.sage) must automatically fall back to built-in the-tree!
        val css = repo.buildOverrideCss("forest-pastel")
        assertTrue(css.contains("--bg:#F4F8F2"))
        assertTrue(css.contains("--slot-box-sage:url(\"data:image/png;base64,"))
        assertTrue(css.contains("--slot-box-sky:url(\"data:image/png;base64,"))
        assertTrue(css.contains("--slot-arrow-sage:url(\"data:image/png;base64,"))

        // BookAssetPathHandler injects theme override link cleanly before </head>
        val injected = BookAssetPathHandler.injectReaderAssets(
            html = "<!DOCTYPE html><html><head><style>:root{--bg:#FAF7F2;}</style></head><body></body></html>",
            bookId = "book-1",
            includeScriptTag = false,
            themeOverrideHref = BookAssetPathHandler.themeOverrideUrl("book-1", "forest-pastel", 3L)
        )
        assertTrue(injected.contains("""id="zz-theme-override""""))
        assertTrue(injected.contains("/reader/theme/forest-pastel/3.css"))

        // Delete custom theme -> reverts effective resolution to default the-tree
        assertTrue(repo.deleteCustomTheme("forest-pastel"))
        assertFalse(repo.deleteCustomTheme("the-tree"))
        assertEquals("the-tree", repo.resolveEffectiveThemeId("forest-pastel"))
    }

    @Test
    fun rejectsZipSlipUnsafeSvgReservedIdsAndCssInjection() {
        val repo = ThemePackRepository(
            customThemesDir = tempFolder.newFolder("themes-sec"),
            builtInProvider = DirectoryBuiltInThemeAssetProvider(builtInAssetsDir())
        )

        // 1. Zip-slip traversal
        try {
            repo.importThemePackZip(
                makeZip(
                    mapOf(
                        "manifest.json" to """{"schemaVersion":1,"themeId":"bad-slip","name":"Bad","slots":{"box.sage":"a.png"}}""".toByteArray(),
                        "../escape.png" to tinyPng
                    )
                )
            )
            fail("Expected zip-slip rejection")
        } catch (_: IllegalArgumentException) {}

        // 2. Unsafe SVG with <script> or external URL
        try {
            repo.importThemePackZip(
                makeZip(
                    mapOf(
                        "manifest.json" to """{"schemaVersion":1,"themeId":"bad-svg","name":"BadSvg","slots":{"box.sage":"box.svg"}}""".toByteArray(),
                        "box.svg" to """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>""".toByteArray()
                    )
                )
            )
            fail("Expected unsafe SVG rejection")
        } catch (_: IllegalArgumentException) {}

        try {
            repo.importThemePackZip(
                makeZip(
                    mapOf(
                        "manifest.json" to """{"schemaVersion":1,"themeId":"bad-svg-url","name":"BadSvgUrl","slots":{"box.sage":"box.svg"}}""".toByteArray(),
                        "box.svg" to """<svg xmlns="http://www.w3.org/2000/svg"><image href="https://evil.example/t.png"/></svg>""".toByteArray()
                    )
                )
            )
            fail("Expected external URL SVG rejection")
        } catch (_: IllegalArgumentException) {}

        // 3. Reserved built-in themeId overwrite
        try {
            repo.importThemePackZip(
                makeZip(
                    mapOf(
                        "manifest.json" to """{"schemaVersion":1,"themeId":"the-tree","name":"Hijack","slots":{"box.sage":"box.png"}}""".toByteArray(),
                        "box.png" to tinyPng
                    )
                )
            )
            fail("Expected reserved ID rejection")
        } catch (_: IllegalArgumentException) {}

        // 4. CSS injection inside tokens.light
        try {
            repo.importThemePackZip(
                makeZip(
                    mapOf(
                        "manifest.json" to """{"schemaVersion":1,"themeId":"bad-css","name":"BadCss","slots":{"box.sage":"box.png"},"tokens":{"light":{"--bg":"#fff;}body{display:none"}}}""".toByteArray(),
                        "box.png" to tinyPng
                    )
                )
            )
            fail("Expected CSS token injection rejection")
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun inkStrokeKindAndPinkColorRoundTripBackwardCompatibly() {
        val raw = JSONObject(
            """
            {
              "version": 1,
              "revision": 1,
              "bookId": "bk-1",
              "highlights": [],
              "strokes": [
                {"id":"st_pen","unitId":"u1","color":"red","width":2.6,"points":[[0.1,10.0],[0.2,20.0]]},
                {"id":"st_hl","unitId":"u1","kind":"hl","color":"pink","width":20.0,"opacity":0.44,"smooth":"strong","points":[[0.1,30.0],[0.4,32.0]]}
              ]
            }
            """.trimIndent()
        )
        val parsed = BookAnnotations.fromJsonStrict(raw, "bk-1")
        assertEquals("pen", parsed.strokes[0].kind)
        assertEquals("hl", parsed.strokes[1].kind)
        assertEquals("pink", parsed.strokes[1].color)
        assertEquals(20.0, parsed.strokes[1].width, 0.01)

        val reserialized = parsed.toJson()
        val reparsed = BookAnnotations.fromJsonStrict(reserialized, "bk-1")
        assertEquals("pen", reparsed.strokes[0].kind)
        assertEquals("hl", reparsed.strokes[1].kind)
        assertEquals("pink", reparsed.strokes[1].color)
        assertFalse(reserialized.getJSONArray("strokes").getJSONObject(0).has("kind"))
        assertEquals("hl", reserialized.getJSONArray("strokes").getJSONObject(1).getString("kind"))
    }
}
