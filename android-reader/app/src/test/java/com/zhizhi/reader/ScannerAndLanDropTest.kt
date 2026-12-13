package com.zhizhi.reader

import com.zhizhi.reader.data.ApkUpdateVerifier
import com.zhizhi.reader.data.ApkUploadResult
import com.zhizhi.reader.data.BookRepository
import com.zhizhi.reader.data.LanDropServer
import com.zhizhi.reader.data.LocalScanner
import com.zhizhi.reader.data.ScanStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets

class ScannerAndLanDropTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makeZhizhiHtml(id: String, title: String): String = """
        <!DOCTYPE html>
        <html lang="zh-CN">
        <head>
          <meta charset="utf-8">
          <meta name="generator" content="zhizhi-study-handbook-v2.4">
          <title>$title</title>
        </head>
        <body>
          <main class="main"><article class="unit" data-uid="u1"><h2>第一节</h2><p>这是一段足够长的正文内容用于测试扫描与导入。</p></article></main>
          <script type="application/json" id="hb-data">{"id":"$id","title":"$title","units":[{"id":"u1"}]}</script>
        </body>
        </html>
    """.trimIndent()

    @Test
    fun scansWeChatQqAndDownloadFoldersWithAccurateStatusAndBoundedReads() {
        val fakeSdcard = tempFolder.newFolder("sdcard")
        val wxDir = File(fakeSdcard, "Download/WeiXin").apply { mkdirs() }
        val qqDir = File(fakeSdcard, "Download/QQ").apply { mkdirs() }
        val legacyQqDir = File(fakeSdcard, "Tencent/QQfile_recv").apply { mkdirs() }

        val wxFile = File(wxDir, "知枝-数据挖掘.html").apply {
            writeText(makeZhizhiHtml("dm-2026", "知枝-数据挖掘"), StandardCharsets.UTF_8)
        }
        val qqFile = File(qqDir, "知枝-信息系统.html").apply {
            writeText(makeZhizhiHtml("isad-2026", "知枝-信息系统"), StandardCharsets.UTF_8)
        }
        // Fake non-HTML file with .html extension should be skipped
        File(legacyQqDir, "corrupt.html").writeText(
            "not an html document at all just random bytes padding padding padding padding padding padding padding padding",
            StandardCharsets.UTF_8
        )
        // Real QQ legacy file
        File(legacyQqDir, "商务规则建模.html").writeText(
            makeZhizhiHtml("brm-2026", "商务规则建模"),
            StandardCharsets.UTF_8
        )

        val repo = BookRepository(tempFolder.newFolder("books"))
        // Pre-import qqFile with an older importedAt so it shows as UPDATABLE
        val imported = repo.importHtml(qqFile.readBytes(), qqFile.name)
        qqFile.setLastModified(imported.book.importedAt + 10_000L)

        val found = LocalScanner.scanForHtmlHandbooks(fakeSdcard, repo.listBooks())
        assertEquals(3, found.size)

        val byTitle = found.associateBy { it.title }
        assertEquals("微信下载", byTitle["知枝-数据挖掘"]?.sourceLabel)
        assertEquals(ScanStatus.NEW, byTitle["知枝-数据挖掘"]?.status)

        assertEquals("QQ下载", byTitle["知枝-信息系统"]?.sourceLabel)
        assertEquals(ScanStatus.UPDATABLE, byTitle["知枝-信息系统"]?.status)

        assertEquals("QQ接收", byTitle["商务规则建模"]?.sourceLabel)
        assertEquals(ScanStatus.NEW, byTitle["商务规则建模"]?.status)
        assertTrue(wxFile.exists())

        // Bounded stream read must reject files exceeding maxBytes
        try {
            LocalScanner.readFileBytesBounded(wxFile, 64)
            fail("Expected readFileBytesBounded to enforce hard byte cap")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun lanDropServerEnforcesHostOriginUploadTokenHeaderBoundsAndCleansTempFiles() {
        val repo = BookRepository(tempFolder.newFolder("books-lan"))
        val lanTmpDir = tempFolder.newFolder("lan-tmp")
        val receivedApkNames = ArrayList<String>()
        val server = LanDropServer(
            tempDir = lanTmpDir,
            bindAddressOverride = InetAddress.getLoopbackAddress(),
            onReceiveApkFile = { _, name ->
                receivedApkNames.add(name)
                ApkUploadResult(versionName = "0.2.1", versionCode = 3L, isSameVersion = false)
            }
        ) { tempFile, fileName ->
            val bytes = LocalScanner.readFileBytesBounded(tempFile, BookRepository.MAX_HTML_BYTES)
            repo.importHtml(bytes, fileName, isSample = false, replaceMatchingCourse = true)
        }
        try {
            server.start(preferredPort = 18765)
            assertTrue("Session token should be high-entropy", server.sessionToken.length >= 16)
            assertEquals("Upload secret should be 128-bit hex", 32, server.uploadSecret.length)

            val hostPort = "127.0.0.1:${server.port}"
            val base = "http://$hostPort/${server.sessionToken}"

            // 1. Valid GET /<token> returns 200 upload page containing X-Zhizhi-Token
            val getConn = (URL(base).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
            }
            assertEquals(200, getConn.responseCode)
            val pageHtml = getConn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            assertTrue(pageHtml.contains("知枝 · 电脑传书"))
            assertTrue(pageHtml.contains("X-Zhizhi-Token"))
            assertTrue(pageHtml.contains("/upload-apk"))
            getConn.disconnect()

            // 2. DNS rebinding protection: wrong Host header MUST return 403
            val badHostStatus = rawHttpStatus(
                port = server.port,
                rawRequest = "GET /${server.sessionToken} HTTP/1.1\r\nHost: evil.attacker:80\r\n\r\n"
            )
            assertTrue("Expected 403 for forged Host, got $badHostStatus", badHostStatus.contains("403"))

            // 3. Oversized headers (>16KB) MUST return 431
            val hugeHeader = "X-Pad: " + "a".repeat(3000) + "\r\n"
            val hugeReq = "GET /${server.sessionToken} HTTP/1.1\r\nHost: $hostPort\r\n" + hugeHeader.repeat(7) + "\r\n"
            val hugeStatus = rawHttpStatus(server.port, hugeReq)
            assertTrue("Expected 431 for oversized headers, got $hugeStatus", hugeStatus.contains("431"))

            // 4. Wrong path returns 404
            val badConn = (URL("http://$hostPort/wrongtoken").openConnection() as HttpURLConnection)
            assertEquals(404, badConn.responseCode)
            badConn.disconnect()

            val htmlBytes = makeZhizhiHtml("lan-course", "局域网测试课程").toByteArray(StandardCharsets.UTF_8)

            // 5. POST without X-Zhizhi-Token MUST return 403
            val noTokConn = (URL("$base/upload?name=test.html").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(htmlBytes.size)
                outputStream.use { it.write(htmlBytes) }
            }
            assertEquals(403, noTokConn.responseCode)
            noTokConn.disconnect()

            // 6. POST with cross-origin Origin header MUST return 403 even with token
            val badOriginStatus = rawHttpStatus(
                port = server.port,
                rawRequest = "POST /${server.sessionToken}/upload?name=a.html HTTP/1.1\r\n" +
                    "Host: $hostPort\r\n" +
                    "Origin: https://evil.example\r\n" +
                    "X-Zhizhi-Token: ${server.uploadSecret}\r\n" +
                    "Content-Length: ${htmlBytes.size}\r\n\r\n" +
                    String(htmlBytes, StandardCharsets.UTF_8)
            )
            assertTrue("Expected 403 for cross-origin Origin, got $badOriginStatus", badOriginStatus.contains("403"))

            // 7. Valid POST with X-Zhizhi-Token + matching Origin streams via temp file and imports cleanly
            val postConn = (URL("$base/upload?name=%E6%B5%8B%E8%AF%95.html").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Origin", "http://$hostPort")
                setRequestProperty("X-Zhizhi-Token", server.uploadSecret)
                setFixedLengthStreamingMode(htmlBytes.size)
                outputStream.use { it.write(htmlBytes) }
            }
            assertEquals(200, postConn.responseCode)
            val respJson = JSONObject(postConn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText())
            assertTrue(respJson.getBoolean("ok"))
            assertEquals("局域网测试课程", respJson.getString("title"))
            assertFalse(respJson.getBoolean("updated"))
            postConn.disconnect()

            assertEquals(1, repo.listBooks().size)
            assertEquals("局域网测试课程", repo.listBooks()[0].title)
            assertEquals("Temp upload files must be deleted after import", 0, lanTmpDir.listFiles()?.size ?: 0)

            // 8. Valid auth but non-HTML upload returns 400 and cleans temp file
            val junk = "plain text not html".toByteArray(StandardCharsets.UTF_8)
            val junkConn = (URL("$base/upload?name=bad.txt").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("X-Zhizhi-Token", server.uploadSecret)
                setFixedLengthStreamingMode(junk.size)
                outputStream.use { it.write(junk) }
            }
            assertEquals(400, junkConn.responseCode)
            junkConn.disconnect()
            assertEquals(0, lanTmpDir.listFiles()?.size ?: 0)

            // 8b. APK push endpoint enforces auth, .apk extension, ZIP magic header, and temp cleanup
            val fakeZipApk = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
            val apkNoTok = (URL("$base/upload-apk?name=update.apk").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(fakeZipApk.size)
                outputStream.use { it.write(fakeZipApk) }
            }
            assertEquals(403, apkNoTok.responseCode)
            apkNoTok.disconnect()

            // Cross-origin Origin on /upload-apk MUST return 403
            val apkBadOrigin = rawHttpStatus(
                port = server.port,
                rawRequest = "POST /${server.sessionToken}/upload-apk?name=upd.apk HTTP/1.1\r\n" +
                    "Host: $hostPort\r\n" +
                    "Origin: https://evil.example\r\n" +
                    "X-Zhizhi-Token: ${server.uploadSecret}\r\n" +
                    "Content-Length: ${fakeZipApk.size}\r\n\r\n"
            )
            assertTrue("Expected 403 for cross-origin APK upload, got $apkBadOrigin", apkBadOrigin.contains("403"))

            // Duplicate Content-Length header MUST return 400
            val dupHeaderStatus = rawHttpStatus(
                port = server.port,
                rawRequest = "POST /${server.sessionToken}/upload-apk?name=upd.apk HTTP/1.1\r\n" +
                    "Host: $hostPort\r\n" +
                    "X-Zhizhi-Token: ${server.uploadSecret}\r\n" +
                    "Content-Length: 8\r\n" +
                    "Content-Length: 8\r\n\r\n"
            )
            assertTrue("Expected 400 for duplicate security header, got $dupHeaderStatus", dupHeaderStatus.contains("400"))

            // Oversized APK (>60MB declared) MUST return 413 immediately without staging
            val apkTooLarge = rawHttpStatus(
                port = server.port,
                rawRequest = "POST /${server.sessionToken}/upload-apk?name=huge.apk HTTP/1.1\r\n" +
                    "Host: $hostPort\r\n" +
                    "X-Zhizhi-Token: ${server.uploadSecret}\r\n" +
                    "Content-Length: ${ApkUpdateVerifier.MAX_APK_BYTES + 1}\r\n\r\n"
            )
            assertTrue("Expected 413 for >60MB APK, got $apkTooLarge", apkTooLarge.contains("413"))

            val apkBadMagic = "NOT_A_ZIP_APK".toByteArray(StandardCharsets.UTF_8)
            val apkBadConn = (URL("$base/upload-apk?name=fake.apk").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Origin", "http://$hostPort")
                setRequestProperty("X-Zhizhi-Token", server.uploadSecret)
                setFixedLengthStreamingMode(apkBadMagic.size)
                outputStream.use { it.write(apkBadMagic) }
            }
            assertEquals(400, apkBadConn.responseCode)
            apkBadConn.disconnect()
            assertEquals(0, lanTmpDir.listFiles()?.size ?: 0)

            val apkOkConn = (URL("$base/upload-apk?name=zhizhi_v0.2.1.apk").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Origin", "http://$hostPort")
                setRequestProperty("X-Zhizhi-Token", server.uploadSecret)
                setFixedLengthStreamingMode(fakeZipApk.size)
                outputStream.use { it.write(fakeZipApk) }
            }
            assertEquals(200, apkOkConn.responseCode)
            val apkJson = JSONObject(apkOkConn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText())
            assertTrue(apkJson.getBoolean("ok"))
            assertEquals("0.2.1", apkJson.getString("versionName"))
            assertEquals(3L, apkJson.getLong("versionCode"))
            apkOkConn.disconnect()
            assertEquals(listOf("zhizhi_v0.2.1.apk"), receivedApkNames)
            assertEquals(0, lanTmpDir.listFiles()?.size ?: 0)

            // 9. Repeated bad requests rate-limit ONLY that peer (429) without killing server session
            repeat(12) {
                val probe = (URL("http://$hostPort/unknown-probe-$it").openConnection() as HttpURLConnection)
                probe.responseCode
                probe.disconnect()
            }
            assertTrue("Unauthenticated probe spam must NOT kill active LAN server", server.isRunning())
            val throttled = (URL("http://$hostPort/unknown-probe-final").openConnection() as HttpURLConnection)
            assertEquals(429, throttled.responseCode)
            throttled.disconnect()
        } finally {
            server.stop()
        }
    }

    @Test
    fun apkUpdateVerifierRejectsWrongPkgCertMismatchAndDowngrade() {
        val pinned = ApkUpdateVerifier.PINNED_RELEASE_CERT_SHA256
        val evil = "0000000000000000000000000000000000000000000000000000000000000000"

        // Valid upgrade
        ApkUpdateVerifier.verifyApkMetadata(
            expectedPackageName = "com.zhizhi.reader",
            currentVersionCode = 2L,
            installedCertSha256s = setOf(pinned),
            apkPackageName = "com.zhizhi.reader",
            apkVersionCode = 3L,
            apkCertSha256s = setOf(pinned),
            enforcePinnedReleaseCert = true
        )

        // Wrong package name
        try {
            ApkUpdateVerifier.verifyApkMetadata(
                "com.zhizhi.reader", 2L, setOf(pinned),
                "com.other.app", 3L, setOf(pinned), true
            )
            fail("Expected package mismatch to fail")
        } catch (_: IllegalArgumentException) {}

        // Cert mismatch / appended untrusted signer
        try {
            ApkUpdateVerifier.verifyApkMetadata(
                "com.zhizhi.reader", 2L, setOf(pinned),
                "com.zhizhi.reader", 3L, setOf(pinned, evil), true
            )
            fail("Expected appended signer to fail")
        } catch (_: IllegalArgumentException) {}

        // Downgrade blocked
        try {
            ApkUpdateVerifier.verifyApkMetadata(
                "com.zhizhi.reader", 3L, setOf(pinned),
                "com.zhizhi.reader", 2L, setOf(pinned), true
            )
            fail("Expected version downgrade to fail")
        } catch (_: IllegalArgumentException) {}
    }

    private fun rawHttpStatus(port: Int, rawRequest: String): String {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5000
            sock.getOutputStream().write(rawRequest.toByteArray(StandardCharsets.UTF_8))
            sock.getOutputStream().flush()
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            return reader.readLine().orEmpty()
        }
    }
}
