package com.zhizhi.reader.ui.shelf

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.GridLayoutManager
import com.zhizhi.reader.R
import com.zhizhi.reader.ZhizhiApp
import com.zhizhi.reader.data.ApkUpdateVerifier
import com.zhizhi.reader.data.ApkUploadResult
import com.zhizhi.reader.data.AppPrefs
import com.zhizhi.reader.data.BookRepository
import com.zhizhi.reader.data.LanDropServer
import com.zhizhi.reader.data.LocalScanner
import com.zhizhi.reader.data.ScanStatus
import com.zhizhi.reader.data.ScannedHtmlFile
import com.zhizhi.reader.data.ThemePackInfo
import com.zhizhi.reader.data.ThemePackRepository
import com.zhizhi.reader.data.VerifiedApkUpdate
import com.zhizhi.reader.databinding.ActivityBookshelfBinding
import com.zhizhi.reader.model.BookMeta
import com.zhizhi.reader.model.ImportPreview
import com.zhizhi.reader.ui.reader.ReaderActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BookshelfActivity : AppCompatActivity() {

    companion object {
        private const val KEY_PENDING_REPLACE_ID = "pending_replace_id"
        private const val KEY_PENDING_RESTORE_BOOK_ID = "pending_restore_book_id"
        private const val KEY_PENDING_EXPORT_ID = "pending_export_id"
        private const val KEY_PENDING_EXPORT_KIND = "pending_export_kind"
        private const val KEY_PENDING_SCAN_AFTER_PERMISSION = "pending_scan_after_permission"
        private const val KEY_PENDING_INSTALL_APK_PATH = "pending_install_apk_path"
        private const val EXTERNAL_STAGE_TIMEOUT_MS = 15_000L
        private const val MAX_EXTERNAL_BATCH = 20
        private const val SPLASH_ENTRANCE_MS = 260L
        private const val SPLASH_HOLD_MS = 440L
        private const val SPLASH_FADEOUT_MS = 440L
    }

    private data class LanSession(
        val server: LanDropServer,
        var dialog: AlertDialog? = null,
        val cancelled: AtomicBoolean = AtomicBoolean(false)
    )

    private data class StagedExternalImport(
        val fileName: String,
        val tempFile: File,
        val preview: ImportPreview
    )

    private enum class ExternalConflictChoice { CANCEL, COPY_AS_NEW, REPLACE_EXISTING }

    private lateinit var binding: ActivityBookshelfBinding
    private lateinit var app: ZhizhiApp
    private lateinit var repository: BookRepository
    private lateinit var themePacks: ThemePackRepository
    private lateinit var prefs: AppPrefs
    private lateinit var adapter: BookCardAdapter
    private lateinit var gridLayoutManager: GridLayoutManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var allBooks: List<BookMeta> = emptyList()
    private var searchQuery: String = ""
    private var pendingReplaceBookId: String? = null
    private var pendingRestoreBookId: String? = null
    private var pendingExportBookId: String? = null
    private var pendingExportKind: ExportKind? = null
    private var pendingScanAfterPermission: Boolean = false
    private var pendingInstallApkPath: String? = null

    private var activeLanSession: LanSession? = null
    private var activeExternalImportJob: Job? = null
    private var activeExternalConfirmDialog: AlertDialog? = null
    private var activeApkConfirmDialog: AlertDialog? = null
    private var splashJob: Job? = null
    private val externalProviderPermits = Semaphore(4)

    private enum class ExportKind { ALL_BACKUP, SINGLE_BACKUP }

    private val importMultipleLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) {
                importUris(uris, openFirstAfter = uris.size == 1, overrideBookId = null, replaceMatching = true)
            }
        }

    private val replaceHtmlLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val targetId = pendingReplaceBookId
            pendingReplaceBookId = null
            if (uri != null && !targetId.isNullOrBlank()) {
                importUris(listOf(uri), openFirstAfter = false, overrideBookId = targetId, replaceMatching = true)
            }
        }

    private val exportJsonLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val bookId = pendingExportBookId
            val kind = pendingExportKind
            pendingExportBookId = null
            pendingExportKind = null
            if (uri != null && kind != null) {
                performExport(uri, kind, bookId)
            }
        }

    private val importBackupLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val targetId = pendingRestoreBookId
            pendingRestoreBookId = null
            if (uri != null) {
                performImportBackup(uri, targetBookId = targetId, replaceCorruptTarget = !targetId.isNullOrBlank())
            }
        }

    private val importThemePackLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                performImportThemePackZip(uri)
            }
        }

    private val legacyReadPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                runAutoScanDialog()
            } else {
                toast("未授予存储权限，仍可使用右上角「添书 → 选取本地 .html」或微信/QQ「分享 → 知枝」导入")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPrefs(this)
        prefs.applyNightMode()
        super.onCreate(savedInstanceState)

        app = application as ZhizhiApp
        repository = app.repository
        themePacks = app.themePacks

        if (savedInstanceState != null) {
            pendingReplaceBookId = savedInstanceState.getString(KEY_PENDING_REPLACE_ID)
            pendingRestoreBookId = savedInstanceState.getString(KEY_PENDING_RESTORE_BOOK_ID)
            pendingExportBookId = savedInstanceState.getString(KEY_PENDING_EXPORT_ID)
            pendingExportKind = savedInstanceState.getString(KEY_PENDING_EXPORT_KIND)
                ?.let { runCatching { ExportKind.valueOf(it) }.getOrNull() }
            pendingScanAfterPermission = savedInstanceState.getBoolean(KEY_PENDING_SCAN_AFTER_PERMISSION, false)
            pendingInstallApkPath = savedInstanceState.getString(KEY_PENDING_INSTALL_APK_PATH)
                ?: prefs.pendingInstallApkPath
        } else {
            pendingInstallApkPath = prefs.pendingInstallApkPath
        }

        binding = ActivityBookshelfBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyBrandLogoTint()
        applyShelfThemePackChrome()
        playColdStartSplashIfNeeded(savedInstanceState)
        setupGrid()
        setupTopBar()
        seedSampleIfFirstLaunch()
        handleIncomingIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_REPLACE_ID, pendingReplaceBookId)
        outState.putString(KEY_PENDING_RESTORE_BOOK_ID, pendingRestoreBookId)
        outState.putString(KEY_PENDING_EXPORT_ID, pendingExportBookId)
        outState.putString(KEY_PENDING_EXPORT_KIND, pendingExportKind?.name)
        outState.putBoolean(KEY_PENDING_SCAN_AFTER_PERMISSION, pendingScanAfterPermission)
        outState.putString(KEY_PENDING_INSTALL_APK_PATH, pendingInstallApkPath)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isExternalBookIntent(intent)) dismissSplashImmediately()
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        applyShelfThemePackChrome()
        adapter.refreshGrowthArt()
        reloadBooks()
        if (pendingScanAfterPermission) {
            pendingScanAfterPermission = false
            if (hasAllFilesReadAccess()) {
                runAutoScanDialog()
            }
        }
        val queuedApk = pendingInstallApkPath ?: prefs.pendingInstallApkPath
        if (!queuedApk.isNullOrBlank()) {
            pendingInstallApkPath = null
            prefs.pendingInstallApkPath = null
            val apkFile = File(queuedApk)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                if (isInsideApkUpdatesDir(apkFile) && apkFile.isFile) {
                    launchApkInstaller(apkFile)
                } else {
                    toast("安装包缓存已失效，请重新从电脑推送")
                }
            } else {
                if (isInsideApkUpdatesDir(apkFile)) runCatching { apkFile.delete() }
                toast("未开启「安装未知应用」权限，已取消本次覆盖更新")
            }
        }
    }

    override fun onPause() {
        dismissSplashImmediately()
        stopLanDropServer(expected = null)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        gridLayoutManager.spanCount = computeSpanCount()
        applyBrandLogoTint()
    }

    override fun onDestroy() {
        dismissSplashImmediately()
        activeApkConfirmDialog?.let { dlg ->
            if (dlg.isShowing) runCatching { dlg.dismiss() }
        }
        activeApkConfirmDialog = null
        stopLanDropServer(expected = null)
        cancelActiveExternalImport()
        scope.cancel()
        super.onDestroy()
    }

    private fun stagedImportsDir(): File = File(cacheDir, "staged-imports").apply { mkdirs() }
    private fun lanDropTempDir(): File = File(cacheDir, "lan-drop").apply { mkdirs() }
    private fun apkUpdatesDir(): File = File(cacheDir, "apk-updates").apply { mkdirs() }

    private fun isInsideApkUpdatesDir(file: File): Boolean = runCatching {
        val base = apkUpdatesDir().canonicalFile
        val target = file.canonicalFile
        target.parentFile == base && target.name.endsWith(".apk")
    }.getOrDefault(false)

    private fun isExternalBookIntent(incoming: Intent?): Boolean {
        val action = incoming?.action ?: return false
        return action == Intent.ACTION_VIEW ||
            action == Intent.ACTION_SEND ||
            action == Intent.ACTION_SEND_MULTIPLE
    }

    private fun playColdStartSplashIfNeeded(savedInstanceState: Bundle?) {
        // Consume first-process-launch flag BEFORE checking external share intent so a cold-start
        // WeChat/QQ share open never replays the splash later in the same living process.
        val isFirstLaunch = !app.splashShownThisProcess
        app.splashShownThisProcess = true
        if (!isFirstLaunch || savedInstanceState != null || isExternalBookIntent(intent)) {
            binding.splashOverlay.visibility = View.GONE
            return
        }
        binding.splashOverlay.visibility = View.VISIBLE
        binding.splashOverlay.alpha = 1f
        binding.splashLogoGroup.alpha = 0f
        binding.splashLogoGroup.scaleX = 0.94f
        binding.splashLogoGroup.scaleY = 0.94f

        binding.splashLogoGroup.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(SPLASH_ENTRANCE_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()

        splashJob?.cancel()
        splashJob = scope.launch {
            delay(SPLASH_ENTRANCE_MS + SPLASH_HOLD_MS)
            if (isFinishing || isDestroyed) return@launch
            binding.splashOverlay.animate()
                .alpha(0f)
                .setDuration(SPLASH_FADEOUT_MS)
                .setInterpolator(AccelerateDecelerateInterpolator())
                .withEndAction {
                    if (!isFinishing && !isDestroyed) {
                        binding.splashOverlay.visibility = View.GONE
                        binding.splashOverlay.alpha = 1f
                    }
                }
                .start()
        }
    }

    private fun dismissSplashImmediately() {
        splashJob?.cancel()
        splashJob = null
        if (::binding.isInitialized) {
            binding.splashLogoGroup.animate().cancel()
            binding.splashOverlay.animate().cancel()
            binding.splashOverlay.visibility = View.GONE
            binding.splashOverlay.alpha = 1f
        }
    }

    private fun applyBrandLogoTint() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        if (isNight) {
            val invert = ColorMatrix(
                floatArrayOf(
                    -1f, 0f, 0f, 0f, 240f,
                    0f, -1f, 0f, 0f, 235f,
                    0f, 0f, -1f, 0f, 228f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            val filter = ColorMatrixColorFilter(invert)
            binding.ivBrandLogo.colorFilter = filter
            binding.ivSplashLogo.colorFilter = filter
        } else {
            binding.ivBrandLogo.clearColorFilter()
            binding.ivSplashLogo.clearColorFilter()
        }
    }

    private fun computeSpanCount(): Int {
        val widthDp = resources.configuration.screenWidthDp
        return (widthDp / 340).coerceIn(2, 4)
    }

    private fun setupGrid() {
        adapter = BookCardAdapter(
            onOpenBook = { openBook(it) },
            onMoreClicked = { book, anchor -> showBookMenu(book, anchor) }
        ).apply {
            growthStyle = prefs.growthStyle
            customGrowthResolver = { stage -> themePacks.loadAppGrowthBitmap(prefs.themePackId, stage) }
        }
        gridLayoutManager = GridLayoutManager(this, computeSpanCount())
        binding.rvBooks.layoutManager = gridLayoutManager
        binding.rvBooks.adapter = adapter
    }

    private fun setupTopBar() {
        binding.btnAddBook.setOnClickListener { anchor ->
            val menu = PopupMenu(this, anchor)
            menu.menu.add(0, 1, 0, "一键扫描微信 / QQ 新书（推荐）")
            menu.menu.add(0, 2, 1, "同 Wi-Fi 电脑传书 / 推新版 APK")
            menu.menu.add(0, 3, 2, "从平板本地选取 .html 手册")
            menu.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { triggerWeChatQqAutoScan(); true }
                    2 -> { showLanDropDialog(); true }
                    3 -> {
                        importMultipleLauncher.launch(arrayOf("text/html", "application/xhtml+xml", "*/*"))
                        true
                    }
                    else -> false
                }
            }
            menu.show()
        }

        binding.btnShelfSettings.setOnClickListener { showShelfSettingsDialog() }

        binding.etSearchBooks.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                renderBookList()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun showShelfSettingsDialog() {
        if (isFinishing || isDestroyed) return
        val themeLabel = when (prefs.themeMode) {
            "light" -> "暖纸浅色"
            "dark" -> "暖墨夜读"
            else -> "跟随系统"
        }
        val packLabel = themePacks.themeDisplayName(prefs.themePackId)
        val items = arrayOf(
            "主题美术包（当前：$packLabel）",
            "纸面外观（当前：$themeLabel）",
            "书卡生长意象（当前：${GrowthArt.styleLabel(prefs.growthStyle)}）",
            "从备份文件恢复书库批注 (.json)",
            "导出全书架批注备份 (.json)",
            "重新装入内置示例手册"
        )
        AlertDialog.Builder(this)
            .setTitle("知枝设置")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showThemePackManagerDialog()
                    1 -> showThemePickerDialog()
                    2 -> showGrowthStylePickerDialog()
                    3 -> {
                        pendingRestoreBookId = null
                        importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }
                    4 -> {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(Date())
                        pendingExportKind = ExportKind.ALL_BACKUP
                        pendingExportBookId = null
                        exportJsonLauncher.launch("知枝_全书批注备份_$stamp.json")
                    }
                    5 -> confirmAndRestoreSample()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun applyShelfThemePackChrome() {
        val activeId = themePacks.resolveEffectiveThemeId(prefs.themePackId)
        val sproutBmp = themePacks.loadAppIconBitmap(activeId, "import_sprout")
        if (sproutBmp != null && !sproutBmp.isRecycled) binding.ivImportSprout.setImageBitmap(sproutBmp)
        else binding.ivImportSprout.setImageResource(R.drawable.ic_zz_import_sprout)

        val gearBmp = themePacks.loadAppIconBitmap(activeId, "gear")
        if (gearBmp != null && !gearBmp.isRecycled) binding.btnShelfSettings.setImageBitmap(gearBmp)
        else binding.btnShelfSettings.setImageResource(R.drawable.ic_zz_gear)
    }

    private fun showThemePackManagerDialog() {
        if (isFinishing || isDestroyed) return
        val packs = themePacks.listThemes()
        val activeId = themePacks.resolveEffectiveThemeId(prefs.themePackId)
        val ids = ArrayList<String>(packs.size + 1)
        val labels = ArrayList<String>(packs.size + 1)
        val customPacks = ArrayList<ThemePackInfo>()

        for (p in packs) {
            ids.add(p.id)
            if (!p.isBuiltIn) customPacks.add(p)
            val tag = when {
                p.id == ThemePackRepository.DEFAULT_THEME_ID -> "（默认）"
                p.isBuiltIn -> "（内置）"
                else -> "（已导入）"
            }
            labels.add(if (p.description.isNotBlank()) "${p.name}$tag\n${p.description}" else "${p.name}$tag")
        }
        ids.add(ThemePackRepository.BOOK_DEFAULT_ID)
        labels.add("跟随书本默认\n不覆写，保持每本手册构建时自带的皮肤")

        val curIdx = ids.indexOf(activeId).let { if (it >= 0) it else 0 }
        val builder = AlertDialog.Builder(this)
            .setTitle("主题美术包（支持内置切换与 .zip 导入）")
            .setSingleChoiceItems(labels.toTypedArray(), curIdx) { dlg, which ->
                val chosen = ids[which]
                prefs.themePackId = chosen
                applyShelfThemePackChrome()
                adapter.refreshGrowthArt()
                renderBookList()
                dlg.dismiss()
                toast("已切换主题美术包：${themePacks.themeDisplayName(chosen)}")
            }
            .setPositiveButton("导入主题包 (.zip)") { _, _ ->
                importThemePackLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*"))
            }
            .setNegativeButton("关闭", null)

        if (customPacks.isNotEmpty()) {
            builder.setNeutralButton("管理已导入") { _, _ ->
                showDeleteCustomThemeDialog(customPacks)
            }
        }
        builder.show()
    }

    private fun showDeleteCustomThemeDialog(customPacks: List<ThemePackInfo>) {
        if (isFinishing || isDestroyed || customPacks.isEmpty()) return
        val names = customPacks.map { "${it.name}（${it.id}）" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("删除已导入的主题美术包")
            .setItems(names) { _, which ->
                val target = customPacks[which]
                AlertDialog.Builder(this)
                    .setTitle("确认删除主题包")
                    .setMessage("确定删除已导入的主题包「${target.name}」吗？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        scope.launch {
                            val deleted = withContext(app.serialIoDispatcher) {
                                themePacks.deleteCustomTheme(target.id)
                            }
                            if (deleted) {
                                if (prefs.themePackId == target.id) {
                                    prefs.themePackId = ThemePackRepository.DEFAULT_THEME_ID
                                }
                                applyShelfThemePackChrome()
                                adapter.refreshGrowthArt()
                                renderBookList()
                                toast("已删除主题包：${target.name}")
                            } else {
                                toast("删除主题包失败")
                            }
                        }
                    }
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun performImportThemePackZip(uri: Uri) {
        scope.launch {
            try {
                val bytes = withTimeout(EXTERNAL_STAGE_TIMEOUT_MS) {
                    withContext(app.externalStageDispatcher) {
                        readUriBytesBounded(uri, ThemePackRepository.MAX_ZIP_BYTES)
                    }
                }
                val installed = withContext(app.serialIoDispatcher) {
                    themePacks.importThemePackZip(bytes)
                }
                prefs.themePackId = installed.id
                applyShelfThemePackChrome()
                adapter.refreshGrowthArt()
                renderBookList()
                toast("已导入并启用主题包：${installed.name}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("导入主题包失败：${e.message}")
            }
        }
    }

    private fun showThemePickerDialog() {
        val modes = listOf("system", "light", "dark")
        val labels = arrayOf("跟随系统外观", "暖纸浅色", "暖墨夜读")
        val cur = modes.indexOf(prefs.themeMode).let { if (it >= 0) it else 0 }
        AlertDialog.Builder(this)
            .setTitle("选择纸面外观")
            .setSingleChoiceItems(labels, cur) { dlg, which ->
                prefs.themeMode = modes[which]
                prefs.applyNightMode()
                dlg.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showGrowthStylePickerDialog() {
        val styles = listOf("C", "A", "B")
        val labels = arrayOf(
            "日系斜枝开花（默认）— 纤细斜枝随进度舒展绽放",
            "圆润小种子萌芽 — 饱满圆润种子抽芽绽花",
            "压花叶脉渐染 — 单叶线稿随进度晕染苔绿"
        )
        val cur = styles.indexOf(prefs.growthStyle).let { if (it >= 0) it else 0 }
        AlertDialog.Builder(this)
            .setTitle("选择书卡生长意象")
            .setSingleChoiceItems(labels, cur) { dlg, which ->
                val chosen = styles[which]
                prefs.growthStyle = chosen
                adapter.growthStyle = chosen
                renderBookList()
                dlg.dismiss()
                toast("已切换生长意象：${GrowthArt.styleLabel(chosen)}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /* ---------- 1-Tap WeChat / QQ / Download Auto-Scanner ---------- */
    private fun hasAllFilesReadAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun triggerWeChatQqAutoScan() {
        if (hasAllFilesReadAccess()) {
            runAutoScanDialog()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AlertDialog.Builder(this)
                .setTitle("一次性开启「一键扫新书」权限")
                .setMessage(
                    "开启「所有文件访问」后，每次点击「扫描微信/QQ新书」都会自动检索微信下载（Download/WeiXin）、QQ下载（Download/QQ / QQfile_recv）与系统下载目录里的知枝 HTML 手册，彻底告别手动翻文件夹。\n\n" +
                        "提示：本应用仅读取您勾选导入的 HTML 文件，绝不上传任何数据。"
                )
                .setNegativeButton("暂不开启", null)
                .setPositiveButton("去开启开关") { _, _ ->
                    pendingScanAfterPermission = true
                    val launchedAppPage = runCatching {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }.isSuccess
                    if (!launchedAppPage) {
                        val launchedGeneric = runCatching {
                            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        }.isSuccess
                        if (!launchedGeneric) {
                            pendingScanAfterPermission = false
                            toast("无法打开系统权限页，请改用右上角「添书 → 选取本地 .html」或微信/QQ 分享导入")
                        }
                    }
                }
                .show()
        } else {
            legacyReadPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun runAutoScanDialog() {
        toast("正在扫描微信、QQ 与下载目录…")
        scope.launch {
            try {
                val existing = withContext(app.serialIoDispatcher) { repository.listBooks() }
                val found = withContext(app.externalStageDispatcher) {
                    val root = Environment.getExternalStorageDirectory()
                    LocalScanner.scanForHtmlHandbooks(root, existing)
                }
                if (isFinishing || isDestroyed) return@launch

                if (found.isEmpty()) {
                    AlertDialog.Builder(this@BookshelfActivity)
                        .setTitle("未扫描到新的 HTML 手册")
                        .setMessage(
                            "已自动检查：微信下载（Download/WeiXin）、QQ下载（Download/QQ / QQfile_recv）、系统下载与文档目录。\n\n" +
                                "提示：如果您刚在微信或 QQ 聊天里收到文件，请先点击文件 →「保存到手机」，或直接点右上角「用其他应用打开 / 分享 → 知枝」即可 1 秒导入；也可以直接用顶栏「电脑传书」拖拽上传。"
                        )
                        .setPositiveButton("知道了", null)
                        .show()
                    return@launch
                }

                showScannedFilesPicker(found)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("扫描失败：${e.message}")
            }
        }
    }

    private fun showScannedFilesPicker(items: List<ScannedHtmlFile>) {
        val labels = items.map { item ->
            val tag = when (item.status) {
                ScanStatus.NEW -> "【新书】"
                ScanStatus.UPDATABLE -> "【可更新】"
                ScanStatus.IMPORTED -> "【已在书架】"
            }
            val kb = (item.sizeBytes / 1024).coerceAtLeast(1)
            "$tag${item.title}\n    来源：${item.sourceLabel} · ${kb} KB · ${item.file.name}"
        }.toTypedArray()

        val checked = BooleanArray(items.size) { idx ->
            items[idx].status == ScanStatus.NEW || items[idx].status == ScanStatus.UPDATABLE
        }

        AlertDialog.Builder(this)
            .setTitle("扫描到 ${items.size} 份 HTML 手册（已默认勾选新书）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("一键导入选中") { _, _ ->
                val selected = items.filterIndexed { idx, _ -> checked[idx] }
                if (selected.isEmpty()) {
                    toast("未勾选任何文件")
                    return@setPositiveButton
                }
                importScannedFiles(selected)
            }
            .show()
    }

    private fun importScannedFiles(files: List<ScannedHtmlFile>) {
        scope.launch {
            var added = 0
            var updated = 0
            var firstBook: BookMeta? = null
            var lastErr: String? = null

            for (item in files) {
                try {
                    val bytes = withContext(app.externalStageDispatcher) {
                        LocalScanner.readFileBytesBounded(item.file, BookRepository.MAX_HTML_BYTES)
                    }
                    val res = withContext(app.serialIoDispatcher) {
                        repository.importHtml(
                            rawHtmlBytes = bytes,
                            fallbackFileName = item.file.name,
                            isSample = false,
                            replaceMatchingCourse = true
                        )
                    }
                    if (firstBook == null) firstBook = res.book
                    if (res.updatedExisting) updated++ else added++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastErr = e.message
                }
            }

            reloadBooks()
            val msg = buildString {
                if (added > 0) append("新增 $added 本手册")
                if (updated > 0) {
                    if (isNotEmpty()) append("，")
                    append("更新 $updated 本手册（原有批注已保留）")
                }
                if (isEmpty() && lastErr != null) append("导入失败：$lastErr")
            }
            if (msg.isNotEmpty()) toast(msg)
            if (files.size == 1 && firstBook != null) {
                openBook(firstBook!!)
            }
        }
    }

    /* ---------- On-Demand Hardened Local Wi-Fi PC Drag-and-Drop ---------- */
    private fun showLanDropDialog() {
        stopLanDropServer(expected = null)
        val statusView = TextView(this).apply {
            textSize = 14f
            setLineSpacing(6f, 1.15f)
            val pad = (22 * resources.displayMetrics.density).toInt()
            setPadding(pad, (14 * resources.displayMetrics.density).toInt(), pad, (8 * resources.displayMetrics.density).toInt())
        }

        val receivedTitles = ArrayList<String>()
        val sessionRef = AtomicReference<LanSession?>(null)

        val server = LanDropServer(
            tempDir = lanDropTempDir(),
            onReceiveApkFile = { tempFile, _ ->
                val currentSession = sessionRef.get()
                if (currentSession == null || currentSession.cancelled.get()) {
                    throw CancellationException("传书会话已结束")
                }
                val verified = ApkUpdateVerifier.verifyAndStageApk(applicationContext, tempFile)
                if (currentSession.cancelled.get() || !currentSession.server.isRunning()) {
                    runCatching { verified.stagedApkFile.delete() }
                    throw CancellationException("传书窗口已关闭")
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && !currentSession.cancelled.get() && activeLanSession === currentSession) {
                        receivedTitles.add("✓ 更新包 v${verified.versionName}（签名校验通过，待确认安装）")
                        val urlText = statusView.tag as? String ?: ""
                        statusView.text = buildLanStatusText(urlText, receivedTitles)
                        showVerifiedApkInstallDialog(verified, currentSession)
                    } else {
                        runCatching { verified.stagedApkFile.delete() }
                    }
                }
                ApkUploadResult(
                    versionName = verified.versionName,
                    versionCode = verified.versionCode,
                    isSameVersion = verified.isSameVersion
                )
            }
        ) { tempFile, fileName ->
            val currentSession = sessionRef.get()
            if (currentSession == null || currentSession.cancelled.get()) {
                throw CancellationException("传书会话已结束")
            }
            // Read staged temp file within hard bound, then commit strictly on app.serialIoDispatcher
            val bytes = LocalScanner.readFileBytesBounded(tempFile, BookRepository.MAX_HTML_BYTES)
            val res = runBlocking(app.serialIoDispatcher) {
                if (currentSession.cancelled.get() || !currentSession.server.isRunning()) {
                    throw CancellationException("传书窗口已关闭")
                }
                repository.importHtml(
                    rawHtmlBytes = bytes,
                    fallbackFileName = fileName,
                    isSample = false,
                    replaceMatchingCourse = true
                )
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && activeLanSession === currentSession) {
                    receivedTitles.add("✓ 《${res.book.title}》${if (res.updatedExisting) "（已更新）" else "（新书）"}")
                    reloadBooks()
                    val urlText = statusView.tag as? String ?: ""
                    statusView.text = buildLanStatusText(urlText, receivedTitles)
                }
            }
            res
        }

        val session = LanSession(server = server)
        sessionRef.set(session)

        val url = try {
            server.start(8765)
        } catch (e: Exception) {
            toast("无法启动局域网传书服务：${e.message}")
            return
        }
        activeLanSession = session
        statusView.tag = url
        statusView.text = buildLanStatusText(url, receivedTitles)

        val dlg = AlertDialog.Builder(this)
            .setTitle("同 Wi-Fi 电脑传书（关闭此窗即停止）")
            .setView(statusView)
            .setNeutralButton("复制网址", null)
            .setPositiveButton("完成并关闭") { _, _ -> stopLanDropServer(expected = session) }
            .setOnDismissListener { stopLanDropServer(expected = session) }
            .create()
        session.dialog = dlg
        dlg.show()
        // Prevent Neutral button from dismissing the dialog when copying the URL
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("zhizhi-lan-url", url))
            toast("已复制局域网传书网址")
        }
    }

    private fun buildLanStatusText(url: String, received: List<String>): String = buildString {
        append("1. 确保电脑与平板连接在同一个 Wi-Fi。\n")
        append("2. 在电脑浏览器地址栏输入以下专属一次性网址：\n\n")
        append("   ").append(url).append("\n\n")
        append("3. 将电脑上的 .html 学习手册拖进网页即可秒传至书架；也可直接选择新版知枝 .apk 验签后无痛覆盖升级（关窗立即断连）。")
        if (received.isNotEmpty()) {
            append("\n\n本次已接收（").append(received.size).append("）：\n")
            received.takeLast(6).forEach { append(it).append('\n') }
        }
    }

    private fun showVerifiedApkInstallDialog(verified: VerifiedApkUpdate, session: LanSession) {
        if (isFinishing || isDestroyed) {
            if (isInsideApkUpdatesDir(verified.stagedApkFile)) runCatching { verified.stagedApkFile.delete() }
            return
        }
        activeApkConfirmDialog?.let { if (it.isShowing) runCatching { it.dismiss() } }
        val modeTag = if (verified.isSameVersion) "同版本覆盖重装" else "无痛覆盖升级"
        var proceededToInstall = false
        val dlg = AlertDialog.Builder(this)
            .setTitle("收到已验签的知枝安装包")
            .setMessage(
                "已完成包名与正式签名指纹校验：\n" +
                    "• 当前版本：v${verified.currentVersionName} (code ${verified.currentVersionCode})\n" +
                    "• 目标版本：v${verified.versionName} (code ${verified.versionCode}) · $modeTag\n\n" +
                    "直接覆盖安装，您的全部书籍、阅读进度与手写批注都会完整保留。"
            )
            .setNegativeButton("暂不安装", null)
            .setPositiveButton("立即安装覆盖") { _, _ ->
                proceededToInstall = true
                stopLanDropServer(expected = session)
                launchApkInstaller(verified.stagedApkFile)
            }
            .create()
        dlg.setOnDismissListener {
            if (activeApkConfirmDialog === dlg) activeApkConfirmDialog = null
            if (!proceededToInstall && isInsideApkUpdatesDir(verified.stagedApkFile)) {
                runCatching { verified.stagedApkFile.delete() }
            }
        }
        activeApkConfirmDialog = dlg
        dlg.show()
    }

    private fun launchApkInstaller(apkFile: File) {
        if (isFinishing || isDestroyed) return
        if (!isInsideApkUpdatesDir(apkFile) || !apkFile.isFile) {
            toast("安装包缓存已失效，请重新从电脑推送")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            var openedSettings = false
            val permDlg = AlertDialog.Builder(this)
                .setTitle("请允许「知枝」安装应用更新")
                .setMessage("系统要求首次在本应用内覆盖安装更新时开启「允许安装未知应用」开关。开启后返回知枝将自动继续安装。")
                .setNegativeButton("取消", null)
                .setPositiveButton("去开启开关") { _, _ ->
                    pendingInstallApkPath = apkFile.absolutePath
                    prefs.pendingInstallApkPath = apkFile.absolutePath
                    val opened = runCatching {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }.isSuccess
                    if (opened) {
                        openedSettings = true
                    } else {
                        pendingInstallApkPath = null
                        prefs.pendingInstallApkPath = null
                        toast("无法打开系统安装权限页，请在系统设置中开启后重试")
                    }
                }
                .create()
            permDlg.setOnDismissListener {
                if (!openedSettings && isInsideApkUpdatesDir(apkFile)) {
                    runCatching { apkFile.delete() }
                }
            }
            permDlg.show()
            return
        }
        runCatching {
            val contentUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        }.onFailure { err ->
            toast("无法拉起系统安装器：${err.message}")
        }
    }

    private fun stopLanDropServer(expected: LanSession?) {
        val current = activeLanSession ?: return
        if (expected != null && current !== expected) return
        activeLanSession = null
        current.cancelled.set(true)
        current.server.stop()
        current.dialog?.let { dlg ->
            if (dlg.isShowing) runCatching { dlg.dismiss() }
        }
        current.dialog = null
    }

    /* ---------- Sample Seeding & Hardened Incoming View / Share Intents ---------- */
    private fun seedSampleIfFirstLaunch() {
        if (!prefs.sampleSeeded) {
            seedSampleBook(userTriggered = false, allowOverwrite = false)
        }
    }

    private fun confirmAndRestoreSample() {
        scope.launch {
            try {
                val preview = withContext(app.serialIoDispatcher) {
                    val bytes = assets.open("samples/sample-isad.html").use { it.readBytes() }
                    repository.inspectHtmlForImport(bytes, "知枝-信息系统分析与设计.html")
                }
                if (preview.existingBook != null && !preview.existingBook.isSample) {
                    AlertDialog.Builder(this@BookshelfActivity)
                        .setTitle("书架中已存在同课程手册")
                        .setMessage("书架中已有《${preview.existingBook.title}》（用户自行导入版本），是否保留原版并另存一份示例手册副本？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("另存为示例副本") { _, _ ->
                            seedSampleBook(userTriggered = true, allowOverwrite = false)
                        }
                        .show()
                } else {
                    seedSampleBook(userTriggered = true, allowOverwrite = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("读取内置示例手册失败：${e.message}")
            }
        }
    }

    private fun seedSampleBook(userTriggered: Boolean, allowOverwrite: Boolean) {
        scope.launch {
            try {
                val result = withContext(app.serialIoDispatcher) {
                    val bytes = assets.open("samples/sample-isad.html").use { it.readBytes() }
                    val existing = repository.inspectHtmlForImport(bytes, "知枝-信息系统分析与设计.html").existingBook
                    if (!userTriggered && existing != null) return@withContext null
                    repository.importHtml(
                        rawHtmlBytes = bytes,
                        fallbackFileName = "知枝-信息系统分析与设计.html",
                        isSample = true,
                        replaceMatchingCourse = allowOverwrite
                    )
                }
                prefs.sampleSeeded = true
                reloadBooks()
                if (userTriggered && result != null) {
                    toast("已装入内置示例手册：${result.book.title}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (userTriggered) toast("装入示例手册失败：${e.message}")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractValidatedContentUris(incoming: Intent): List<Uri> {
        val collected = LinkedHashSet<Uri>()
        runCatching {
            when (incoming.action) {
                Intent.ACTION_VIEW -> {
                    val uri = incoming.data
                    incoming.data = null
                    if (uri != null && uri.scheme == "content") collected.add(uri)
                }
                Intent.ACTION_SEND -> {
                    val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        incoming.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri
                    }
                    incoming.removeExtra(Intent.EXTRA_STREAM)
                    if (uri != null && uri.scheme == "content") collected.add(uri)
                }
                Intent.ACTION_SEND_MULTIPLE -> {
                    val rawList: List<*> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                    } else {
                        incoming.getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM).orEmpty()
                    }
                    incoming.removeExtra(Intent.EXTRA_STREAM)
                    for (item in rawList) {
                        val u = item as? Uri ?: continue
                        if (u.scheme == "content") {
                            collected.add(u)
                            if (collected.size >= MAX_EXTERNAL_BATCH) break
                        }
                    }
                }
            }
        }
        return collected.toList()
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val action = incoming.action ?: return
        if (action != Intent.ACTION_VIEW &&
            action != Intent.ACTION_SEND &&
            action != Intent.ACTION_SEND_MULTIPLE
        ) {
            return
        }

        val uris = extractValidatedContentUris(incoming)
        if (uris.isEmpty()) {
            if (action == Intent.ACTION_VIEW) {
                toast("请使用「扫描微信/QQ新书」或从应用内分享打开")
            } else {
                toast("未获取到可导入的 HTML 文件")
            }
            return
        }
        startExternalImportFlow(uris)
    }

    private fun cancelActiveExternalImport() {
        activeExternalImportJob?.cancel()
        activeExternalImportJob = null
        activeExternalConfirmDialog?.let { dlg ->
            if (dlg.isShowing) runCatching { dlg.dismiss() }
        }
        activeExternalConfirmDialog = null
    }

    /**
     * Single active external import pipeline shared by VIEW, SEND, and SEND_MULTIPLE:
     * - Stages each content:// stream on externalStageDispatcher with a hard timeout & stream close on cancel.
     * - Writes staged payloads to size-capped temp files (never retaining multi-MB ByteArrays in RAM during dialogs).
     * - Prompts confirmation whenever a matching course already exists (never silently overwriting).
     */
    private fun startExternalImportFlow(uris: List<Uri>) {
        cancelActiveExternalImport()
        activeExternalImportJob = scope.launch {
            var added = 0
            var updated = 0
            var firstBook: BookMeta? = null
            var lastError: String? = null

            for (uri in uris) {
                var tempFile: File? = null
                try {
                    val staged = stageExternalUriWithTimeout(uri)
                    tempFile = staged.tempFile
                    if (isFinishing || isDestroyed) break

                    val choice = if (staged.preview.existingBook != null) {
                        awaitExternalConflictChoice(staged.fileName, staged.preview.existingBook.title)
                    } else {
                        ExternalConflictChoice.COPY_AS_NEW
                    }
                    if (choice == ExternalConflictChoice.CANCEL) continue

                    val replace = (choice == ExternalConflictChoice.REPLACE_EXISTING)
                    val bytes = withContext(app.externalStageDispatcher) {
                        LocalScanner.readFileBytesBounded(staged.tempFile, BookRepository.MAX_HTML_BYTES)
                    }
                    val res = withContext(app.serialIoDispatcher) {
                        repository.importHtml(
                            rawHtmlBytes = bytes,
                            fallbackFileName = staged.fileName,
                            isSample = false,
                            replaceMatchingCourse = replace
                        )
                    }
                    if (firstBook == null) firstBook = res.book
                    if (res.updatedExisting) updated++ else added++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e.message ?: "无法读取或解析该文件"
                } finally {
                    runCatching { tempFile?.delete() }
                }
            }

            if (!isFinishing && !isDestroyed) {
                reloadBooks()
                val msg = buildString {
                    if (added > 0) append("已导入 $added 本手册")
                    if (updated > 0) {
                        if (isNotEmpty()) append("，")
                        append("已更新 $updated 本手册（原有批注已保留）")
                    }
                    if (isEmpty() && lastError != null) append("无法导入该文件：$lastError")
                }
                if (msg.isNotEmpty()) toast(msg)
                if (uris.size == 1 && firstBook != null) {
                    openBook(firstBook!!)
                }
            }
        }
    }

    private suspend fun stageExternalUriWithTimeout(uri: Uri): StagedExternalImport {
        val (fileName, tempFile) = withTimeout(EXTERNAL_STAGE_TIMEOUT_MS) {
            suspendCancellableCoroutine<Pair<String, File>> { cont ->
                if (!externalProviderPermits.tryAcquire()) {
                    cont.resumeWithException(IllegalStateException("外部文件读取繁忙，请稍后重试"))
                    return@suspendCancellableCoroutine
                }
                val aborted = AtomicBoolean(false)
                val cancelSignal = CancellationSignal()
                val openStreamRef = AtomicReference<InputStream?>(null)
                val stagedFileRef = AtomicReference<File?>(null)

                val worker = Thread({
                    try {
                        val name = queryDisplayName(uri, cancelSignal) ?: "外部导入手册.html"
                        if (aborted.get()) return@Thread
                        val tmp = File.createTempFile("zz-ext-", ".tmp", stagedImportsDir())
                        stagedFileRef.set(tmp)
                        if (aborted.get()) {
                            runCatching { tmp.delete() }
                            return@Thread
                        }

                        val afd = contentResolver.openAssetFileDescriptor(uri, "r", cancelSignal)
                            ?: throw IllegalStateException("无法打开外部文件流")
                        afd.use { desc ->
                            val input = desc.createInputStream()
                            openStreamRef.set(input)
                            try {
                                input.use { ins ->
                                    FileOutputStream(tmp).use { out ->
                                        val buf = ByteArray(16 * 1024)
                                        var total = 0
                                        while (!aborted.get()) {
                                            val n = ins.read(buf)
                                            if (n <= 0) break
                                            total += n
                                            require(total <= BookRepository.MAX_HTML_BYTES) {
                                                "文件体积超过 ${BookRepository.MAX_HTML_BYTES / (1024 * 1024)} MB 上限"
                                            }
                                            out.write(buf, 0, n)
                                        }
                                        out.flush()
                                    }
                                }
                            } finally {
                                openStreamRef.set(null)
                            }
                        }

                        if (aborted.get() || !cont.isActive) {
                            runCatching { tmp.delete() }
                            return@Thread
                        }
                        stagedFileRef.set(null) // Transfer ownership to caller
                        cont.resume(Pair(name, tmp))
                    } catch (t: Throwable) {
                        runCatching { openStreamRef.getAndSet(null)?.close() }
                        runCatching { stagedFileRef.getAndSet(null)?.delete() }
                        if (!aborted.get() && cont.isActive) {
                            cont.resumeWithException(t)
                        }
                    } finally {
                        externalProviderPermits.release()
                    }
                }, "zhizhi-ext-stage").apply {
                    isDaemon = true
                }

                cont.invokeOnCancellation {
                    aborted.set(true)
                    runCatching { cancelSignal.cancel() }
                    runCatching { openStreamRef.getAndSet(null)?.close() }
                    runCatching { worker.interrupt() }
                    runCatching { stagedFileRef.getAndSet(null)?.delete() }
                }

                worker.start()
            }
        }

        return try {
            val bytes = withContext(app.externalStageDispatcher) {
                LocalScanner.readFileBytesBounded(tempFile, BookRepository.MAX_HTML_BYTES)
            }
            val preview = withContext(app.serialIoDispatcher) {
                repository.inspectHtmlForImport(bytes, fileName)
            }
            StagedExternalImport(fileName = fileName, tempFile = tempFile, preview = preview)
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }
    }

    private suspend fun awaitExternalConflictChoice(
        fileName: String,
        existingTitle: String
    ): ExternalConflictChoice = suspendCancellableCoroutine { cont ->
        if (isFinishing || isDestroyed) {
            if (cont.isActive) cont.resume(ExternalConflictChoice.CANCEL)
            return@suspendCancellableCoroutine
        }
        var decided = false
        fun finishWith(choice: ExternalConflictChoice) {
            if (decided) return
            decided = true
            activeExternalConfirmDialog = null
            if (cont.isActive) cont.resume(choice)
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle("发现同课程手册")
            .setMessage("外部文件「$fileName」与书架中的《$existingTitle》课程标识一致。\n\n请选择处理方式：")
            .setNegativeButton("取消") { _, _ -> finishWith(ExternalConflictChoice.CANCEL) }
            .setNeutralButton("另存为新副本") { _, _ -> finishWith(ExternalConflictChoice.COPY_AS_NEW) }
            .setPositiveButton("更新正文（保留批注）") { _, _ -> finishWith(ExternalConflictChoice.REPLACE_EXISTING) }
            .setOnCancelListener { finishWith(ExternalConflictChoice.CANCEL) }
            .setOnDismissListener { finishWith(ExternalConflictChoice.CANCEL) }
            .create()
        activeExternalConfirmDialog = dlg
        cont.invokeOnCancellation {
            runOnUiThread {
                if (activeExternalConfirmDialog === dlg) {
                    activeExternalConfirmDialog = null
                    runCatching { dlg.dismiss() }
                }
            }
        }
        dlg.show()
    }

    private fun importUris(
        uris: List<Uri>,
        openFirstAfter: Boolean,
        overrideBookId: String?,
        replaceMatching: Boolean
    ) {
        scope.launch {
            var imported = 0
            var updated = 0
            var firstBook: BookMeta? = null
            var lastError: String? = null

            for (uri in uris) {
                try {
                    val (fileName, bytes) = withTimeout(EXTERNAL_STAGE_TIMEOUT_MS) {
                        withContext(app.externalStageDispatcher) {
                            val name = queryDisplayName(uri) ?: "导入手册.html"
                            val data = readUriBytesBounded(uri, BookRepository.MAX_HTML_BYTES)
                            Pair(name, data)
                        }
                    }
                    val res = withContext(app.serialIoDispatcher) {
                        repository.importHtml(
                            rawHtmlBytes = bytes,
                            fallbackFileName = fileName,
                            isSample = false,
                            overrideBookId = overrideBookId,
                            replaceMatchingCourse = replaceMatching
                        )
                    }
                    if (firstBook == null) firstBook = res.book
                    if (res.updatedExisting) updated++ else imported++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e.message ?: "读取文件失败"
                }
            }

            reloadBooks()
            val summary = buildString {
                if (imported > 0) append("新增 $imported 本手册")
                if (updated > 0) {
                    if (isNotEmpty()) append("，")
                    append("更新 $updated 本手册（原有批注已保留）")
                }
                if (isEmpty() && lastError != null) append("导入失败：$lastError")
            }
            if (summary.isNotEmpty()) toast(summary)

            if (openFirstAfter && firstBook != null) {
                openBook(firstBook!!)
            }
        }
    }

    private fun readUriBytesBounded(uri: Uri, maxBytes: Int): ByteArray {
        contentResolver.openInputStream(uri)?.use { input ->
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
        } ?: throw IllegalStateException("无法打开所选文件流")
    }

    private fun queryDisplayName(uri: Uri, cancellationSignal: CancellationSignal? = null): String? {
        if (uri.scheme == "content") {
            runCatching {
                contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null,
                    cancellationSignal
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return c.getString(idx)
                    }
                }
            }
        }
        return uri.lastPathSegment
    }

    private fun reloadBooks() {
        scope.launch {
            try {
                allBooks = withContext(app.serialIoDispatcher) { repository.listBooks() }
                renderBookList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("读取书架失败：${e.message}")
            }
        }
    }

    private fun renderBookList() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isBlank()) {
            allBooks
        } else {
            allBooks.filter {
                it.title.lowercase(Locale.ROOT).contains(q) ||
                    it.subtitle.lowercase(Locale.ROOT).contains(q) ||
                    it.courseId.lowercase(Locale.ROOT).contains(q)
            }
        }
        adapter.submitList(filtered)
        binding.emptyShelfBox.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE

        val totalMarks = allBooks.sumOf { it.highlightCount + it.strokeCount }
        val totalNotes = allBooks.sumOf { it.noteCount }
        val statsParts = buildList {
            add("共 ${allBooks.size} 本离线手册")
            if (totalMarks > 0) add("$totalMarks 处勾画")
            if (totalNotes > 0) add("$totalNotes 条批注")
        }
        binding.tvShelfStats.text = statsParts.joinToString(" · ")

        val lastOpened = allBooks.filter { it.lastOpenedAt > 0L }.maxByOrNull { it.lastOpenedAt }
        if (lastOpened != null && q.isBlank()) {
            binding.continueCard.visibility = View.VISIBLE
            val cStage = GrowthArt.stageIndex(
                lastOpened.progressPercent,
                lastOpened.readUnitCount,
                lastOpened.unitCount
            )
            val cCustomBmp = themePacks.loadAppGrowthBitmap(prefs.themePackId, cStage)
            if (cCustomBmp != null && !cCustomBmp.isRecycled) {
                binding.ivContinueGrowth.setImageBitmap(cCustomBmp)
            } else {
                binding.ivContinueGrowth.setImageResource(
                    GrowthArt.drawableFor(
                        prefs.growthStyle,
                        lastOpened.progressPercent,
                        lastOpened.readUnitCount,
                        lastOpened.unitCount
                    )
                )
            }
            binding.tvContinueMeta.text = if (lastOpened.lastUnitTitle.isNotBlank()) {
                "最近在读 · 上次停在 ${lastOpened.lastUnitTitle}"
            } else {
                "最近在读"
            }
            binding.tvContinueTitle.text = lastOpened.title
            val cMarks = lastOpened.highlightCount + lastOpened.strokeCount
            val shownPct = GrowthArt.displayPercent(
                lastOpened.progressPercent,
                lastOpened.readUnitCount,
                lastOpened.unitCount
            )
            val completed = GrowthArt.isCompleted(
                lastOpened.progressPercent,
                lastOpened.readUnitCount,
                lastOpened.unitCount
            )
            binding.tvContinueStats.text = buildList {
                add(if (completed) "已学完 100%" else "已读 ${shownPct}%")
                if (lastOpened.unitCount > 0) add("${lastOpened.readUnitCount}/${lastOpened.unitCount} 节")
                if (cMarks > 0) add("$cMarks 处勾画")
            }.joinToString(" · ")
            binding.continueCard.setOnClickListener { openBook(lastOpened) }
            binding.btnContinueRead.setOnClickListener { openBook(lastOpened) }
        } else {
            binding.continueCard.visibility = View.GONE
        }
    }

    private fun openBook(book: BookMeta) {
        scope.launch {
            try {
                withContext(app.serialIoDispatcher) {
                    runCatching { repository.markOpened(book.id) }
                }
                val intent = Intent(this@BookshelfActivity, ReaderActivity::class.java)
                    .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                startActivity(intent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("打开手册失败：${e.message}")
            }
        }
    }

    private fun showBookMenu(book: BookMeta, anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "更新替换正文 HTML（保留批注）")
        menu.menu.add(0, 3, 1, "备份本书批注 (JSON)")
        menu.menu.add(0, 4, 2, "从备份恢复本书批注")
        menu.menu.add(0, 2, 3, "重命名手册")
        menu.menu.add(0, 5, 4, "删除手册与批注")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    pendingReplaceBookId = book.id
                    replaceHtmlLauncher.launch(arrayOf("text/html", "application/xhtml+xml", "*/*"))
                    true
                }
                2 -> { showRenameDialog(book); true }
                3 -> {
                    pendingExportKind = ExportKind.SINGLE_BACKUP
                    pendingExportBookId = book.id
                    val stamp = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date())
                    exportJsonLauncher.launch("${safeFileStem(book.title)}_批注备份_$stamp.json")
                    true
                }
                4 -> {
                    pendingRestoreBookId = book.id
                    importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    true
                }
                5 -> { showDeleteConfirm(book); true }
                else -> false
            }
        }
        menu.show()
    }

    private fun showRenameDialog(book: BookMeta) {
        val input = EditText(this).apply {
            setText(book.title)
            setSelection(book.title.length)
            setPadding(40, 24, 40, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名手册")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val next = input.text.toString().trim()
                if (next.isNotEmpty()) {
                    scope.launch {
                        try {
                            withContext(app.serialIoDispatcher) { repository.updateTitle(book.id, next) }
                            reloadBooks()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            toast("重命名失败：${e.message}")
                        }
                    }
                }
            }
            .show()
    }

    private fun showDeleteConfirm(book: BookMeta) {
        AlertDialog.Builder(this)
            .setTitle("删除手册")
            .setMessage("确定删除《${book.title}》吗？该书正文及其 ${book.highlightCount} 处高亮与 ${book.noteCount} 条批注将被永久移除（建议先导出备份）。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                scope.launch {
                    try {
                        val deleted = withContext(app.serialIoDispatcher) { repository.deleteBook(book.id) }
                        if (deleted) {
                            reloadBooks()
                            toast("已删除《${book.title}》")
                        } else {
                            toast("删除失败：目标手册文件可能正在被占用或已被移除")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast("删除失败：${e.message}")
                    }
                }
            }
            .show()
    }

    private fun performExport(uri: Uri, kind: ExportKind, bookId: String?) {
        scope.launch {
            try {
                val (content, skippedCorrupt) = withContext(app.serialIoDispatcher) {
                    when (kind) {
                        ExportKind.ALL_BACKUP -> repository.exportAllHealthyBackupsJson()
                        ExportKind.SINGLE_BACKUP -> {
                            val id = bookId ?: throw IllegalArgumentException("缺少目标书籍")
                            Pair(repository.exportBookBackupJson(id), emptyList())
                        }
                    }
                }
                withContext(app.externalStageDispatcher) {
                    val stream = runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                        ?: contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("无法打开目标写入流")
                    stream.use { out ->
                        out.write(content.toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                    }
                }
                if (kind == ExportKind.SINGLE_BACKUP) {
                    toast("本书批注备份已导出")
                } else if (skippedCorrupt.isNotEmpty()) {
                    toast("健康书籍批注已导出（已跳过 ${skippedCorrupt.size} 本损坏书籍：${skippedCorrupt.joinToString("、")}）")
                } else {
                    toast("全书库批注备份已导出")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("导出失败：${e.message}")
            }
        }
    }

    private fun performImportBackup(uri: Uri, targetBookId: String? = null, replaceCorruptTarget: Boolean = false) {
        scope.launch {
            try {
                val bytes = withTimeout(EXTERNAL_STAGE_TIMEOUT_MS) {
                    withContext(app.externalStageDispatcher) {
                        readUriBytesBounded(uri, BookRepository.MAX_BACKUP_BYTES)
                    }
                }
                val summary = withContext(app.serialIoDispatcher) {
                    val json = String(bytes, StandardCharsets.UTF_8)
                    repository.importBackupJson(
                        jsonText = json,
                        targetBookId = targetBookId,
                        replaceCorruptTarget = replaceCorruptTarget
                    )
                }
                reloadBooks()
                toast(
                    "恢复完成：匹配 ${summary.matchedBooks} 本书，新增 ${summary.addedHighlights} 处高亮、更新 ${summary.updatedHighlights} 条批注、恢复 ${summary.addedStrokes} 笔圈画"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("恢复失败：${e.message}")
            }
        }
    }

    private fun safeFileStem(title: String): String =
        title.replace(Regex("""[\\/:*?"<>|]+"""), "_").trim().ifBlank { "知枝手册" }.take(40)

    private fun toast(msg: String) {
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }
}
