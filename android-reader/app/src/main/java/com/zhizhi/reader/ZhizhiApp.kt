package com.zhizhi.reader

import android.app.Application
import com.zhizhi.reader.data.AndroidBuiltInThemeAssetProvider
import com.zhizhi.reader.data.AppPrefs
import com.zhizhi.reader.data.BookRepository
import com.zhizhi.reader.data.ThemePackRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class ZhizhiApp : Application() {

    lateinit var repository: BookRepository
        private set

    lateinit var themePacks: ThemePackRepository
        private set

    /**
     * Application-scoped single-threaded IO dispatcher guarantees:
     * 1. Strictly ordered FIFO persistence across rapid edits (zero out-of-order overwrites)
     * 2. In-flight writes finish durably even if ReaderActivity exits immediately after a stroke.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val serialIoDispatcher = Dispatchers.IO.limitedParallelism(1)

    /**
     * Isolated bounded dispatcher for reading external content:// providers and scanning storage,
     * so a slow or blocked third-party ContentProvider can never stall repository persistence.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val externalStageDispatcher = Dispatchers.IO.limitedParallelism(2)

    val appIoScope = CoroutineScope(SupervisorJob() + serialIoDispatcher)

    /** Ensures cold-start centered logo splash plays once per process launch (never on rotation or return from Reader). */
    @Volatile
    var splashShownThisProcess: Boolean = false

    override fun onCreate() {
        super.onCreate()
        repository = BookRepository(File(filesDir, "books"))
        themePacks = ThemePackRepository(
            customThemesDir = File(filesDir, "themes"),
            builtInProvider = AndroidBuiltInThemeAssetProvider(this)
        )
        // Clean up abandoned temp import/upload files; for apk-updates/, only prune stale files
        // older than 2 hours so an in-flight update survives process recreation while granting
        // ACTION_MANAGE_UNKNOWN_APP_SOURCES in Android Settings.
        CoroutineScope(SupervisorJob() + externalStageDispatcher).launch {
            runCatching { File(cacheDir, "staged-imports").deleteRecursively() }
            runCatching { File(cacheDir, "lan-drop").deleteRecursively() }
            runCatching {
                val updatesDir = File(cacheDir, "apk-updates")
                val activePendingCanonical = AppPrefs(this@ZhizhiApp).pendingInstallApkPath
                    ?.let { runCatching { File(it).canonicalPath }.getOrNull() }
                val cutoffMs = System.currentTimeMillis() - 2L * 60L * 60L * 1000L
                updatesDir.listFiles()?.forEach { f ->
                    val canon = runCatching { f.canonicalPath }.getOrNull()
                    if (canon != null && canon == activePendingCanonical) return@forEach
                    if (f.lastModified() < cutoffMs) {
                        runCatching { f.deleteRecursively() }
                    }
                }
            }
        }
    }
}
