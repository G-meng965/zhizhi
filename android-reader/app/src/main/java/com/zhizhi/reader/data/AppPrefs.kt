package com.zhizhi.reader.data

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate

class AppPrefs(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("zhizhi_reader_prefs", Context.MODE_PRIVATE)

    var themeMode: String
        get() = prefs.getString("theme_mode", "system") ?: "system"
        set(value) { prefs.edit().putString("theme_mode", value).apply() }

    var sampleSeeded: Boolean
        get() = prefs.getBoolean("sample_seeded_v1", false)
        set(value) { prefs.edit().putBoolean("sample_seeded_v1", value).apply() }

    var highlightColor: String
        get() = prefs.getString("hl_color", "yellow") ?: "yellow"
        set(value) { prefs.edit().putString("hl_color", value).apply() }

    var highlightStyle: String
        get() = prefs.getString("hl_style", "highlight") ?: "highlight"
        set(value) { prefs.edit().putString("hl_style", value).apply() }

    /** Distraction-free highlighter behavior: "fade" (跟读渐隐光带, default) | "keep" (淡色留痕) */
    var highlightBehavior: String
        get() = prefs.getString("hl_behavior", "fade") ?: "fade"
        set(value) { prefs.edit().putString("hl_behavior", value).apply() }

    var inkColor: String
        get() = prefs.getString("ink_color", "red") ?: "red"
        set(value) { prefs.edit().putString("ink_color", value).apply() }

    var inkWidth: Float
        get() = prefs.getFloat("ink_width", 2.6f)
        set(value) { prefs.edit().putFloat("ink_width", value).apply() }

    /** Stroke smoothing mode: "off" (原笔迹) | "light" (1€ 轻度稳笔, default) | "strong" (强平滑圈画) */
    var inkSmooth: String
        get() {
            val raw = prefs.getString("ink_smooth", "light") ?: "light"
            return if (raw in VALID_INK_SMOOTH) raw else "light"
        }
        set(value) {
            val clean = if (value in VALID_INK_SMOOTH) value else "light"
            prefs.edit().putString("ink_smooth", clean).apply()
        }

    /** Unified 2-way markup persistence switch: false = 涂画后不消失（留痕，默认）; true = 涂画后自动消失（渐隐） */
    var markupFadeMode: Boolean
        get() = prefs.getBoolean("markup_fade_mode", false)
        set(value) { prefs.edit().putBoolean("markup_fade_mode", value).apply() }

    /** Independent highlighter input mode in fade mode: "free" (自由涂画, default) | "text" (选字高亮渐隐) */
    var hlFadeInputMode: String
        get() {
            val raw = prefs.getString("hl_fade_input", "free") ?: "free"
            return if (raw in VALID_HL_INPUT_MODES) raw else "free"
        }
        set(value) {
            val clean = if (value in VALID_HL_INPUT_MODES) value else "free"
            prefs.edit().putString("hl_fade_input", clean).apply()
        }

    /** Independent highlighter input mode in keep mode: "text" (选字高亮留痕, default) | "free" (自由涂画留痕) */
    var hlKeepInputMode: String
        get() {
            val raw = prefs.getString("hl_keep_input", "text") ?: "text"
            return if (raw in VALID_HL_INPUT_MODES) raw else "text"
        }
        set(value) {
            val clean = if (value in VALID_HL_INPUT_MODES) value else "text"
            prefs.edit().putString("hl_keep_input", clean).apply()
        }

    /** Pluggable reader theme pack ID: default "the-tree" (彩铅绘本), "sketch-board", "editorial-ink", "book-default", or imported custom ID */
    var themePackId: String
        get() = prefs.getString("theme_pack_id", "the-tree")?.takeIf { it.isNotBlank() } ?: "the-tree"
        set(value) {
            val clean = value.trim().ifBlank { "the-tree" }
            prefs.edit().putString("theme_pack_id", clean).apply()
        }

    /** Bookshelf growth emblem candidate: "A" (小种子) | "B" (压花叶脉) | "C" (日系斜枝开花, default) */
    var growthStyle: String
        get() {
            val raw = prefs.getString("growth_style", "C") ?: "C"
            return if (raw in VALID_GROWTH_STYLES) raw else "C"
        }
        set(value) {
            val clean = if (value in VALID_GROWTH_STYLES) value else "C"
            prefs.edit().putString("growth_style", clean).apply()
        }

    var touchMarkupEnabled: Boolean
        get() = prefs.getBoolean("touch_markup", false)
        set(value) { prefs.edit().putBoolean("touch_markup", value).apply() }

    /** Survives process recreation while user grants unknown-app-sources permission so ZhizhiApp never deletes it. */
    var pendingInstallApkPath: String?
        get() = prefs.getString("pending_install_apk_path", null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove("pending_install_apk_path").apply()
            } else {
                prefs.edit().putString("pending_install_apk_path", value).apply()
            }
        }

    fun applyNightMode() {
        val mode = when (themeMode) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(mode)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val uiMode = appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
                val sysMode = when (themeMode) {
                    "light" -> UiModeManager.MODE_NIGHT_NO
                    "dark" -> UiModeManager.MODE_NIGHT_YES
                    else -> UiModeManager.MODE_NIGHT_AUTO
                }
                uiMode?.setApplicationNightMode(sysMode)
            }
        }
    }

    companion object {
        private val VALID_INK_SMOOTH = setOf("off", "light", "strong")
        private val VALID_GROWTH_STYLES = setOf("A", "B", "C")
        private val VALID_HL_INPUT_MODES = setOf("free", "text")
    }
}
