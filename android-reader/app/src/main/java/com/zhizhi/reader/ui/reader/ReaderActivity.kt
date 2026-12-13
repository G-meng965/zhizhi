package com.zhizhi.reader.ui.reader

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.zhizhi.reader.R
import com.zhizhi.reader.ZhizhiApp
import com.zhizhi.reader.data.AppPrefs
import com.zhizhi.reader.data.BookRepository
import com.zhizhi.reader.data.ThemePackRepository
import com.zhizhi.reader.databinding.ActivityReaderBinding
import com.zhizhi.reader.model.BookAnnotations
import com.zhizhi.reader.model.BookMeta
import com.zhizhi.reader.model.CorruptDataException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BOOK_ID = "extra_book_id"
        private const val WEB_MESSAGE_OBJECT = "ZhizhiChannel"
        private const val KEY_PENDING_SAVE_IMAGE_PATH = "pending_save_image_path"
        private val HL_STYLES = listOf("highlight", "underline", "textcolor")
        private val INK_WIDTHS = listOf(1.8f, 2.6f, 4.2f)
        private val INK_SMOOTHS = listOf("off", "light", "strong")
        private val VISUAL_STATE_REQ_SEQ = AtomicLong(1L)
    }

    private lateinit var binding: ActivityReaderBinding
    private lateinit var app: ZhizhiApp
    private lateinit var repository: BookRepository
    private lateinit var themePacks: ThemePackRepository
    private lateinit var prefs: AppPrefs
    private lateinit var notesAdapter: NotesDrawerAdapter
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var webView: ZhizhiWebView? = null
    private var activeReplyProxy: JavaScriptReplyProxy? = null
    private var sessionToken: String = ""
    private var bookId: String = ""
    private var bookMeta: BookMeta? = null
    private var bookGeneration: Long = 1L
    private var currentAnnotations: BookAnnotations = BookAnnotations.empty("")
    private var isAnnotatorReady: Boolean = false
    private var isAnnotationsReadOnly: Boolean = false
    private var isRestoring: Boolean = false
    private var isExiting: Boolean = false
    private var isCapturingImage: Boolean = false
    private var activeCaptureToken: Long = 0L
    private var captureJob: Job? = null
    private var exitTimeoutJob: Job? = null
    private var isDarkChrome: Boolean = false
    private var isFullscreen: Boolean = false
    private var isNotesOpen: Boolean = false
    private var isTocOpen: Boolean = false
    private var isProgPopOpen: Boolean = false
    private var activeSettingsDialog: AlertDialog? = null
    private var settingsFontLabelView: TextView? = null
    private var pendingSaveImagePath: String? = null

    // Bridged HTML handbook capabilities & states (U-12 fused single top bar)
    private var hasToc: Boolean = false
    private var hasProgPop: Boolean = false
    private var hasRecite: Boolean = false
    private var isReciteActive: Boolean = false
    private var hasExamEn: Boolean = false
    private var isExamEnActive: Boolean = false
    private var hasVocab: Boolean = false
    private var isVocabOnlyActive: Boolean = false
    private var vocabCount: Int = 0
    private var hasFontSize: Boolean = false
    private var currentFontStep: Int = 0

    private val pendingActionCallbacks = HashMap<String, (JSONObject) -> Unit>()
    private val consumedShortcutKeyCodes = HashSet<Int>()

    // Always-visible fused top-bar tool states (U-06b)
    // Default opens with pencil armed in pen-only mode (fingers scroll 120Hz & tap highlights);
    // if user previously enabled touchMarkup (finger drawing), default safely to browse on open!
    private var currentMode: String = "draw" // "draw" | "highlight" | "eraser" | "browse"
    private var lastPenTool: String = "draw" // "draw" | "highlight"
    private var hlColor: String = "yellow"   // "pink" | "yellow" | "green" | "blue"
    private var hlStyle: String = "highlight"
    private var hlFadeInput: String = "free" // "free" | "text"
    private var hlKeepInput: String = "text" // "text" | "free"
    private var inkColor: String = "red"     // "red" | "yellow" | "green" | "blue"
    private var inkWidth: Float = 2.6f
    private var inkSmooth: String = "light"
    private var markupFadeMode: Boolean = false // false = 默认涂画后不消失（留痕）; true = 涂画后自动消失（渐隐）
    private var touchMarkup: Boolean = false
    private var activeThemePackId: String = ThemePackRepository.DEFAULT_THEME_ID
    private var themeOverrideSeq: Long = 1L
    private var canUndo: Boolean = false
    private var hasActiveFadeTrails: Boolean = false

    // Read progress / read count state (always shown in top bar)
    private var currentProgressPct: Int = 0
    private var currentReadUnits: Int = 0
    private var currentTotalUnits: Int = 0

    // Notes filter states
    private var filterOnlyWithNotes: Boolean = false
    private var filterColor: String? = null
    private var notesQuery: String = ""

    private val savePngDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
            val path = pendingSaveImagePath
            pendingSaveImagePath = null
            if (uri != null) {
                val staged = path?.let { File(it) }
                if (staged != null && staged.isFile && AnnotatedImageExporter.isInsideExportCacheDir(applicationContext, staged)) {
                    copyStagedPngToDocumentUri(uri, staged)
                } else {
                    runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                    toast("图片暂存文件已过期，请重新导出图片")
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPrefs(this)
        super.onCreate(savedInstanceState)

        app = application as ZhizhiApp
        repository = app.repository
        themePacks = app.themePacks

        if (savedInstanceState != null) {
            pendingSaveImagePath = savedInstanceState.getString(KEY_PENDING_SAVE_IMAGE_PATH)
        }

        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        bookId = intent.getStringExtra(EXTRA_BOOK_ID).orEmpty()
        if (bookId.isBlank()) {
            toast("缺少书籍标识")
            finish()
            return
        }

        hlColor = prefs.highlightColor
        hlStyle = prefs.highlightStyle
        hlFadeInput = prefs.hlFadeInputMode
        hlKeepInput = prefs.hlKeepInputMode
        inkColor = prefs.inkColor
        inkWidth = prefs.inkWidth
        inkSmooth = prefs.inkSmooth
        markupFadeMode = prefs.markupFadeMode
        touchMarkup = prefs.touchMarkupEnabled
        activeThemePackId = themePacks.resolveEffectiveThemeId(prefs.themePackId)
        // Upgrade safety: if user previously enabled finger-drawing (touchMarkup=true), open in browse mode
        // so their first finger scroll swipe never accidentally draws ink on the page!
        currentMode = if (touchMarkup) "browse" else "draw"
        isDarkChrome = resolveEffectiveDarkState()

        installOfflineServiceWorkerBlocker()
        setupBackHandling()
        setupTopBar()
        setupNotesDrawer()
        applyReaderToolbarThemeIcons()
        applyNativeChromeTheme(isDarkChrome)
        setMarkupControlsEnabled(false)

        loadBookAsyncAndStart()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_SAVE_IMAGE_PATH, pendingSaveImagePath)
    }

    override fun onPause() {
        webView?.cancelNativeStylusSession()
        consumedShortcutKeyCodes.clear()
        cancelActiveCapture()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isCapturingImage) {
            cancelActiveCapture()
        }
        if (prefs.themeMode == "system") {
            val sysDark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            if (sysDark != isDarkChrome) {
                applyNativeChromeTheme(sysDark)
                val themeStr = if (sysDark) "dark" else "light"
                sendJsCommand("applyThemeFromNative", JSONObject().put("theme", themeStr))
            }
        }
        refreshToolBarState()
    }

    override fun onDestroy() {
        cancelActiveCapture()
        activeSettingsDialog?.let { if (it.isShowing) runCatching { it.dismiss() } }
        activeSettingsDialog = null
        settingsFontLabelView = null
        exitTimeoutJob?.cancel()
        exitTimeoutJob = null
        destroyWebViewSafely()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun isLikelyExternalQwertyKeyboard(event: KeyEvent): Boolean {
        val dev = event.device ?: return false
        val name = dev.name.orEmpty()
        if (name.contains("pen", ignoreCase = true) || name.contains("stylus", ignoreCase = true)) {
            return false
        }
        if ((dev.sources and (InputDevice.SOURCE_STYLUS or InputDevice.SOURCE_BLUETOOTH_STYLUS)) != 0) {
            return false
        }
        return dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
            dev.hasKeys(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_SPACE).all { it }
    }

    /**
     * Xiaomi Smart Pen side-button shortcuts in markup mode (MIUI 13 emits PAGE_UP / PAGE_DOWN):
     * - PAGE_UP toggles Eraser <-> active pen tool.
     * - PAGE_DOWN invokes the exact same contextual undo/fade-undo behavior as the top-bar Undo button.
     * - External full QWERTY keyboards keep normal PageUp/PageDown scrolling!
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_PAGE_DOWN) {
            if (event.action == KeyEvent.ACTION_UP && consumedShortcutKeyCodes.remove(code)) {
                return true
            }
            val hasModifiers = event.isCtrlPressed || event.isAltPressed || event.isShiftPressed || event.isMetaPressed
            if (event.action == KeyEvent.ACTION_DOWN &&
                !hasModifiers &&
                !isLikelyExternalQwertyKeyboard(event) &&
                !isExiting &&
                !isCapturingImage &&
                !isTocOpen &&
                !isProgPopOpen &&
                !isAnnotationsReadOnly &&
                currentMode != "browse" &&
                webView?.isEditableInputFocused != true &&
                isAnnotatorReady
            ) {
                if (event.repeatCount > 0) return true
                consumedShortcutKeyCodes.add(code)
                webView?.cancelNativeStylusSession()
                when (code) {
                    KeyEvent.KEYCODE_PAGE_UP -> {
                        if (currentMode == "eraser") {
                            selectMode(lastPenTool)
                            toast("侧键：切回${if (lastPenTool == "draw") "铅笔" else "荧光笔"}")
                        } else {
                            if (currentMode == "draw" || currentMode == "highlight") {
                                lastPenTool = currentMode
                            }
                            selectMode("eraser")
                            toast("侧键：已切至橡皮")
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_PAGE_DOWN -> {
                        performContextualUndo()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun installOfflineServiceWorkerBlocker() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {
            runCatching {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                    object : ServiceWorkerClientCompat() {
                        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse {
                            return offlineBlockedResponse()
                        }
                    }
                )
            }
        }
    }

    private fun offlineBlockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        403,
        "Offline Blocked",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0))
    )

    private fun resolveEffectiveDarkState(): Boolean = when (prefs.themeMode) {
        "dark" -> true
        "light" -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun requestExitWithFlush() {
        if (isExiting) return
        cancelActiveCapture()
        isExiting = true
        webView?.markupActive = false
        webView?.cancelNativeStylusSession()
        setMarkupControlsEnabled(false)

        if (isAnnotatorReady && activeReplyProxy != null) {
            sendJsCommand("flushAndFreeze")
            exitTimeoutJob = uiScope.launch {
                delay(3_500L)
                if (isExiting && !isFinishing && !isDestroyed) {
                    handleExitFlushFailure("保存确认超时，可能有未落盘的批注改动。")
                }
            }
        } else {
            awaitSerialIoAndFinish()
        }
    }

    private fun handleExitFlushFailure(reason: String) {
        exitTimeoutJob?.cancel()
        exitTimeoutJob = null
        isExiting = false
        sendJsCommand("unfreezeExit")
        setMarkupControlsEnabled(!isAnnotationsReadOnly && isAnnotatorReady)
        pushToolStateToJs()

        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("批注尚未保存完成")
            .setMessage("$reason\n\n为防止丢失刚写的批注，请选择处理方式：")
            .setCancelable(false)
            .setPositiveButton("重试保存并退出") { _, _ -> requestExitWithFlush() }
            .setNeutralButton("留在页面继续编辑", null)
            .setNegativeButton("放弃未保存改动并退出") { _, _ ->
                sendJsCommand("discardExitRetry")
                isExiting = true
                awaitSerialIoAndFinish()
            }
            .show()
    }

    private fun awaitSerialIoAndFinish() {
        exitTimeoutJob?.cancel()
        exitTimeoutJob = null
        uiScope.launch {
            try {
                withContext(app.serialIoDispatcher) {}
            } finally {
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }
    }

    private fun loadBookAsyncAndStart() {
        uiScope.launch {
            try {
                val loaded = withContext(app.serialIoDispatcher) {
                    val meta = repository.getBook(bookId)
                        ?: throw IllegalStateException("找不到指定手册，可能已被删除")
                    val annResult = runCatching { repository.loadAnnotationsStrict(bookId) }
                    Pair(meta, annResult)
                }
                if (isFinishing || isDestroyed) return@launch

                bookMeta = loaded.first
                bookGeneration = loaded.first.generation
                binding.tvReaderTitle.text = loaded.first.title
                currentProgressPct = loaded.first.progressPercent
                currentReadUnits = loaded.first.readUnitCount
                currentTotalUnits = loaded.first.unitCount
                renderProgressChip()

                loaded.second.onSuccess { ann ->
                    currentAnnotations = ann
                    isAnnotationsReadOnly = false
                }.onFailure { err ->
                    currentAnnotations = BookAnnotations.empty(bookId)
                    isAnnotationsReadOnly = true
                    if (err is CorruptDataException) {
                        showCorruptAnnotationsDialog(err.message ?: "批注文件已损坏")
                    }
                }

                refreshNotesList()
                createAndLoadWebView()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("打开失败：${e.message}")
                finish()
            }
        }
    }

    private fun showCorruptAnnotationsDialog(msg: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("检测到批注文件异常")
            .setMessage("$msg\n\n当前已锁定写入以保护原始损坏文件。您可以先仅阅读、归档新建空白批注，或回书架点击本书卡片「⋮ → 从备份恢复本书批注」：")
            .setNegativeButton("暂仅阅读", null)
            .setPositiveButton("归档并新建空白批注") { _, _ ->
                resetCorruptAnnotations()
            }
            .show()
    }

    private fun resetCorruptAnnotations() {
        uiScope.launch {
            try {
                val fresh = withContext(app.serialIoDispatcher) {
                    repository.archiveCorruptAndResetAnnotations(bookId)
                }
                if (isFinishing || isDestroyed) return@launch
                currentAnnotations = fresh
                isAnnotationsReadOnly = false
                setMarkupControlsEnabled(isAnnotatorReady)
                refreshNotesList()
                sendJsCommand("loadStateJson", JSONObject().put("json", fresh.toJson().toString()))
                toast("已将异常文件归档备份，并恢复正常批注写入")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("重置失败：${e.message}")
            }
        }
    }

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isCapturingImage -> cancelActiveCapture()
                    isFullscreen -> setFullscreen(false)
                    isProgPopOpen || isTocOpen -> sendJsCommand("closeOverlays")
                    isNotesOpen -> setNotesDrawerOpen(false)
                    else -> requestExitWithFlush()
                }
            }
        })
    }

    private fun destroyWebViewSafely() {
        sessionToken = ""
        isAnnotatorReady = false
        isTocOpen = false
        isProgPopOpen = false
        activeReplyProxy = null
        pendingActionCallbacks.clear()
        val wv = webView ?: return
        webView = null
        wv.passthroughOverlayActive = false
        wv.finishActiveActionMode()
        wv.cancelNativeStylusSession()
        wv.selectionActionListener = null
        wv.nativeStylusListener = null
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            runCatching { WebViewCompat.removeWebMessageListener(wv, WEB_MESSAGE_OBJECT) }
        }
        wv.stopLoading()
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv.removeAllViews()
        wv.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndLoadWebView() {
        destroyWebViewSafely()
        val token = UUID.randomUUID().toString().replace("-", "")
        sessionToken = token
        setMarkupControlsEnabled(false)

        val wv = ZhizhiWebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        binding.webViewContainer.removeAllViews()
        binding.webViewContainer.addView(wv)
        webView = wv

        val bookDomain = BookAssetPathHandler.bookDomain(bookId)
        val bookOrigin = BookAssetPathHandler.bookOrigin(bookId)
        val supportsDocStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

        val pathHandler = BookAssetPathHandler(
            context = applicationContext,
            repository = repository,
            allowedBookId = bookId,
            sessionToken = token,
            injectScriptTagFallback = !supportsDocStart,
            themePacks = themePacks,
            activeThemeIdProvider = { activeThemePackId }
        )
        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain(bookDomain)
            .addPathHandler("/", pathHandler)
            .build()

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            setSupportMultipleWindows(false)
            useWideViewPort = true
            loadWithOverviewMode = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            textZoom = 100
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                request.deny()
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback
            ) {
                callback.invoke(origin, false, false)
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean = false
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                wv,
                WEB_MESSAGE_OBJECT,
                setOf(bookOrigin)
            ) { _, message, sourceOrigin, isMainFrame, replyProxy ->
                if (!isMainFrame || sourceOrigin.toString() != bookOrigin) {
                    return@addWebMessageListener
                }
                handleWebMessage(token, message.data ?: return@addWebMessageListener, replyProxy)
            }
        } else {
            toast("当前系统 WebView 版本过低，请更新 Android System WebView")
        }

        if (supportsDocStart) {
            val wrappedJs = BookAssetPathHandler.buildWrappedAnnotatorJs(applicationContext, bookId, token)
            if (wrappedJs != null) {
                WebViewCompat.addDocumentStartJavaScript(wv, wrappedJs, setOf(bookOrigin))
            }
        }

        wv.nativeStylusListener = object : ZhizhiWebView.NativeStylusListener {
            override fun onStylusDown(nx: Float, ny: Float, eventTimeMs: Long, eraserOverride: Boolean) {
                if (!isAnnotatorReady || isRestoring || isExiting || isCapturingImage) return
                sendJsCommand(
                    "nativeStylusDown",
                    JSONObject()
                        .put("nx", nx.toDouble())
                        .put("ny", ny.toDouble())
                        .put("ts", eventTimeMs)
                        .put("eraserOverride", eraserOverride)
                )
            }

            override fun onStylusMoveBatch(points: FloatArray, timesMs: LongArray) {
                if (!isAnnotatorReady || isRestoring || isExiting || isCapturingImage || points.size < 2) return
                val arr = JSONArray()
                for (v in points) arr.put(v.toDouble())
                val tArr = JSONArray()
                for (t in timesMs) tArr.put(t)
                sendJsCommand("nativeStylusMoveBatch", JSONObject().put("points", arr).put("times", tArr))
            }

            override fun onStylusUp(nx: Float, ny: Float, eventTimeMs: Long) {
                if (!isAnnotatorReady) return
                sendJsCommand(
                    "nativeStylusUp",
                    JSONObject()
                        .put("nx", nx.toDouble())
                        .put("ny", ny.toDouble())
                        .put("ts", eventTimeMs)
                )
            }

            override fun onStylusCancel() {
                sendJsCommand("nativeStylusCancel")
            }
        }

        wv.selectionActionListener = object : ZhizhiWebView.SelectionActionListener {
            override fun onHighlightSelection(style: String, color: String, finishMode: () -> Unit) {
                if (!isAnnotatorReady || isAnnotationsReadOnly || isRestoring || isExiting) {
                    finishMode()
                    if (isAnnotationsReadOnly) toast("当前处于只读保护状态，无法写入批注")
                    return
                }
                sendJsCommandWithResult(
                    cmd = "highlightSelection",
                    payload = JSONObject()
                        .put("style", style)
                        .put("color", color)
                        .put("openNoteAfter", false),
                    onResult = { finishMode() }
                )
            }

            override fun onAnnotateSelection(finishMode: () -> Unit) {
                if (!isAnnotatorReady || isAnnotationsReadOnly || isRestoring || isExiting) {
                    finishMode()
                    if (isAnnotationsReadOnly) toast("当前处于只读保护状态，无法写入批注")
                    return
                }
                sendJsCommandWithResult(
                    cmd = "highlightSelection",
                    payload = JSONObject()
                        .put("style", "highlight")
                        .put("color", hlColor)
                        .put("openNoteAfter", true),
                    onResult = { finishMode() }
                )
            }

            override fun onCopySelection(finishMode: () -> Unit) {
                if (!isAnnotatorReady || activeReplyProxy == null) {
                    finishMode()
                    return
                }
                sendJsCommandWithResult(
                    cmd = "copySelection",
                    payload = JSONObject(),
                    onResult = { res ->
                        val text = res.optString("text", "")
                        if (text.isNotBlank()) {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("zhizhi", text))
                            toast("已复制选中文本")
                        }
                        finishMode()
                    }
                )
            }
        }

        wv.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse {
                val url = request.url
                if (url.scheme == "https" && url.host == bookDomain) {
                    assetLoader.shouldInterceptRequest(url)?.let { return it }
                }
                return offlineBlockedResponse()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url
                if (uri.scheme == "https" &&
                    uri.host == bookDomain &&
                    uri.path == "/books/$bookId/index.html"
                ) {
                    return false
                }
                if (request.isForMainFrame) {
                    toast("当前为纯离线阅读器，已拦截外部链接跳转")
                }
                return true
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                if (view !== webView) return true
                cancelActiveCapture()
                destroyWebViewSafely()
                if (isExiting) {
                    awaitSerialIoAndFinish()
                    return true
                }
                if (!isFinishing && !isDestroyed) {
                    AlertDialog.Builder(this@ReaderActivity)
                        .setTitle("阅读页面渲染进程已中断")
                        .setMessage("系统因内存回收或异常释放了渲染进程，您的已保存批注不会丢失。是否重新加载本页？")
                        .setCancelable(false)
                        .setNegativeButton("返回书架") { _, _ -> finish() }
                        .setPositiveButton("重新加载") { _, _ -> loadBookAsyncAndStart() }
                        .show()
                }
                return true
            }
        }

        wv.loadUrl(BookAssetPathHandler.bookUrl(bookId))
    }

    private fun handleWebMessage(
        expectedToken: String,
        rawJson: String,
        replyProxy: JavaScriptReplyProxy
    ) {
        if (expectedToken != sessionToken || isDestroyed) return
        val msg = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        if (msg.optString("token", "") != expectedToken) return

        activeReplyProxy = replyProxy

        when (msg.optString("type", "")) {
            "ready" -> {
                if (isFinishing) return
                isAnnotatorReady = true
                if (isAnnotationsReadOnly) currentMode = "browse"
                setMarkupControlsEnabled(!isAnnotationsReadOnly && !isExiting)
                sendJsCommand("loadStateJson", JSONObject().put("json", currentAnnotations.toJson().toString()))
                refreshToolBarState()
                pushToolStateToJs()
                val effectiveTheme = if (isDarkChrome) "dark" else "light"
                sendJsCommand("applyThemeFromNative", JSONObject().put("theme", effectiveTheme))
                val lastLoc = bookMeta?.lastUnitId.orEmpty()
                sendJsCommand("restorePositionAndEnableProgress", JSONObject().put("lastLocation", lastLoc))
            }

            "layoutMetrics" -> {
                val topCssPx = msg.optDouble("topGuardCssPx", 0.0).toFloat().coerceIn(0f, 120f)
                webView?.topPassthroughGuardPx = topCssPx * resources.displayMetrics.density
            }

            "actionResult" -> {
                val reqId = msg.optString("reqId", "")
                if (reqId.isNotBlank()) {
                    pendingActionCallbacks.remove(reqId)?.invoke(msg)
                }
            }

            "flushComplete" -> {
                if (isExiting) awaitSerialIoAndFinish()
            }

            "flushFailed" -> {
                if (isExiting) {
                    handleExitFlushFailure("批注写入发生冲突或异常，已保留您当前的编辑内容。")
                }
            }

            "saveAnnotations" -> {
                if (isAnnotationsReadOnly || isRestoring) return
                val payload = msg.optString("json", "")
                if (payload.isEmpty()) return
                val baseRev = msg.optLong("baseRevision", -1L)
                if (baseRev < 0L) return
                val capturedBookId = bookId
                val capturedGen = bookGeneration
                val capturedToken = expectedToken

                app.appIoScope.launch {
                    try {
                        val parsed = BookAnnotations.fromJsonStrict(JSONObject(payload), capturedBookId)
                        val result = repository.saveAnnotations(
                            bookId = capturedBookId,
                            annotations = parsed,
                            expectedGeneration = capturedGen,
                            expectedBaseRevision = baseRev
                        )
                        if (result.accepted) {
                            val committed = parsed.copy(revision = result.committedRevision)
                            withContext(Dispatchers.Main) {
                                if (!isFinishing && !isDestroyed && sessionToken == capturedToken) {
                                    currentAnnotations = committed
                                    refreshNotesList()
                                    sendJsCommand("ackSave", JSONObject().put("revision", result.committedRevision))
                                }
                            }
                        } else {
                            val latest = runCatching { repository.loadAnnotationsStrict(capturedBookId) }.getOrNull()
                            withContext(Dispatchers.Main) {
                                if (!isFinishing && !isDestroyed && sessionToken == capturedToken) {
                                    if (latest != null) {
                                        currentAnnotations = latest
                                        refreshNotesList()
                                        sendJsCommand(
                                            "onSaveRejected",
                                            JSONObject()
                                                .put("json", latest.toJson().toString())
                                                .put("diskRevision", latest.revision)
                                        )
                                    } else {
                                        sendJsCommand(
                                            "onSaveRejected",
                                            JSONObject().put("diskRevision", result.committedRevision)
                                        )
                                    }
                                    if (!isExiting) toast("检测到批注已在别处更新，已同步最新状态")
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val latest = runCatching { repository.loadAnnotationsStrict(capturedBookId) }.getOrNull()
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed && sessionToken == capturedToken) {
                                if (latest != null) {
                                    currentAnnotations = latest
                                    refreshNotesList()
                                    sendJsCommand(
                                        "onSaveRejected",
                                        JSONObject()
                                            .put("json", latest.toJson().toString())
                                            .put("diskRevision", latest.revision)
                                    )
                                } else {
                                    sendJsCommand("onSaveRejected", JSONObject())
                                }
                                if (!isExiting) toast("批注保存失败（已回退）：${e.message}")
                            }
                        }
                    }
                }
            }

            "unresolvedSync" -> {
                if (isFinishing) return
                val arr = msg.optJSONArray("unresolvedIds") ?: return
                val unresolvedSet = HashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotBlank() }?.let { unresolvedSet.add(it) }
                }
                currentAnnotations = currentAnnotations.copy(
                    highlights = currentAnnotations.highlights.map { it.copy(unresolved = it.id in unresolvedSet) }
                )
                refreshNotesList()
            }

            "limitWarning" -> {
                val warn = msg.optString("message", "")
                if (warn.isNotBlank()) toast(warn)
            }

            "requestNoteEditor" -> {
                if (isFinishing || isRestoring || isExiting) return
                val id = msg.optString("id", "")
                val exact = msg.optString("exact", "")
                val note = msg.optString("note", "")
                if (id.isNotBlank()) showNoteEditorDialog(id, exact, note)
            }

            "editableFocused" -> {
                webView?.isEditableInputFocused = msg.optBoolean("focused", false)
            }

            "themeChanged" -> {
                if (isFinishing) return
                val dark = msg.optString("theme", "light") == "dark"
                if (dark != isDarkChrome) {
                    applyNativeChromeTheme(dark)
                }
            }

            "undoState" -> {
                if (isFinishing) return
                canUndo = msg.optBoolean("canUndo", false)
                refreshToolBarState()
            }

            "fadeState" -> {
                if (isFinishing) return
                hasActiveFadeTrails = msg.optBoolean("active", false)
                refreshToolBarState()
            }

            "overlayState" -> {
                if (isFinishing) return
                isTocOpen = msg.optBoolean("tocOpen", false)
                isProgPopOpen = msg.optBoolean("progPopOpen", false)
                updateWebViewOverlayPassthrough()
                refreshPageUiButtons()
            }

            "pageUiState" -> {
                if (isFinishing) return
                hasToc = msg.optBoolean("hasToc", false)
                hasProgPop = msg.optBoolean("hasProgPop", false)
                hasRecite = msg.optBoolean("hasRecite", false)
                isReciteActive = msg.optBoolean("reciteActive", false)
                hasExamEn = msg.optBoolean("hasExamEn", false)
                isExamEnActive = msg.optBoolean("examEnActive", false)
                hasVocab = msg.optBoolean("hasVocab", false)
                isVocabOnlyActive = msg.optBoolean("vocabOnlyActive", false)
                vocabCount = msg.optInt("vocabCount", 0).coerceAtLeast(0)
                hasFontSize = msg.optBoolean("hasFontSize", false)
                currentFontStep = msg.optInt("fontStep", 0).coerceIn(-2, 4)
                settingsFontLabelView?.text = formatFontStepLabel(currentFontStep)
                refreshPageUiButtons()
            }

            "progressChanged" -> {
                if (isCapturingImage) return
                val pct = msg.optInt("percent", 0).coerceIn(0, 100)
                val readCnt = msg.optInt("readCount", 0).coerceAtLeast(0)
                val totalCnt = msg.optInt("totalCount", 0).coerceAtLeast(0)
                val activeUid = msg.optString("activeUid", "")
                val activeTitle = msg.optString("activeTitle", "")
                val capturedBookId = bookId
                val capturedGen = bookGeneration

                app.appIoScope.launch {
                    runCatching {
                        repository.updateReadingProgress(
                            bookId = capturedBookId,
                            progressPercent = pct,
                            readUnitCount = readCnt,
                            totalUnitCount = totalCnt,
                            lastUnitId = activeUid,
                            lastUnitTitle = activeTitle,
                            expectedGeneration = capturedGen
                        )
                    }
                }
                if (!isFinishing) {
                    currentProgressPct = pct
                    currentReadUnits = readCnt
                    currentTotalUnits = totalCnt
                    renderProgressChip()

                    val baseTitle = bookMeta?.title.orEmpty()
                    binding.tvReaderTitle.text = if (activeTitle.isNotBlank()) activeTitle else baseTitle
                }
            }
        }
    }

    private fun updateWebViewOverlayPassthrough() {
        val overlayActive = isTocOpen || isProgPopOpen
        webView?.passthroughOverlayActive = overlayActive
        if (overlayActive) {
            webView?.cancelNativeStylusSession()
        }
    }

    private fun formatFontStepLabel(step: Int): String = when {
        step == 0 -> "标准"
        step > 0 -> "大 +$step"
        else -> "小 $step"
    }

    private fun renderProgressChip() {
        binding.tvReadProgressChip.text = if (currentTotalUnits > 0) {
            "$currentReadUnits/$currentTotalUnits · $currentProgressPct%"
        } else {
            "$currentProgressPct%"
        }
    }

    private fun sendJsCommand(cmd: String, payload: JSONObject = JSONObject()) {
        val proxy = activeReplyProxy ?: return
        val tok = sessionToken
        if (tok.isBlank()) return
        val msg = JSONObject(payload.toString()).apply {
            put("token", tok)
            put("cmd", cmd)
        }
        runCatching { proxy.postMessage(msg.toString()) }
    }

    private fun sendJsCommandWithResult(
        cmd: String,
        payload: JSONObject,
        timeoutMs: Long = 2_000L,
        onResult: (JSONObject) -> Unit
    ) {
        val reqId = UUID.randomUUID().toString()
        pendingActionCallbacks[reqId] = onResult
        val body = JSONObject(payload.toString()).put("reqId", reqId)
        sendJsCommand(cmd, body)
        uiScope.launch {
            delay(timeoutMs)
            pendingActionCallbacks.remove(reqId)?.invoke(JSONObject())
        }
    }

    private suspend fun sendJsCommandAwait(
        cmd: String,
        payload: JSONObject = JSONObject(),
        timeoutMs: Long = 2_500L
    ): JSONObject = suspendCancellableCoroutine { cont ->
        if (!isAnnotatorReady || activeReplyProxy == null) {
            if (cont.isActive) cont.resume(JSONObject())
            return@suspendCancellableCoroutine
        }
        val reqId = UUID.randomUUID().toString()
        pendingActionCallbacks[reqId] = { res ->
            if (cont.isActive) cont.resume(res)
        }
        cont.invokeOnCancellation { pendingActionCallbacks.remove(reqId) }
        val body = JSONObject(payload.toString()).put("reqId", reqId)
        sendJsCommand(cmd, body)
        uiScope.launch {
            delay(timeoutMs)
            pendingActionCallbacks.remove(reqId)?.let { cb -> cb(JSONObject()) }
        }
    }

    private fun setMarkupControlsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1.0f else 0.45f
        for (v in listOf(
            binding.btnToolHighlight,
            binding.btnToolPencil,
            binding.btnToolEraser,
            binding.swatchColorRed,
            binding.swatchColorYellow,
            binding.swatchColorGreen,
            binding.swatchColorBlue,
            binding.btnPersistToggle
        )) {
            v.isEnabled = enabled
            v.alpha = alpha
        }
    }

    private fun setupTopBar() {
        binding.btnBackShelf.setOnClickListener { requestExitWithFlush() }

        binding.btnToc.setOnClickListener {
            if (!isAnnotatorReady || isExiting || isCapturingImage) return@setOnClickListener
            if (isNotesOpen) setNotesDrawerOpen(false)
            sendJsCommand("toggleToc")
        }

        binding.tvReaderTitle.setOnClickListener {
            if (!isAnnotatorReady || isExiting || isCapturingImage) return@setOnClickListener
            sendJsCommand("scrollToCover")
        }

        binding.tvReadProgressChip.setOnClickListener {
            if (!isAnnotatorReady || isExiting || isCapturingImage) return@setOnClickListener
            if (isNotesOpen) setNotesDrawerOpen(false)
            when {
                hasProgPop -> {
                    val chipLoc = IntArray(2)
                    val containerLoc = IntArray(2)
                    binding.tvReadProgressChip.getLocationOnScreen(chipLoc)
                    binding.webViewContainer.getLocationOnScreen(containerLoc)
                    val containerRight = containerLoc[0] + binding.webViewContainer.width
                    val chipRight = chipLoc[0] + binding.tvReadProgressChip.width
                    val rightCssPx = ((containerRight - chipRight) / resources.displayMetrics.density)
                        .toDouble()
                        .coerceAtLeast(12.0)
                    sendJsCommand("toggleProgPop", JSONObject().put("rightCssPx", rightCssPx))
                }
                hasToc -> sendJsCommand("toggleToc")
                else -> sendJsCommand("scrollToCover")
            }
        }

        binding.btnVocabOnly.setOnClickListener {
            if (!isAnnotatorReady || isExiting || isCapturingImage) return@setOnClickListener
            sendJsCommand("toggleVocabOnly")
        }

        binding.btnExamEn.setOnClickListener {
            if (!isAnnotatorReady || isExiting || isCapturingImage) return@setOnClickListener
            sendJsCommand("toggleExamEn")
        }

        binding.btnRecite.setOnClickListener {
            if (!isAnnotatorReady || isExiting || isCapturingImage) return@setOnClickListener
            sendJsCommand("toggleRecite")
        }

        // Clicking an inactive tool activates it; clicking the already-active tool toggles to pure browse mode.
        binding.btnToolHighlight.setOnClickListener { toggleOrSelectTool("highlight") }
        binding.btnToolPencil.setOnClickListener { toggleOrSelectTool("draw") }
        binding.btnToolEraser.setOnClickListener { toggleOrSelectTool("eraser") }

        // Permanent 4 color swatches: NEVER hidden on eraser; tapping a color while on eraser/browse switches straight back to active pen!
        binding.swatchColorRed.setOnClickListener { pickUnifiedColor(ink = "red", hl = "pink") }
        binding.swatchColorYellow.setOnClickListener { pickUnifiedColor(ink = "yellow", hl = "yellow") }
        binding.swatchColorGreen.setOnClickListener { pickUnifiedColor(ink = "green", hl = "green") }
        binding.swatchColorBlue.setOnClickListener { pickUnifiedColor(ink = "blue", hl = "blue") }

        binding.btnUndo.setOnClickListener {
            performContextualUndo()
        }

        // Compact single-pill persistence toggle: 不消失 (default keep) <-> 渐隐 (fade)
        binding.btnPersistToggle.setOnClickListener {
            if (!isAnnotatorReady || isAnnotationsReadOnly || isExiting) return@setOnClickListener
            markupFadeMode = !markupFadeMode
            prefs.markupFadeMode = markupFadeMode
            refreshToolBarState()
            pushToolStateToJs()
            toast(
                if (markupFadeMode) "已切换：涂画后自动消失（约 2.5 秒渐隐）"
                else "已切换：涂画后不消失（留痕保存）"
            )
        }

        // 1-tap Light / Dark paper theme toggle (hand-drawn sun/moon icon)
        binding.btnThemeToggle.setOnClickListener {
            if (isExiting || isCapturingImage) return@setOnClickListener
            val nextDark = !isDarkChrome
            prefs.themeMode = if (nextDark) "dark" else "light"
            prefs.applyNightMode()
            applyNativeChromeTheme(nextDark)
            sendJsCommand("applyThemeFromNative", JSONObject().put("theme", if (nextDark) "dark" else "light"))
            toast(if (nextDark) "已切换：暖墨深色" else "已切换：暖米浅色")
        }

        binding.btnReaderSettings.setOnClickListener { showReaderSettingsDialog() }
        binding.btnExitFullscreen.setOnClickListener { setFullscreen(false) }
    }

    private fun performContextualUndo() {
        if (!isAnnotatorReady || isAnnotationsReadOnly || isRestoring || isExiting || isCapturingImage) return
        webView?.cancelNativeStylusSession()
        if (markupFadeMode) {
            // In fade mode, Undo ONLY removes active fade trails and NEVER deletes saved persistent marks!
            if (hasActiveFadeTrails) {
                sendJsCommand("undoLastFadeTrail")
            }
        } else {
            if (hasActiveFadeTrails) {
                sendJsCommand("undoLastFadeTrail")
            } else if (canUndo) {
                sendJsCommand("undo")
            }
        }
    }

    private fun toggleOrSelectTool(targetMode: String) {
        if (!isAnnotatorReady || isAnnotationsReadOnly || isRestoring || isExiting) return
        if (currentMode == targetMode) {
            selectMode("browse")
        } else {
            if (targetMode == "draw" || targetMode == "highlight") {
                lastPenTool = targetMode
            }
            selectMode(targetMode)
        }
    }

    private fun pickUnifiedColor(ink: String, hl: String) {
        if (!isAnnotatorReady || isAnnotationsReadOnly || isRestoring || isExiting) return
        // If user taps a color while on Eraser or Browse, seamlessly return to the last active pen!
        if (currentMode == "eraser" || currentMode == "browse") {
            currentMode = lastPenTool
        }
        if (currentMode == "highlight") {
            hlColor = hl
            prefs.highlightColor = hl
        } else {
            inkColor = ink
            prefs.inkColor = ink
        }
        refreshToolBarState()
        pushToolStateToJs()
    }

    private fun selectMode(mode: String) {
        if (mode != "browse" && (!isAnnotatorReady || isAnnotationsReadOnly || isRestoring || isExiting)) return
        if (mode == "draw" || mode == "highlight") lastPenTool = mode
        currentMode = mode
        refreshToolBarState()
        pushToolStateToJs()
    }

    /* ---------- Compact Warm-Paper Reader & Writing Settings Dialog (U-06b) ---------- */
    private fun showReaderSettingsDialog() {
        if (isFinishing || isDestroyed) return
        activeSettingsDialog?.let { if (it.isShowing) runCatching { it.dismiss() } }

        val bgCol = Color.parseColor(if (isDarkChrome) "#24211D" else "#FDFBF6")
        val lineCol = Color.parseColor(if (isDarkChrome) "#3B352D" else "#E6DDD0")
        val txtStrong = Color.parseColor(if (isDarkChrome) "#F5EFE4" else "#231D17")
        val txtMuted = Color.parseColor(if (isDarkChrome) "#B3A99B" else "#6C6052")
        val segBg = Color.parseColor(if (isDarkChrome) "#1A1815" else "#EFE8D9")
        val activeBg = Color.parseColor(if (isDarkChrome) "#4E7845" else "#3E6336")
        val activeTxt = Color.parseColor("#FDFBF6")

        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgCol)
            val p = dp(18f).toInt()
            setPadding(p, dp(16f).toInt(), p, dp(14f).toInt())
        }
        scroll.addView(root)

        val titleTv = TextView(this).apply {
            text = "阅读与书写设置"
            textSize = 16.5f
            typeface = android.graphics.Typeface.SERIF
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(txtStrong)
            setPadding(0, 0, 0, dp(10f).toInt())
        }
        root.addView(titleTv)

        fun addDivider() {
            root.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1f).toInt().coerceAtLeast(1)
                )
                setBackgroundColor(lineCol)
            })
        }

        fun addSegmentRow(
            label: String,
            options: List<Pair<String, Boolean>>,
            onSelect: (Int) -> Unit
        ) {
            addDivider()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10f).toInt(), 0, dp(10f).toInt())
            }
            val lbl = TextView(this).apply {
                text = label
                textSize = 13.5f
                setTextColor(txtStrong)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val seg = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8f)
                    setColor(segBg)
                }
                val pad = dp(2.5f).toInt()
                setPadding(pad, pad, pad, pad)
            }
            val btns = ArrayList<TextView>(options.size)
            fun styleButtons(activeIdx: Int) {
                for (i in btns.indices) {
                    val b = btns[i]
                    val on = i == activeIdx
                    if (on) {
                        b.background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(6f)
                            setColor(activeBg)
                        }
                        b.setTextColor(activeTxt)
                    } else {
                        b.background = null
                        b.setTextColor(txtMuted)
                    }
                }
            }
            var curIdx = options.indexOfFirst { it.second }.coerceAtLeast(0)
            options.forEachIndexed { idx, (optText, _) ->
                val btn = TextView(this).apply {
                    text = optText
                    textSize = 12f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
                    setOnClickListener {
                        curIdx = idx
                        styleButtons(curIdx)
                        onSelect(idx)
                    }
                }
                btns.add(btn)
                seg.addView(btn)
            }
            styleButtons(curIdx)
            row.addView(lbl)
            row.addView(seg)
            root.addView(row)
        }

        fun addActionRow(label: String, actionText: String, accentColor: Int, onClick: () -> Unit) {
            addDivider()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(11f).toInt(), 0, dp(11f).toInt())
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 13.5f
                setTextColor(txtStrong)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(this).apply {
                text = actionText
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(accentColor)
            })
            root.addView(row)
        }

        // 0. Body Font Size (migrated from hidden HTML 2nd bar; updates live behind dialog!)
        if (hasFontSize) {
            addDivider()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10f).toInt(), 0, dp(10f).toInt())
            }
            val lbl = TextView(this).apply {
                text = "正文字号"
                textSize = 13.5f
                setTextColor(txtStrong)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val seg = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8f)
                    setColor(segBg)
                }
                val pad = dp(2.5f).toInt()
                setPadding(pad, pad, pad, pad)
            }
            fun makeStepBtn(txt: String, onTap: () -> Unit): TextView = TextView(this).apply {
                text = txt
                textSize = 12.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(txtStrong)
                gravity = Gravity.CENTER
                minWidth = dp(40f).toInt()
                setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
                setOnClickListener { onTap() }
            }
            val btnDown = makeStepBtn("A−") {
                sendJsCommand("stepFontSize", JSONObject().put("delta", -1))
            }
            val centerLbl = TextView(this).apply {
                text = formatFontStepLabel(currentFontStep)
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(activeTxt)
                gravity = Gravity.CENTER
                minWidth = dp(56f).toInt()
                setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6f)
                    setColor(activeBg)
                }
                setOnClickListener {
                    if (currentFontStep != 0) {
                        sendJsCommand("resetFontSize")
                        toast("已恢复标准字号")
                    }
                }
            }
            settingsFontLabelView = centerLbl
            val btnUp = makeStepBtn("A+") {
                sendJsCommand("stepFontSize", JSONObject().put("delta", 1))
            }
            seg.addView(btnDown)
            seg.addView(centerLbl)
            seg.addView(btnUp)
            row.addView(lbl)
            row.addView(seg)
            root.addView(row)
        }

        // 1. Stroke Width (moved into Settings as requested!)
        val wIdx = INK_WIDTHS.indexOfFirst { abs(it - inkWidth) < 0.25f }.let { if (it >= 0) it else 1 }
        addSegmentRow(
            label = "笔触粗细",
            options = listOf("细" to (wIdx == 0), "中" to (wIdx == 1), "粗" to (wIdx == 2))
        ) { idx ->
            inkWidth = INK_WIDTHS[idx]
            prefs.inkWidth = inkWidth
            pushToolStateToJs()
        }

        // 2. Stroke Smoothing (U-03)
        val sIdx = INK_SMOOTHS.indexOf(inkSmooth).let { if (it >= 0) it else 1 }
        addSegmentRow(
            label = "笔迹平滑",
            options = listOf("原笔迹" to (sIdx == 0), "轻度 1€" to (sIdx == 1), "强平滑" to (sIdx == 2))
        ) { idx ->
            inkSmooth = INK_SMOOTHS[idx]
            prefs.inkSmooth = inkSmooth
            pushToolStateToJs()
        }

        // 3. Palm Rejection / Touch Markup
        addSegmentRow(
            label = "笔手防误触",
            options = listOf("仅笔写" to !touchMarkup, "笔+手涂" to touchMarkup)
        ) { idx ->
            touchMarkup = (idx == 1)
            prefs.touchMarkupEnabled = touchMarkup
            pushToolStateToJs()
        }

        // 4. Independent Highlighter Modes: Keep (free/text) & Fade (free/text)
        addSegmentRow(
            label = "荧光笔（不消失）",
            options = listOf("自由" to (hlKeepInput == "free"), "选字" to (hlKeepInput != "free"))
        ) { idx ->
            hlKeepInput = if (idx == 0) "free" else "text"
            prefs.hlKeepInputMode = hlKeepInput
            pushToolStateToJs()
        }

        addSegmentRow(
            label = "荧光笔（渐隐）",
            options = listOf("自由" to (hlFadeInput == "free"), "选字" to (hlFadeInput == "text"))
        ) { idx ->
            hlFadeInput = if (idx == 0) "free" else "text"
            prefs.hlFadeInputMode = hlFadeInput
            pushToolStateToJs()
        }

        // 5. Text-Selection Highlighter Keep Style
        val hIdx = HL_STYLES.indexOf(hlStyle).let { if (it >= 0) it else 0 }
        addSegmentRow(
            label = "选字高亮样式",
            options = listOf("底色" to (hIdx == 0), "下划线" to (hIdx == 1), "改字色" to (hIdx == 2))
        ) { idx ->
            hlStyle = HL_STYLES[idx]
            prefs.highlightStyle = hlStyle
            pushToolStateToJs()
        }

        // 6. Paper Theme (Light / Dark / System)
        val tModes = listOf("system", "light", "dark")
        val tIdx = tModes.indexOf(prefs.themeMode).let { if (it >= 0) it else 0 }
        addSegmentRow(
            label = "纸面外观",
            options = listOf("跟随" to (tIdx == 0), "暖纸" to (tIdx == 1), "暖墨" to (tIdx == 2))
        ) { idx ->
            prefs.themeMode = tModes[idx]
            prefs.applyNightMode()
            val darkNow = resolveEffectiveDarkState()
            applyNativeChromeTheme(darkNow)
            sendJsCommand("applyThemeFromNative", JSONObject().put("theme", if (darkNow) "dark" else "light"))
            activeSettingsDialog?.dismiss()
        }

        val greenAccent = Color.parseColor(if (isDarkChrome) "#9BD489" else "#3E6336")
        val warnAccent = Color.parseColor(if (isDarkChrome) "#F09180" else "#A33120")

        // 7. Pluggable Theme Pack (Live Zero-Reload Switch)
        addActionRow("主题美术包", "${themePacks.themeDisplayName(activeThemePackId)} →", greenAccent) {
            activeSettingsDialog?.dismiss()
            showReaderThemePackPickerDialog()
        }

        // 6. Export Annotated Image (replaces all legacy Markdown/JSON export work!)
        addActionRow("导出图片（连带全部勾画）", "选择导出范围 →", greenAccent) {
            activeSettingsDialog?.dismiss()
            showExportImageChooser()
        }

        // 7. Notes Notebook (read/jump/edit, zero Markdown export!)
        val noteCount = currentAnnotations.highlights.size
        addActionRow("批注笔记本", "查看 ($noteCount) →", greenAccent) {
            activeSettingsDialog?.dismiss()
            setNotesDrawerOpen(true)
        }

        // 8. Fullscreen Reading
        addActionRow("沉浸全屏阅读", if (isFullscreen) "退出全屏" else "进入全屏 →", txtMuted) {
            activeSettingsDialog?.dismiss()
            setFullscreen(!isFullscreen)
        }

        // 9. Maintenance & Stylus Diagnostics
        if (isAnnotationsReadOnly) {
            root.addView(
                TextView(this).apply {
                    text = "当前批注处于只读保护状态，已暂停清空操作；可回书架从备份恢复或重新建档。"
                    textSize = 12f
                    setTextColor(warnAccent)
                    setPadding(0, dp(8f).toInt(), 0, dp(8f).toInt())
                }
            )
        } else {
            addActionRow("清空本书手绘圈画", "清空", warnAccent) {
                activeSettingsDialog?.dismiss()
                confirmClearStrokes()
            }
            addActionRow("清空本书全部高亮与批注", "清空", warnAccent) {
                activeSettingsDialog?.dismiss()
                confirmClearAll()
            }
        }
        addActionRow("触控笔与侧键信号检测", "打开面板 →", txtMuted) {
            activeSettingsDialog?.dismiss()
            StylusDiagnosticDialog.show(this, isDarkChrome)
        }

        val dlg = AlertDialog.Builder(this)
            .setView(scroll)
            .setPositiveButton("完成", null)
            .create()
        dlg.setOnDismissListener {
            settingsFontLabelView = null
        }
        activeSettingsDialog = dlg
        dlg.show()
    }

    private fun showReaderThemePackPickerDialog() {
        if (isFinishing || isDestroyed) return
        val packs = themePacks.listThemes()
        val ids = ArrayList<String>(packs.size + 1)
        val labels = ArrayList<String>(packs.size + 1)
        for (p in packs) {
            ids.add(p.id)
            val tag = when {
                p.id == ThemePackRepository.DEFAULT_THEME_ID -> "（默认）"
                p.isBuiltIn -> "（内置）"
                else -> "（已导入）"
            }
            labels.add(if (p.description.isNotBlank()) "${p.name}$tag\n${p.description}" else "${p.name}$tag")
        }
        ids.add(ThemePackRepository.BOOK_DEFAULT_ID)
        labels.add("跟随书本默认\n不覆写，保持每本手册构建时自带的皮肤")

        val curIdx = ids.indexOf(activeThemePackId).let { if (it >= 0) it else 0 }
        AlertDialog.Builder(this)
            .setTitle("切换主题美术包（即时生效）")
            .setSingleChoiceItems(labels.toTypedArray(), curIdx) { dlg, which ->
                val chosen = ids[which]
                applyReaderThemePackLive(chosen)
                dlg.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyReaderThemePackLive(themeId: String) {
        val resolved = themePacks.resolveEffectiveThemeId(themeId)
        activeThemePackId = resolved
        prefs.themePackId = resolved
        applyReaderToolbarThemeIcons()
        val url = if (resolved == ThemePackRepository.BOOK_DEFAULT_ID) {
            ""
        } else {
            themeOverrideSeq++
            BookAssetPathHandler.themeOverrideUrl(bookId, resolved, themeOverrideSeq)
        }
        sendJsCommand("setThemeOverrideUrl", JSONObject().put("url", url))
        toast("已切换主题：${themePacks.themeDisplayName(resolved)}")
    }

    private fun applyReaderToolbarThemeIcons() {
        fun bindIcon(iv: android.widget.ImageView, slot: String, fallbackRes: Int) {
            val bmp = themePacks.loadAppIconBitmap(activeThemePackId, slot)
            if (bmp != null && !bmp.isRecycled) iv.setImageBitmap(bmp)
            else iv.setImageResource(fallbackRes)
        }
        bindIcon(binding.btnToc, "toc", R.drawable.ic_zz_toc)
        bindIcon(binding.btnToolHighlight, "highlighter", R.drawable.ic_zz_highlighter)
        bindIcon(binding.btnToolPencil, "pencil", R.drawable.ic_zz_pencil)
        bindIcon(binding.btnToolEraser, "eraser", R.drawable.ic_zz_eraser)
        bindIcon(binding.btnUndo, "undo", R.drawable.ic_zz_undo)
        bindIcon(binding.btnThemeToggle, "theme", R.drawable.ic_zz_theme)
        bindIcon(binding.btnReaderSettings, "gear", R.drawable.ic_zz_gear)
    }

    /* ---------- Annotated Image Export (Viewport PNG or Active Section Long PNG) ---------- */
    private fun showExportImageChooser() {
        if (isFinishing || isDestroyed) return
        if (isCapturingImage || captureJob?.isActive == true) {
            toast("正在导出图片，请稍候…")
            return
        }
        if (!isAnnotatorReady || webView == null) {
            toast("页面仍在加载中，请稍后再试")
            return
        }
        val items = arrayOf(
            "导出当前画面（含高亮与手写勾画）— 高清整屏 PNG",
            "导出当前小节长图（含高亮与手写勾画）— 自动拼合本节（上限 8 屏）"
        )
        AlertDialog.Builder(this)
            .setTitle("导出带勾画图片")
            .setItems(items) { _, which ->
                startAnnotatedImageExport(longSection = (which == 1))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun cancelActiveCapture() {
        // Advance token and cancel running job; keep isCapturingImage asserted until the job's NonCancellable
        // finally block finishes restoring scroll/chrome so a new export can never race with an old one.
        activeCaptureToken++
        val job = captureJob
        if (job != null && job.isActive) {
            job.cancel()
        } else if (isCapturingImage) {
            isCapturingImage = false
            captureJob = null
            sendJsCommand("restoreCapture", JSONObject())
        }
    }

    private suspend fun awaitWebViewVisualState(wv: WebView) {
        withTimeoutOrNull(600L) {
            suspendCancellableCoroutine<Unit> { cont ->
                val reqId = VISUAL_STATE_REQ_SEQ.incrementAndGet()
                try {
                    wv.postVisualStateCallback(
                        reqId,
                        object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                if (cont.isActive) cont.resume(Unit)
                            }
                        }
                    )
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
        // Give hardware compositor one brief vsync settle before PixelCopy reads the surface
        delay(40L)
    }

    private fun startAnnotatedImageExport(longSection: Boolean) {
        if (isCapturingImage || captureJob?.isActive == true || isExiting || isFinishing || isDestroyed) {
            if (isCapturingImage || captureJob?.isActive == true) {
                toast("上一次导出正在收尾，请稍候再试")
            }
            return
        }
        val wv = webView
        val wvContainer = binding.webViewContainer
        if (wv == null || wvContainer.width <= 0 || wvContainer.height <= 0) {
            toast("阅读区域尺寸异常，无法导出图片")
            return
        }

        // Close overlay notes drawer and in-page TOC/popover first so nothing covers the page in PixelCopy!
        if (isNotesOpen) {
            setNotesDrawerOpen(false)
        }
        if (isTocOpen || isProgPopOpen) {
            sendJsCommand("closeOverlays")
        }

        val token = ++activeCaptureToken
        isCapturingImage = true
        wv.cancelNativeStylusSession()
        toast(if (longSection) "正在合成带勾画长图，请保持屏幕静止…" else "正在导出当前画面…")

        captureJob = uiScope.launch {
            var initialScrollY = -1.0
            var didPrepare = false
            val expectedContainerW = wvContainer.width
            val expectedContainerH = wvContainer.height
            var finalBmp: Bitmap? = null
            try {
                // Wait for chooser dialog / drawer dismissal animation so it never ghosts onto PixelCopy
                delay(240L)
                ensureActive()
                if (isFinishing || isDestroyed || token != activeCaptureToken) return@launch
                check(wvContainer.width == expectedContainerW && wvContainer.height == expectedContainerH) {
                    "导出期间窗口尺寸已变化，请重试"
                }

                val prep = sendJsCommandAwait(
                    "prepareCapture",
                    JSONObject().put("hideStickyChrome", longSection)
                )
                ensureActive()
                check(prep.optBoolean("ok", false)) { "页面采集准备超时，请重试" }
                didPrepare = true
                initialScrollY = prep.optDouble("scrollY", 0.0)
                val activeTitle = prep.optString("activeTitle", "")

                var truncated = false
                finalBmp = if (!longSection) {
                    awaitWebViewVisualState(wv)
                    ensureActive()
                    check(wvContainer.width == expectedContainerW && wvContainer.height == expectedContainerH) {
                        "导出期间窗口尺寸已变化，请重试"
                    }
                    AnnotatedImageExporter.captureViewPixelCopy(window, wvContainer)
                } else {
                    val vpW = prep.optDouble("viewportWidth", 1280.0).coerceAtLeast(100.0)
                    val vpH = prep.optDouble("viewportHeight", 800.0).coerceAtLeast(100.0)
                    val unitTop = prep.optDouble("unitTop", initialScrollY).coerceAtLeast(0.0)
                    val unitH = prep.optDouble("unitHeight", vpH).coerceAtLeast(1.0)
                    val docH = prep.optDouble("scrollHeight", unitTop + unitH).coerceAtLeast(vpH)
                    val unitBottom = (unitTop + unitH).coerceAtMost(docH)
                    check(unitBottom > unitTop) { "当前小节高度异常，无法导出" }

                    val firstScrollRes = sendJsCommandAwait("scrollToForCapture", JSONObject().put("y", unitTop))
                    ensureActive()
                    check(firstScrollRes.optBoolean("ok", false)) { "长图滚动定位超时，请重试" }
                    val firstScroll = firstScrollRes.optDouble("scrollY", -1.0)
                    check(firstScroll >= 0.0) { "未能获取首屏滚动位置" }
                    awaitWebViewVisualState(wv)
                    ensureActive()
                    check(wvContainer.width == expectedContainerW && wvContainer.height == expectedContainerH) {
                        "导出期间窗口尺寸已变化，请重试"
                    }

                    val firstSlice = AnnotatedImageExporter.captureViewPixelCopy(window, wvContainer)
                    var outBmp: Bitmap? = null
                    var destY = 0
                    var filledDocY = unitTop
                    try {
                        val scale = firstSlice.width.toDouble() / vpW
                        val rawTargetPx = ((unitBottom - unitTop) * scale).roundToInt().coerceAtLeast(1)
                        val spec = AnnotatedImageExporter.computeLongCanvasSpec(
                            sliceWidthPx = firstSlice.width,
                            sliceHeightPx = firstSlice.height,
                            rawTargetHeightPx = rawTargetPx
                        )
                        if (spec.truncated) truncated = true

                        outBmp = Bitmap.createBitmap(spec.outWidthPx, spec.outHeightPx, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(outBmp)
                        canvas.drawColor(Color.parseColor(if (isDarkChrome) "#181715" else "#FAF7F2"))

                        val s1TopPx = ((filledDocY - firstScroll) * scale).roundToInt()
                        val s1BotPx = ((unitBottom - firstScroll) * scale).roundToInt()
                            .coerceAtMost(firstSlice.height)
                        val drawn1 = AnnotatedImageExporter.blitSlice(
                            canvas = canvas,
                            slice = firstSlice,
                            destY = destY,
                            srcTopPx = s1TopPx,
                            srcBottomPx = s1BotPx,
                            dstWidthPx = spec.outWidthPx,
                            maxDstRemainingPx = spec.outHeightPx - destY,
                            outputScale = spec.outputScale
                        )
                        destY += drawn1
                        filledDocY += (drawn1 / spec.outputScale) / scale
                        if (!firstSlice.isRecycled) firstSlice.recycle()

                        var sliceIdx = 1
                        while (destY < spec.outHeightPx && filledDocY < unitBottom - 2.0 && sliceIdx < AnnotatedImageExporter.MAX_SLICES) {
                            ensureActive()
                            val reqY = filledDocY.coerceAtMost((docH - vpH).coerceAtLeast(0.0))
                            val scrollRes = sendJsCommandAwait("scrollToForCapture", JSONObject().put("y", reqY))
                            ensureActive()
                            check(scrollRes.optBoolean("ok", false)) { "第 ${sliceIdx + 1} 屏滚动同步超时，已中止导出" }
                            val actualY = scrollRes.optDouble("scrollY", -1.0)
                            check(actualY >= 0.0) { "未能获取第 ${sliceIdx + 1} 屏滚动位置" }
                            awaitWebViewVisualState(wv)
                            ensureActive()
                            check(wvContainer.width == expectedContainerW && wvContainer.height == expectedContainerH) {
                                "导出期间窗口尺寸已变化，请重试"
                            }

                            val sliceBmp = AnnotatedImageExporter.captureViewPixelCopy(window, wvContainer)
                            try {
                                val srcTopPx = ((filledDocY - actualY) * scale).roundToInt()
                                val srcBotPx = ((unitBottom - actualY) * scale).roundToInt()
                                    .coerceAtMost(sliceBmp.height)
                                val drawn = AnnotatedImageExporter.blitSlice(
                                    canvas = canvas,
                                    slice = sliceBmp,
                                    destY = destY,
                                    srcTopPx = srcTopPx,
                                    srcBottomPx = srcBotPx,
                                    dstWidthPx = spec.outWidthPx,
                                    maxDstRemainingPx = spec.outHeightPx - destY,
                                    outputScale = spec.outputScale
                                )
                                if (drawn <= 0) break
                                destY += drawn
                                filledDocY += (drawn / spec.outputScale) / scale
                            } finally {
                                if (!sliceBmp.isRecycled) sliceBmp.recycle()
                            }
                            sliceIdx++
                        }

                        check(destY > 0) { "未能截取到有效画面内容，请重试" }
                        if (filledDocY < unitBottom - 16.0) truncated = true

                        val stitched = outBmp
                        outBmp = null
                        if (destY < stitched.height - 4) {
                            try {
                                Bitmap.createBitmap(stitched, 0, 0, stitched.width, destY)
                            } finally {
                                if (!stitched.isRecycled) stitched.recycle()
                            }
                        } else {
                            stitched
                        }
                    } catch (t: Throwable) {
                        if (!firstSlice.isRecycled) runCatching { firstSlice.recycle() }
                        if (outBmp != null && !outBmp.isRecycled) runCatching { outBmp.recycle() }
                        throw t
                    }
                }

                ensureActive()
                if (isFinishing || isDestroyed || token != activeCaptureToken) return@launch

                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(Date())
                val stem = safeFileStem(
                    if (activeTitle.isNotBlank()) "${bookMeta?.title.orEmpty()}_$activeTitle"
                    else bookMeta?.title ?: "知枝笔记"
                )
                val fileName = "${stem}_$stamp.png"

                val bmpToSave = finalBmp!!
                val saved = withContext(app.externalStageDispatcher) {
                    ensureActive()
                    AnnotatedImageExporter.saveBitmapAsPng(
                        context = applicationContext,
                        bitmap = bmpToSave,
                        fileName = fileName,
                        truncated = truncated
                    )
                }
                if (!bmpToSave.isRecycled) bmpToSave.recycle()
                finalBmp = null

                ensureActive()
                if (!isFinishing && !isDestroyed && token == activeCaptureToken) {
                    showImageExportSuccessDialog(saved)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed && token == activeCaptureToken) {
                    toast("导出图片失败：${e.message}")
                }
            } finally {
                if (finalBmp != null && !finalBmp.isRecycled) {
                    runCatching { finalBmp.recycle() }
                }
                val myJob = coroutineContext[Job]
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (didPrepare && !isDestroyed) {
                        sendJsCommand(
                            "restoreCapture",
                            if (initialScrollY >= 0.0) JSONObject().put("scrollY", initialScrollY) else JSONObject()
                        )
                    }
                    if (captureJob === myJob) {
                        isCapturingImage = false
                        captureJob = null
                    }
                }
            }
        }
    }

    private fun showImageExportSuccessDialog(saved: SavedImageResult) {
        if (isFinishing || isDestroyed) return
        val truncNote = if (saved.truncated) "\n（提示：本节内容极长，为避免内存溢出已按安全上限截取高清长图）" else ""
        val builder = AlertDialog.Builder(this)
            .setTitle("带勾画图片已生成")
            .setMessage(
                "已连带文字高亮与手绘勾画导出为高清 PNG：\n" +
                    "• 分辨率：${saved.widthPx} × ${saved.heightPx} px\n" +
                    "• 位置：${saved.locationLabel}$truncNote"
            )
            .setPositiveButton("分享图片") { _, _ ->
                shareExportedImage(saved.uri)
            }
            .setNegativeButton("完成", null)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !saved.stagedFilePath.isNullOrBlank()) {
            builder.setNeutralButton("另存到文件夹") { _, _ ->
                pendingSaveImagePath = saved.stagedFilePath
                savePngDocumentLauncher.launch(saved.fileName)
            }
        }
        builder.show()
    }

    private fun shareExportedImage(uri: Uri) {
        runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "分享知枝带勾画图片"))
        }.onFailure { err ->
            toast("无法打开系统分享：${err.message}")
        }
    }

    private fun copyStagedPngToDocumentUri(uri: Uri, stagedFile: File) {
        uiScope.launch {
            try {
                withContext(app.externalStageDispatcher) {
                    val stream = runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                        ?: contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("无法打开目标写入流")
                    stream.use { out ->
                        FileInputStream(stagedFile).use { input ->
                            input.copyTo(out, bufferSize = 32 * 1024)
                        }
                        out.flush()
                    }
                }
                toast("带勾画图片已保存")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                toast("保存图片失败：${e.message}")
            }
        }
    }

    private fun setupNotesDrawer() {
        notesAdapter = NotesDrawerAdapter(
            onJumpToNote = { ann ->
                if (ann.unresolved) {
                    toast("该批注所在原文在新版手册中已变动，未能自动定位")
                } else {
                    sendJsCommand("scrollToAnnotation", JSONObject().put("id", ann.id))
                }
            },
            onEditNote = { ann ->
                if (isAnnotationsReadOnly) toast("当前处于只读保护状态")
                else showNoteEditorDialog(ann.id, ann.exact, ann.note)
            },
            onDeleteNote = { ann ->
                if (isAnnotationsReadOnly) toast("当前处于只读保护状态")
                else sendJsCommand("deleteHighlight", JSONObject().put("id", ann.id))
            }
        )
        binding.rvNotes.layoutManager = LinearLayoutManager(this)
        binding.rvNotes.adapter = notesAdapter

        binding.btnCloseNotes.setOnClickListener { setNotesDrawerOpen(false) }
        binding.btnFilterAll.setOnClickListener { filterOnlyWithNotes = false; refreshNotesList() }
        binding.btnFilterHasNote.setOnClickListener { filterOnlyWithNotes = true; refreshNotesList() }
        binding.btnColorAll.setOnClickListener { filterColor = null; refreshNotesList() }
        binding.btnColorYellow.setOnClickListener { filterColor = if (filterColor == "yellow") null else "yellow"; refreshNotesList() }
        binding.btnColorGreen.setOnClickListener { filterColor = if (filterColor == "green") null else "green"; refreshNotesList() }
        binding.btnColorBlue.setOnClickListener { filterColor = if (filterColor == "blue") null else "blue"; refreshNotesList() }
        binding.btnColorPink.setOnClickListener { filterColor = if (filterColor == "pink") null else "pink"; refreshNotesList() }

        binding.etSearchNotes.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                notesQuery = s?.toString()?.trim().orEmpty()
                refreshNotesList()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun refreshToolBarState() {
        val greenActive = Color.parseColor(if (isDarkChrome) "#4E7845" else "#3E6336")
        val fadeActive = Color.parseColor(if (isDarkChrome) "#9C7338" else "#B87A2B")
        val onActive = Color.parseColor("#FDFBF6")
        val toolActiveBg = Color.parseColor(if (isDarkChrome) "#3B342B" else "#FDFBF6")

        fun styleToolIcon(view: View, active: Boolean) {
            if (active) {
                view.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(7f)
                    setColor(toolActiveBg)
                    setStroke(dp(1.6f).toInt(), greenActive)
                }
            } else {
                view.background = null
            }
        }

        styleToolIcon(binding.btnToolHighlight, currentMode == "highlight")
        styleToolIcon(binding.btnToolPencil, currentMode == "draw")
        styleToolIcon(binding.btnToolEraser, currentMode == "eraser")

        // Permanent 4 color swatches: ALWAYS visible! Active ring tracks current pen tool (or lastPenTool when on eraser).
        val effectiveTool = if (currentMode == "highlight" || currentMode == "draw") currentMode else lastPenTool
        val activeSlot = if (effectiveTool == "highlight") {
            when (hlColor) {
                "pink" -> "red"
                "yellow" -> "yellow"
                "green" -> "green"
                else -> "blue"
            }
        } else {
            inkColor
        }

        val borderNormal = Color.parseColor(if (isDarkChrome) "#62584B" else "#FDFBF6")
        val borderActive = Color.parseColor(if (isDarkChrome) "#F7F3EC" else "#4D3418")
        val swatchAlpha = if (currentMode == "eraser") 0.78f else 1.0f

        fun styleSwatch(v: View, hex: String, selected: Boolean) {
            v.visibility = View.VISIBLE
            v.alpha = swatchAlpha
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(hex))
                setStroke(dp(if (selected) 2.5f else 1.2f).toInt(), if (selected) borderActive else borderNormal)
            }
            v.scaleX = if (selected) 1.15f else 1.0f
            v.scaleY = if (selected) 1.15f else 1.0f
        }

        styleSwatch(binding.swatchColorRed, if (isDarkChrome) "#EE7566" else "#C43C2E", activeSlot == "red")
        styleSwatch(binding.swatchColorYellow, if (isDarkChrome) "#EBC352" else "#E5B832", activeSlot == "yellow")
        styleSwatch(binding.swatchColorGreen, if (isDarkChrome) "#78C7A0" else "#3E6336", activeSlot == "green")
        styleSwatch(binding.swatchColorBlue, if (isDarkChrome) "#8AB5D9" else "#294D6B", activeSlot == "blue")

        val undoAvailable = isAnnotatorReady && !isAnnotationsReadOnly &&
            (if (markupFadeMode) hasActiveFadeTrails else (canUndo || hasActiveFadeTrails))
        binding.btnUndo.alpha = if (undoAvailable) 1.0f else 0.40f
        binding.btnUndo.isEnabled = undoAvailable

        // Compact single-pill persistence toggle: 不消失 (default keep, green) <-> 渐隐 (fade, amber)
        binding.btnPersistToggle.text = if (markupFadeMode) "渐隐" else "不消失"
        binding.btnPersistToggle.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8.5f)
            setColor(if (markupFadeMode) fadeActive else greenActive)
        }
        binding.btnPersistToggle.setTextColor(onActive)

        refreshPageUiButtons()
    }

    private fun refreshPageUiButtons() {
        val dark = isDarkChrome
        val text = Color.parseColor(if (dark) "#EAE4DB" else "#27221E")
        val greenActive = Color.parseColor(if (dark) "#6EA362" else "#3E6336")
        val leafBg = Color.parseColor(if (dark) "#243022" else "#EDF4E5")
        val leafLine = Color.parseColor(if (dark) "#3E543A" else "#C8D9B8")
        val leafText = Color.parseColor(if (dark) "#B7DB9F" else "#3E6336")
        val accent = Color.parseColor(if (dark) "#8AB5D9" else "#2C5270")
        val onAccent = Color.parseColor(if (dark) "#14181C" else "#FFFDF9")

        binding.btnToc.visibility = if (hasToc) View.VISIBLE else View.GONE
        binding.btnToc.background = if (isTocOpen) {
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(9f)
                setColor(leafBg)
                setStroke(dp(1.6f).toInt(), greenActive)
            }
        } else {
            makeOutlinePill(dark)
        }

        binding.tvReadProgressChip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f)
            setColor(leafBg)
            setStroke(
                dp(if (isProgPopOpen) 1.6f else 1f).toInt(),
                if (isProgPopOpen) greenActive else leafLine
            )
        }
        binding.tvReadProgressChip.setTextColor(leafText)

        fun styleStudyChip(tv: TextView, visible: Boolean, active: Boolean) {
            tv.visibility = if (visible) View.VISIBLE else View.GONE
            if (!visible) return
            if (active) {
                tv.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8.5f)
                    setColor(accent)
                }
                tv.setTextColor(onAccent)
            } else {
                tv.background = makeOutlinePill(dark)
                tv.setTextColor(text)
            }
        }

        binding.btnVocabOnly.text = if (isVocabOnlyActive) "仅生词 $vocabCount" else "生词 $vocabCount"
        styleStudyChip(binding.btnVocabOnly, hasVocab, isVocabOnlyActive)
        styleStudyChip(binding.btnExamEn, hasExamEn, isExamEnActive)
        styleStudyChip(binding.btnRecite, hasRecite, isReciteActive)
    }

    private fun pushToolStateToJs() {
        webView?.markupActive = (currentMode != "browse") && isAnnotatorReady && !isRestoring && !isExiting
        webView?.touchMarkupEnabled = touchMarkup
        if (currentMode == "browse") {
            webView?.cancelNativeStylusSession()
        }

        val cfg = JSONObject().apply {
            put("mode", currentMode)
            put("hlColor", hlColor)
            put("hlStyle", hlStyle)
            put("hlFadeInput", hlFadeInput)
            put("hlKeepInput", hlKeepInput)
            put("hlBehavior", if (markupFadeMode) "fade" else "keep")
            put("markupFade", markupFadeMode)
            put("inkColor", inkColor)
            put("inkWidth", inkWidth.toDouble())
            put("inkSmooth", inkSmooth)
            put("touchMarkup", touchMarkup)
        }
        sendJsCommand("setTool", JSONObject().put("cfg", cfg))
    }

    private fun setNotesDrawerOpen(open: Boolean) {
        isNotesOpen = open
        if (open && (isTocOpen || isProgPopOpen)) {
            sendJsCommand("closeOverlays")
        }
        val widthDp = resources.configuration.screenWidthDp
        val drawerLp = binding.notesDrawer.layoutParams
        drawerLp.width = dp(if (widthDp < 840) 292f else 332f).toInt()
        binding.notesDrawer.layoutParams = drawerLp
        binding.notesDrawer.visibility = if (open) View.VISIBLE else View.GONE
        if (open) refreshNotesList()
    }

    private fun setFullscreen(enabled: Boolean) {
        isFullscreen = enabled
        binding.readerTopBarScroll.visibility = if (enabled) View.GONE else View.VISIBLE
        binding.topBarDivider.visibility = if (enabled) View.GONE else View.VISIBLE
        binding.btnExitFullscreen.visibility = if (enabled) View.VISIBLE else View.GONE

        val controller = WindowCompat.getInsetsController(window, binding.root)
        if (enabled) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun applyNativeChromeTheme(dark: Boolean) {
        isDarkChrome = dark
        val bg = Color.parseColor(if (dark) "#181715" else "#FAF7F2")
        val surface = Color.parseColor(if (dark) "#211F1C" else "#FFFDF9")
        val paperTint = Color.parseColor(if (dark) "#272420" else "#F3EEE5")
        val line = Color.parseColor(if (dark) "#38332C" else "#E4DCCE")
        val text = Color.parseColor(if (dark) "#EAE4DB" else "#27221E")
        val textStrong = Color.parseColor(if (dark) "#F7F3EC" else "#171310")
        val muted = Color.parseColor(if (dark) "#ADA397" else "#5F564D")
        val capsuleBg = Color.parseColor(if (dark) "#2B2620" else "#F6F1E7")
        val capsuleLine = Color.parseColor(if (dark) "#544738" else "#D4C5AC")

        window.statusBarColor = surface
        window.navigationBarColor = bg
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }

        binding.readerRoot.setBackgroundColor(bg)
        binding.readerTopBarScroll.setBackgroundColor(surface)
        binding.readerTopBar.setBackgroundColor(surface)
        binding.topBarDivider.setBackgroundColor(line)
        binding.notesDrawer.setBackgroundColor(surface)
        binding.notesDivider.setBackgroundColor(line)
        binding.tvReaderTitle.setTextColor(textStrong)
        binding.tvNotesDrawerHeader.setTextColor(textStrong)
        binding.tvNotesEmpty.setTextColor(muted)
        binding.btnCloseNotes.setTextColor(muted)

        binding.fusedInkCapsule.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(11f)
            setColor(capsuleBg)
            setStroke(dp(1f).toInt(), capsuleLine)
        }
        binding.inkSep1.setBackgroundColor(capsuleLine)
        binding.inkSep2.setBackgroundColor(capsuleLine)

        binding.etSearchNotes.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(7f)
            setColor(paperTint)
            setStroke(dp(1f).toInt(), line)
        }
        binding.etSearchNotes.setTextColor(text)
        binding.etSearchNotes.setHintTextColor(muted)

        binding.btnBackShelf.background = makeOutlinePill(dark)
        binding.btnBackShelf.setTextColor(text)
        binding.btnThemeToggle.background = makeOutlinePill(dark)
        binding.btnReaderSettings.background = makeOutlinePill(dark)
        binding.btnExitFullscreen.background = makeOutlinePill(dark)
        binding.btnExitFullscreen.setTextColor(text)

        notesAdapter.setDarkTheme(dark)
        refreshToolBarState()
        refreshNotesList()
    }

    private fun makeOutlinePill(dark: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(9f)
        setColor(Color.parseColor(if (dark) "#272420" else "#FFFDF9"))
        setStroke(dp(1f).toInt(), Color.parseColor(if (dark) "#433D35" else "#E4DCCE"))
    }

    private fun refreshNotesList() {
        val total = currentAnnotations.highlights.size
        binding.tvNotesDrawerHeader.text = "批注笔记本 ($total)"

        val q = notesQuery.lowercase(Locale.ROOT)
        val filtered = currentAnnotations.highlights
            .filter { !filterOnlyWithNotes || it.note.isNotBlank() }
            .filter { filterColor == null || it.color == filterColor }
            .filter {
                q.isBlank() ||
                    it.exact.lowercase(Locale.ROOT).contains(q) ||
                    it.note.lowercase(Locale.ROOT).contains(q) ||
                    it.unitTitle.lowercase(Locale.ROOT).contains(q)
            }
            .sortedByDescending { it.updatedAt }

        notesAdapter.submitList(filtered)
        binding.tvNotesEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE

        val accent = Color.parseColor(if (isDarkChrome) "#8AB5D9" else "#2C5270")
        val onAccent = Color.parseColor(if (isDarkChrome) "#14181C" else "#FFFDF9")
        val text = Color.parseColor(if (isDarkChrome) "#EAE4DB" else "#27221E")
        val borderNormal = Color.parseColor(if (isDarkChrome) "#524A40" else "#CCC0AC")
        val borderActive = Color.parseColor(if (isDarkChrome) "#F7F3EC" else "#171310")

        fun styleFilter(v: TextView, active: Boolean) {
            if (active) {
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(7f)
                    setColor(accent)
                }
                v.setTextColor(onAccent)
            } else {
                v.background = makeOutlinePill(isDarkChrome)
                v.setTextColor(text)
            }
        }
        styleFilter(binding.btnFilterAll, !filterOnlyWithNotes)
        styleFilter(binding.btnFilterHasNote, filterOnlyWithNotes)
        styleFilter(binding.btnColorAll, filterColor == null)

        fun styleColorDot(v: View, hex: String, selected: Boolean) {
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(hex))
                setStroke(dp(if (selected) 2.5f else 1f).toInt(), if (selected) borderActive else borderNormal)
            }
            v.scaleX = if (selected) 1.15f else 1.0f
            v.scaleY = if (selected) 1.15f else 1.0f
        }
        styleColorDot(binding.btnColorYellow, "#E5B832", filterColor == "yellow")
        styleColorDot(binding.btnColorGreen, "#2E9464", filterColor == "green")
        styleColorDot(binding.btnColorBlue, "#3B82C4", filterColor == "blue")
        styleColorDot(binding.btnColorPink, "#D1546A", filterColor == "pink")
    }

    private fun showNoteEditorDialog(annotationId: String, excerpt: String, existingNote: String) {
        if (isFinishing || isDestroyed) return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f).toInt(), dp(12f).toInt(), dp(20f).toInt(), dp(4f).toInt())
        }
        val quoteView = TextView(this).apply {
            text = "摘录：${excerpt.replace("\n", " ").trim().take(120)}"
            textSize = 13f
            setTextColor(Color.parseColor(if (isDarkChrome) "#ADA397" else "#5F564D"))
            setPadding(0, 0, 0, dp(10f).toInt())
        }
        val input = EditText(this).apply {
            hint = "在这里写下你的理解、考法提醒或推导笔记…"
            setText(existingNote)
            setSelection(existingNote.length)
            minLines = 3
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
        }
        container.addView(quoteView)
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle(if (existingNote.isBlank()) "添加文字批注" else "编辑文字批注")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val next = input.text.toString().trim()
                sendJsCommand("saveNote", JSONObject().put("id", annotationId).put("note", next))
            }
            .show()
    }

    private fun confirmClearStrokes() {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("清空手绘圈画")
            .setMessage("确定清空本书全部手绘圈画吗？（文字高亮与文字批注会保留，且可通过「撤销」恢复）")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空圈画") { _, _ ->
                sendJsCommand("clearStrokes")
            }
            .show()
    }

    private fun confirmClearAll() {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("清空本书全部批注")
            .setMessage("确定清空本书所有高亮、文字批注与手绘圈画吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认清空") { _, _ ->
                sendJsCommand("clearAllAnnotations")
            }
            .show()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun safeFileStem(title: String): String =
        title.replace(Regex("""[\\/:*?"<>|]+"""), "_").trim().ifBlank { "知枝手册" }.take(40)

    private fun toast(msg: String) {
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
