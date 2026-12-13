package com.zhizhi.reader.data

import com.zhizhi.reader.model.ImportResult
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardened, zero-dependency, on-demand local Wi-Fi drag-and-drop HTTP server.
 * - Starts ONLY while the user explicitly opens "电脑传书" and closes all active sockets on dismiss/pause.
 * - Binds strictly to the detected Wi-Fi IPv4 interface (never wildcard 0.0.0.0).
 * - Requires an 80-bit session URL token + 128-bit X-Zhizhi-Token upload header + strict Host & Origin validation,
 *   and auto-locks after repeated invalid auth attempts.
 * - Bounds concurrent workers & queue, aggregate header size, absolute request deadline,
 *   and streams uploads into size-capped temporary files (never pre-allocating declared Content-Length).
 */
data class ApkUploadResult(
    val versionName: String,
    val versionCode: Long,
    val isSameVersion: Boolean
)

class LanDropServer(
    private val tempDir: File,
    private val bindAddressOverride: InetAddress? = null,
    private val onReceiveApkFile: ((tempFile: File, fileName: String) -> ApkUploadResult)? = null,
    private val onImportHtmlFile: (tempFile: File, fileName: String) -> ImportResult
) {
    private val running = AtomicBoolean(false)
    private val rateLimitLock = Any()
    private val failedAuthByPeer = HashMap<String, Int>()
    private val activeSockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var workers: ThreadPoolExecutor? = null

    var port: Int = 0
        private set
    var boundHost: String = "127.0.0.1"
        private set
    var sessionToken: String = ""
        private set
    var uploadSecret: String = ""
        private set

    fun isRunning(): Boolean = running.get()

    fun start(preferredPort: Int = 8765): String {
        check(running.compareAndSet(false, true)) { "Server already running" }
        try {
            tempDir.mkdirs()
            synchronized(rateLimitLock) { failedAuthByPeer.clear() }
            sessionToken = generateSessionToken()
            uploadSecret = generateUploadSecret()

            val bindAddr = bindAddressOverride ?: detectLanInetAddress() ?: InetAddress.getLoopbackAddress()
            val ss = bindPort(bindAddr, preferredPort)
            serverSocket = ss
            port = ss.localPort
            boundHost = bindAddr.hostAddress ?: "127.0.0.1"

            val executor = ThreadPoolExecutor(
                2,
                2,
                0L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(MAX_QUEUED_SOCKETS)
            )
            workers = executor

            val thread = Thread({
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    if (!running.get()) {
                        closeQuietly(client)
                        break
                    }
                    activeSockets.add(client)
                    try {
                        executor.execute {
                            try {
                                handleClient(client)
                            } finally {
                                activeSockets.remove(client)
                                closeQuietly(client)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        activeSockets.remove(client)
                        closeQuietly(client)
                    }
                }
            }, "zhizhi-lan-drop").apply {
                isDaemon = true
                start()
            }
            acceptThread = thread
            return "http://$boundHost:$port/$sessionToken"
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null

        val exec = workers
        workers = null
        exec?.shutdownNow()

        // Close every active/queued socket via the concurrent set's weakly consistent iterator (never toList())
        val it = activeSockets.iterator()
        while (it.hasNext()) {
            val sock = it.next()
            it.remove()
            closeQuietly(sock)
        }
        acceptThread = null
    }

    private fun bindPort(bindAddr: InetAddress, startPort: Int): ServerSocket {
        for (p in startPort..(startPort + 15)) {
            runCatching {
                return ServerSocket(p, 8, bindAddr).apply { reuseAddress = true }
            }
        }
        return ServerSocket(0, 8, bindAddr).apply { reuseAddress = true }
    }

    private fun handleClient(sock: Socket) {
        if (!running.get()) return
        val peerIp = sock.inetAddress?.hostAddress ?: "unknown"
        val nowMs = System.currentTimeMillis()
        val headerDeadlineMs = nowMs + HEADER_DEADLINE_MS
        val totalDeadlineMs = nowMs + TOTAL_REQUEST_DEADLINE_MS

        runCatching {
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            if (isPeerBlocked(peerIp)) {
                sendResponse(output, 429, "Too Many Requests", "text/plain; charset=utf-8", "Rate limited")
                return
            }

            val headerBytesRead = IntArray(1)
            val requestLine = readHeaderLineBounded(sock, input, headerDeadlineMs, headerBytesRead) ?: return
            if (headerBytesRead[0] > MAX_HEADER_BYTES) {
                sendResponse(output, 431, "Request Header Fields Too Large", "text/plain; charset=utf-8", "Headers too large")
                return
            }

            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                sendResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request")
                return
            }
            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val pathOnly = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")

            val headers = HashMap<String, String>()
            var headerLines = 0
            while (true) {
                val line = readHeaderLineBounded(sock, input, headerDeadlineMs, headerBytesRead) ?: break
                if (line === HEADER_LINE_TOO_LONG_SENTINEL) {
                    sendResponse(output, 431, "Request Header Fields Too Large", "text/plain; charset=utf-8", "Header line too long")
                    return
                }
                if (line.isEmpty()) break
                headerLines++
                if (headerLines > MAX_HEADER_LINES || headerBytesRead[0] > MAX_HEADER_BYTES) {
                    sendResponse(output, 431, "Request Header Fields Too Large", "text/plain; charset=utf-8", "Headers too large")
                    return
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    if (key in SINGLETON_SECURITY_HEADERS && headers.containsKey(key)) {
                        sendResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Duplicate $key header")
                        return
                    }
                    headers[key] = value
                }
            }

            val expectedHost = "$boundHost:$port"
            val hostHeader = headers["host"].orEmpty().trim()
            if (!constantTimeEquals(hostHeader, expectedHost)) {
                sendResponse(output, 403, "Forbidden", "text/plain; charset=utf-8", "Invalid Host")
                return
            }

            val expectedBase = "/$sessionToken"
            when {
                method == "GET" && (constantTimeEquals(pathOnly, expectedBase) || constantTimeEquals(pathOnly, "$expectedBase/")) -> {
                    sendResponse(
                        output = output,
                        code = 200,
                        reason = "OK",
                        contentType = "text/html; charset=utf-8",
                        body = buildUploadPageHtml(expectedBase, uploadSecret),
                        extraHeaders = mapOf(
                            "X-Frame-Options" to "DENY",
                            "Referrer-Policy" to "no-referrer",
                            "Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none';"
                        )
                    )
                }

                method == "POST" && constantTimeEquals(pathOnly, "$expectedBase/upload") -> {
                    if (!verifyPostAuthHeaders(headers, expectedHost, peerIp, output)) return

                    val contentLen = headers["content-length"]?.toLongOrNull()
                    if (contentLen == null || contentLen <= 0L) {
                        sendJsonError(output, 411, "Length Required", "缺少有效的 Content-Length")
                        return
                    }
                    if (contentLen > BookRepository.MAX_HTML_BYTES) {
                        sendJsonError(output, 413, "Payload Too Large", "HTML 文件超过 30 MB 上限")
                        return
                    }

                    val fileName = parseQueryParam(query, "name")
                        ?.ifBlank { null }
                        ?: "局域网传书.html"

                    val tmpFile = File.createTempFile("zz-lan-", ".tmp", tempDir)
                    try {
                        val written = streamExactToFile(
                            sock,
                            input,
                            tmpFile,
                            contentLen,
                            BookRepository.MAX_HTML_BYTES.toLong(),
                            totalDeadlineMs
                        )
                        if (written != contentLen) {
                            runCatching { tmpFile.delete() }
                            sendJsonError(output, 400, "Bad Request", "上传数据不完整或超时")
                            return
                        }
                        if (!running.get()) {
                            runCatching { tmpFile.delete() }
                            sendJsonError(output, 503, "Service Unavailable", "传书服务已关闭")
                            return
                        }

                        val res = runCatching { onImportHtmlFile(tmpFile, fileName) }
                        runCatching { tmpFile.delete() }
                        res.onSuccess { imported ->
                            val json = JSONObject().apply {
                                put("ok", true)
                                put("title", imported.book.title)
                                put("updated", imported.updatedExisting)
                            }.toString()
                            sendResponse(output, 200, "OK", "application/json; charset=utf-8", json)
                        }.onFailure { err ->
                            sendJsonError(output, 400, "Bad Request", err.message ?: "导入失败")
                        }
                    } finally {
                        runCatching { tmpFile.delete() }
                    }
                }

                method == "POST" && constantTimeEquals(pathOnly, "$expectedBase/upload-apk") && onReceiveApkFile != null -> {
                    val apkCallback = onReceiveApkFile
                    if (!verifyPostAuthHeaders(headers, expectedHost, peerIp, output)) return

                    val contentLen = headers["content-length"]?.toLongOrNull()
                    if (contentLen == null || contentLen <= 0L) {
                        sendJsonError(output, 411, "Length Required", "缺少有效的 Content-Length")
                        return
                    }
                    if (contentLen > ApkUpdateVerifier.MAX_APK_BYTES) {
                        sendJsonError(output, 413, "Payload Too Large", "APK 文件超过 60 MB 上限")
                        return
                    }

                    val fileName = parseQueryParam(query, "name")
                        ?.ifBlank { null }
                        ?: "zhizhi-update.apk"
                    if (!fileName.lowercase().endsWith(".apk")) {
                        sendJsonError(output, 400, "Bad Request", "仅支持上传 .apk 安装包文件")
                        return
                    }

                    val apkDeadlineMs = System.currentTimeMillis() + APK_REQUEST_DEADLINE_MS
                    val tmpFile = File.createTempFile("zz-apk-", ".apk.tmp", tempDir)
                    try {
                        val written = streamExactToFile(
                            sock,
                            input,
                            tmpFile,
                            contentLen,
                            ApkUpdateVerifier.MAX_APK_BYTES,
                            apkDeadlineMs
                        )
                        if (written != contentLen) {
                            runCatching { tmpFile.delete() }
                            sendJsonError(output, 400, "Bad Request", "APK 上传不完整或超时")
                            return
                        }
                        if (!running.get()) {
                            runCatching { tmpFile.delete() }
                            sendJsonError(output, 503, "Service Unavailable", "传书服务已关闭")
                            return
                        }
                        if (!ApkUpdateVerifier.hasZipMagicHeader(tmpFile)) {
                            runCatching { tmpFile.delete() }
                            sendJsonError(output, 400, "Bad Request", "文件不是有效的 APK 安装包")
                            return
                        }

                        val res = runCatching { apkCallback.invoke(tmpFile, fileName) }
                        runCatching { tmpFile.delete() }
                        res.onSuccess { info ->
                            val json = JSONObject().apply {
                                put("ok", true)
                                put("versionName", info.versionName)
                                put("versionCode", info.versionCode)
                                put("sameVersion", info.isSameVersion)
                            }.toString()
                            sendResponse(output, 200, "OK", "application/json; charset=utf-8", json)
                        }.onFailure { err ->
                            sendJsonError(output, 400, "Bad Request", err.message ?: "APK 校验失败")
                        }
                    } finally {
                        runCatching { tmpFile.delete() }
                    }
                }

                else -> {
                    recordPeerFailure(peerIp)
                    sendResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found")
                }
            }
        }
    }

    private fun verifyPostAuthHeaders(
        headers: Map<String, String>,
        expectedHost: String,
        peerIp: String,
        output: OutputStream
    ): Boolean {
        val origin = headers["origin"]
        val expectedOrigin = "http://$expectedHost"
        if (origin != null && !constantTimeEquals(origin, expectedOrigin)) {
            recordPeerFailure(peerIp)
            sendJsonError(output, 403, "Forbidden", "来源校验失败")
            return false
        }
        val fetchSite = headers["sec-fetch-site"]
        if (fetchSite != null && fetchSite != "same-origin") {
            recordPeerFailure(peerIp)
            sendJsonError(output, 403, "Forbidden", "跨站请求已被拦截")
            return false
        }
        val providedToken = headers["x-zhizhi-token"].orEmpty()
        if (!constantTimeEquals(providedToken, uploadSecret)) {
            recordPeerFailure(peerIp)
            sendJsonError(output, 403, "Forbidden", "会话令牌无效")
            return false
        }
        return true
    }

    private fun isPeerBlocked(peerIp: String): Boolean = synchronized(rateLimitLock) {
        val count = failedAuthByPeer[peerIp] ?: 0
        if (count >= MAX_FAILED_AUTH_PER_PEER) return@synchronized true
        // Fail closed when all MAX_TRACKED_PEERS slots are saturated by blocked peers
        failedAuthByPeer.size >= MAX_TRACKED_PEERS &&
            !failedAuthByPeer.containsKey(peerIp) &&
            failedAuthByPeer.values.all { it >= MAX_FAILED_AUTH_PER_PEER }
    }

    private fun recordPeerFailure(peerIp: String) {
        synchronized(rateLimitLock) {
            val existing = failedAuthByPeer[peerIp]
            if (existing != null) {
                failedAuthByPeer[peerIp] = existing + 1
                return
            }
            if (failedAuthByPeer.size >= MAX_TRACKED_PEERS) {
                // Never evict an already-blocked peer; only reclaim a non-blocked slot
                val victim = failedAuthByPeer.entries
                    .filter { it.value < MAX_FAILED_AUTH_PER_PEER }
                    .minByOrNull { it.value }
                    ?.key
                if (victim != null) {
                    failedAuthByPeer.remove(victim)
                    failedAuthByPeer[peerIp] = 1
                }
                return
            }
            failedAuthByPeer[peerIp] = 1
        }
    }

    private fun readHeaderLineBounded(
        sock: Socket,
        input: InputStream,
        deadlineMs: Long,
        aggregateBytes: IntArray
    ): String? {
        val out = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0L) throw SocketTimeoutException("Header deadline exceeded")
            sock.soTimeout = remaining.coerceIn(200L, 10_000L).toInt()

            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name())
            }
            aggregateBytes[0]++
            if (aggregateBytes[0] > MAX_HEADER_BYTES + 1) {
                return out.toString(StandardCharsets.UTF_8.name())
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (bytes.isNotEmpty() && prev == '\r'.code) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.UTF_8)
            }
            if (out.size() >= MAX_SINGLE_HEADER_LINE_BYTES) {
                return HEADER_LINE_TOO_LONG_SENTINEL
            }
            out.write(b)
            prev = b
        }
    }

    private fun streamExactToFile(
        sock: Socket,
        input: InputStream,
        dest: File,
        expectedBytes: Long,
        maxBytes: Long,
        deadlineMs: Long
    ): Long {
        val buf = ByteArray(16 * 1024)
        var written = 0L
        FileOutputStream(dest).use { out ->
            while (written < expectedBytes) {
                if (!running.get()) return written
                val remainingMs = deadlineMs - System.currentTimeMillis()
                if (remainingMs <= 0L) return written
                sock.soTimeout = remainingMs.coerceIn(200L, 10_000L).toInt()

                val toRead = minOf(buf.size.toLong(), expectedBytes - written).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                written += n
                if (written > maxBytes) return -1L
                out.write(buf, 0, n)
            }
            out.flush()
        }
        return written
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            if (k == key) {
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                return runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            }
        }
        return null
    }

    private fun sendJsonError(output: OutputStream, code: Int, reason: String, message: String) {
        val json = JSONObject().apply {
            put("ok", false)
            put("error", message)
        }.toString()
        sendResponse(output, code, reason, "application/json; charset=utf-8", json)
    }

    private fun sendResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun closeQuietly(socket: Socket) {
        runCatching { socket.close() }
    }

    private fun buildUploadPageHtml(basePath: String, secret: String): String {
        val apkBlock = if (onReceiveApkFile != null) {
            """
          <div class="apk-box">
            <div class="apk-head">
              <strong>无痛覆盖更新 · 推送新版知枝 (.apk)</strong>
              <span>仅校验同包名与正式签名，零重导书、零丢批注</span>
            </div>
            <div class="apk-row">
              <button class="btn sec" type="button" id="pickApk">选择知枝新版 .apk 推送至平板</button>
              <input type="file" id="apkInput" accept=".apk,application/vnd.android.package-archive" hidden>
            </div>
          </div>
            """.trimIndent()
        } else {
            ""
        }
        return """
        <!DOCTYPE html>
        <html lang="zh-CN">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>知枝 · 局域网电脑传书</title>
        <style>
          body{margin:0;background:#FAF7F2;color:#27221E;font:15px/1.7 system-ui,-apple-system,"Microsoft YaHei",sans-serif;display:grid;place-items:center;min-height:100vh;padding:20px;box-sizing:border-box}
          .card{width:min(580px,100%);background:#FFFDF9;border:1px solid #E4DCCE;border-radius:12px;padding:28px}
          h1{margin:0 0 6px;font-size:21px;color:#171310}
          p{margin:0 0 18px;color:#5F564D;font-size:13.5px}
          .drop{border:2px dashed #CCC0AC;border-radius:10px;padding:34px 20px;text-align:center;background:#F3EEE5;cursor:pointer;transition:border-color .15s,background .15s}
          .drop.over{border-color:#2C5270;background:#EEF3F7}
          .btn{display:inline-block;margin-top:10px;background:#2C5270;color:#FFFDF9;border:0;border-radius:7px;padding:8px 18px;font-size:14px;cursor:pointer}
          .btn.sec{margin-top:0;background:#FFFDF9;color:#1B6445;border:1px solid #B7D2C3;font-weight:600}
          .btn.sec:hover{background:#EDF4F0}
          .apk-box{margin-top:18px;padding:14px 16px;border:1px solid #E4DCCE;border-radius:10px;background:#FAF7F2}
          .apk-head{display:flex;flex-direction:column;gap:2px;margin-bottom:10px}
          .apk-head strong{font-size:13.5px;color:#171310}
          .apk-head span{font-size:12px;color:#5F564D}
          #log{margin-top:16px;font-size:13px;list-style:none;padding:0}
          #log li{padding:7px 10px;border-radius:6px;margin-bottom:6px;background:#F3EEE5}
          #log li.ok{background:#EDF4F0;color:#1B6445}
          #log li.err{background:#F9EFEA;color:#A33120}
        </style>
        </head>
        <body>
        <div class="card">
          <h1>知枝 · 电脑传书</h1>
          <p>把电脑上的知枝离线学习手册 <strong>.html</strong> 直接拖进下方区域，即可秒传到平板书架（支持一次拖多个文件，同课自动热更新并保留批注）。</p>
          <div class="drop" id="drop">
            <div>将 .html 文件拖拽到此处</div>
            <button class="btn" type="button" id="pick">或点击选择文件</button>
            <input type="file" id="fileInput" accept=".html,.htm,text/html" multiple hidden>
          </div>
          $apkBlock
          <ul id="log"></ul>
        </div>
        <script>
        (function(){
          var uploadToken=${JSONObject.quote(secret)};
          var drop=document.getElementById('drop'), pick=document.getElementById('pick'), inp=document.getElementById('fileInput'), log=document.getElementById('log');
          pick.onclick=function(){inp.click();};
          drop.onclick=function(e){if(e.target!==pick)inp.click();};
          drop.ondragover=function(e){e.preventDefault();drop.classList.add('over');};
          drop.ondragleave=function(){drop.classList.remove('over');};
          drop.ondrop=function(e){e.preventDefault();drop.classList.remove('over');uploadFiles(e.dataTransfer.files);};
          inp.onchange=function(){uploadFiles(inp.files);inp.value='';};
          var pickApk=document.getElementById('pickApk'), apkInp=document.getElementById('apkInput');
          if(pickApk&&apkInp){
            pickApk.onclick=function(){apkInp.click();};
            apkInp.onchange=function(){if(apkInp.files&&apkInp.files.length)uploadApk(apkInp.files[0]);apkInp.value='';};
          }
          async function uploadFiles(files){
            for(var i=0;i<files.length;i++){
              var f=files[i];
              if(f.name.toLowerCase().endsWith('.apk')&&apkInp){await uploadApk(f);continue;}
              var li=document.createElement('li');
              li.textContent='正在传输：'+f.name+' ...';
              log.prepend(li);
              try{
                var buf=await f.arrayBuffer();
                var resp=await fetch(${JSONObject.quote("$basePath/upload")} + '?name=' + encodeURIComponent(f.name),{
                  method:'POST',
                  headers:{'X-Zhizhi-Token': uploadToken},
                  body:buf
                });
                var data=await resp.json();
                if(data.ok){
                  li.className='ok';
                  li.textContent='✓ 已入库：《'+data.title+'》'+(data.updated?'（更新正文并保留原批注）':'（新书）');
                }else{
                  li.className='err';
                  li.textContent='✗ 失败：'+f.name+' — '+(data.error||'未知错误');
                }
              }catch(err){
                li.className='err';
                li.textContent='✗ 传输中断：'+f.name;
              }
            }
          }
          async function uploadApk(f){
            var li=document.createElement('li');
            li.textContent='正在上传并校验更新包：'+f.name+' ...';
            log.prepend(li);
            try{
              var buf=await f.arrayBuffer();
              var resp=await fetch(${JSONObject.quote("$basePath/upload-apk")} + '?name=' + encodeURIComponent(f.name),{
                method:'POST',
                headers:{'X-Zhizhi-Token': uploadToken},
                body:buf
              });
              var data=await resp.json();
              if(data.ok){
                li.className='ok';
                li.textContent='✓ 安装包校验通过：v'+data.versionName+' (code '+data.versionCode+') — 请在平板弹窗确认覆盖安装';
              }else{
                li.className='err';
                li.textContent='✗ 安装包被拒绝：'+(data.error||'签名或版本校验失败');
              }
            }catch(err){
              li.className='err';
              li.textContent='✗ 更新包传输中断：'+f.name;
            }
          }
        })();
        </script>
        </body>
        </html>
        """.trimIndent()
    }

    companion object {
        private const val TOKEN_CHARS = "abcdefghjkmnpqrstuvwxyz23456789"
        private const val MAX_QUEUED_SOCKETS = 4
        private const val MAX_HEADER_LINES = 64
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_SINGLE_HEADER_LINE_BYTES = 4096
        private const val HEADER_DEADLINE_MS = 10_000L
        private const val TOTAL_REQUEST_DEADLINE_MS = 45_000L
        private const val APK_REQUEST_DEADLINE_MS = 90_000L
        private const val MAX_FAILED_AUTH_PER_PEER = 12
        private const val MAX_TRACKED_PEERS = 64
        private val HEADER_LINE_TOO_LONG_SENTINEL = String(charArrayOf('\u0000'))
        private val SINGLETON_SECURITY_HEADERS = setOf(
            "host", "origin", "sec-fetch-site", "x-zhizhi-token", "content-length"
        )

        /** 16 chars from 31-char unambiguous alphabet (~79 bits) grouped in 4s for readable typing. */
        fun generateSessionToken(): String {
            val rnd = SecureRandom()
            return buildString(19) {
                for (i in 0 until 16) {
                    if (i > 0 && i % 4 == 0) append('-')
                    append(TOKEN_CHARS[rnd.nextInt(TOKEN_CHARS.length)])
                }
            }
        }

        /** 128-bit hex upload token sent via X-Zhizhi-Token header. */
        fun generateUploadSecret(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun constantTimeEquals(a: String, b: String): Boolean {
            val ab = a.toByteArray(StandardCharsets.UTF_8)
            val bb = b.toByteArray(StandardCharsets.UTF_8)
            return MessageDigest.isEqual(ab, bb)
        }

        fun detectLanInetAddress(): InetAddress? = runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            var fallback: InetAddress? = null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        if (iface.name.startsWith("wlan", ignoreCase = true)) return@runCatching addr
                        fallback = addr
                    }
                }
            }
            fallback
        }.getOrNull()

        fun detectLanIpv4(): String? = detectLanInetAddress()?.hostAddress
    }
}
