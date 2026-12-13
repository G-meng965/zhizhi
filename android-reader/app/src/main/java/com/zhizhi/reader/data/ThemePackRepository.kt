package com.zhizhi.reader.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream

data class ThemePackInfo(
    val id: String,
    val name: String,
    val description: String = "",
    val author: String = "",
    val isBuiltIn: Boolean,
    val hasAppGrowth: Boolean = false,
    val hasAppIcons: Boolean = false
)

interface BuiltInThemeAssetProvider {
    fun readAssetBytes(themeId: String, relPath: String): ByteArray?
}

class AndroidBuiltInThemeAssetProvider(context: Context) : BuiltInThemeAssetProvider {
    private val assetManager = context.applicationContext.assets

    override fun readAssetBytes(themeId: String, relPath: String): ByteArray? {
        if (!ThemePackRepository.isSafeRelativePath(relPath)) return null
        return runCatching {
            assetManager.open("themes/$themeId/$relPath").use { it.readBytes() }
        }.getOrNull()
    }
}

class DirectoryBuiltInThemeAssetProvider(private val themesRoot: File) : BuiltInThemeAssetProvider {
    override fun readAssetBytes(themeId: String, relPath: String): ByteArray? {
        if (!ThemePackRepository.isSafeRelativePath(relPath)) return null
        val base = File(themesRoot, themeId).canonicalFile
        val target = File(base, relPath).canonicalFile
        if (!target.path.startsWith(base.path + File.separator) || !target.isFile) return null
        return runCatching { target.readBytes() }.getOrNull()
    }
}

/**
 * Pluggable offline Theme Pack repository (Slot Contract v1):
 * - Serves 3 built-in packs synced from `01_知枝工具包/assets/themes/` (the-tree default, sketch-board, editorial-ink)
 * - Supports importing, validating, switching, and deleting external `.zip` / `.zztheme.zip` packs
 * - Generates strict allowlist-validated override CSS for live zero-reload switching in WebView
 * - Supports optional C-class Android shell assets (`app.growth.stage0..3` & `app.icons.*`) with safe fallback
 */
class ThemePackRepository(
    private val customThemesDir: File,
    private val builtInProvider: BuiltInThemeAssetProvider
) {
    private val cssCache = ConcurrentHashMap<String, String>()
    private val bitmapCache = ConcurrentHashMap<String, Bitmap>()

    init {
        if (!customThemesDir.exists()) {
            customThemesDir.mkdirs()
        }
    }

    @Synchronized
    fun listThemes(): List<ThemePackInfo> {
        val out = ArrayList<ThemePackInfo>()
        for (id in BUILT_IN_IDS) {
            loadBuiltInInfo(id)?.let { out.add(it) }
        }
        val children = customThemesDir.listFiles() ?: emptyArray()
        val customs = ArrayList<ThemePackInfo>()
        for (dir in children) {
            if (!dir.isDirectory || !isValidThemeId(dir.name) || dir.name in RESERVED_IDS) continue
            loadCustomInfoLocked(dir)?.let { customs.add(it) }
        }
        customs.sortBy { it.name }
        out.addAll(customs)
        return out
    }

    @Synchronized
    fun getThemeInfo(themeId: String): ThemePackInfo? {
        if (themeId == BOOK_DEFAULT_ID) {
            return ThemePackInfo(
                id = BOOK_DEFAULT_ID,
                name = "跟随书本默认",
                description = "不覆写书内样式，保持每本手册构建时自带的皮肤",
                isBuiltIn = true
            )
        }
        if (themeId in BUILT_IN_IDS) return loadBuiltInInfo(themeId)
        if (!isValidThemeId(themeId) || themeId in RESERVED_IDS) return null
        val dir = AtomicFileStore.resolveSafeChild(customThemesDir, themeId)
        return if (dir.isDirectory) loadCustomInfoLocked(dir) else null
    }

    fun resolveEffectiveThemeId(requestedId: String?): String {
        val tid = requestedId?.trim().orEmpty()
        if (tid == BOOK_DEFAULT_ID) return BOOK_DEFAULT_ID
        if (tid.isBlank()) return DEFAULT_THEME_ID
        return if (getThemeInfo(tid) != null) tid else DEFAULT_THEME_ID
    }

    fun themeDisplayName(themeId: String?): String {
        val eff = resolveEffectiveThemeId(themeId)
        return getThemeInfo(eff)?.name ?: "彩铅水彩绘本包"
    }

    @Synchronized
    fun buildOverrideCss(requestedThemeId: String?): String {
        val tid = resolveEffectiveThemeId(requestedThemeId)
        if (tid == BOOK_DEFAULT_ID) return ""
        cssCache[tid]?.let { return it }

        val mf = loadManifestLocked(tid) ?: return ""
        val fallbackMf = if (tid == DEFAULT_THEME_ID) null else loadManifestLocked(DEFAULT_THEME_ID)
        val fallbackSlots = fallbackMf?.optJSONObject("slots")

        val lightDecls = ArrayList<String>()
        val darkDecls = ArrayList<String>()

        val tokensObj = mf.optJSONObject("tokens")
        collectTokenDecls(tokensObj?.optJSONObject("light"), lightDecls)
        collectTokenDecls(tokensObj?.optJSONObject("dark"), darkDecls)

        val b9 = mf.optJSONObject("box9Slice")
        val a3 = mf.optJSONObject("arrow3Slice")
        appendValidatedProp(lightDecls, "--box-9-slice", b9?.optString("slice", ""), CSS_SLICE_REGEX)
        appendValidatedProp(lightDecls, "--box-9-width", b9?.optString("width", ""), CSS_LENGTHS_REGEX)
        appendValidatedProp(lightDecls, "--box-9-bw", b9?.optString("borderWidth", ""), CSS_LENGTHS_REGEX)
        appendValidatedProp(lightDecls, "--arr-3-slice", a3?.optString("slice", ""), CSS_SLICE_REGEX)
        appendValidatedProp(lightDecls, "--arr-3-head", a3?.optString("headWidth", ""), CSS_SINGLE_LEN_REGEX)
        appendValidatedProp(lightDecls, "--arr-3-tail", a3?.optString("tailWidth", ""), CSS_SINGLE_LEN_REGEX)
        appendValidatedProp(lightDecls, "--arr-3-h", a3?.optString("height", ""), CSS_SINGLE_LEN_REGEX)

        val slotsObj = mf.optJSONObject("slots")
        val allSlotKeys = LinkedHashSet<String>()
        allSlotKeys.addAll(REQUIRED_SLOTS)
        if (slotsObj != null) {
            val extras = ArrayList<String>()
            val iter = slotsObj.keys()
            while (iter.hasNext()) {
                val k = iter.next()
                if (SLOT_KEY_REGEX.matches(k) && k !in allSlotKeys) extras.add(k)
            }
            extras.sort()
            allSlotKeys.addAll(extras)
        }

        val dedupVarByAssetKey = HashMap<String, String>()
        val missingBoxes = ArrayList<String>()
        for (slotKey in allSlotKeys) {
            val cssVar = "--slot-" + slotKey.replace(".", "-")
            var ownerTheme = tid
            var relPath = slotsObj?.optString(slotKey, "").orEmpty().trim()
            var bytes = if (relPath.isNotEmpty()) readThemeAssetBytesLocked(tid, relPath) else null

            if (bytes == null && fallbackSlots != null) {
                val fbRel = fallbackSlots.optString(slotKey, "").orEmpty().trim()
                if (fbRel.isNotEmpty()) {
                    val fbBytes = readThemeAssetBytesLocked(DEFAULT_THEME_ID, fbRel)
                    if (fbBytes != null) {
                        ownerTheme = DEFAULT_THEME_ID
                        relPath = fbRel
                        bytes = fbBytes
                    }
                }
            }

            if (bytes == null) {
                if (slotKey.startsWith("box.")) missingBoxes.add(slotKey.removePrefix("box."))
                continue
            }

            val ext = relPath.substringAfterLast('.', "").lowercase()
            if (ext == "svg" && isUnsafeSvgBytes(bytes)) continue

            val assetKey = "$ownerTheme::$relPath"
            val existingVar = dedupVarByAssetKey[assetKey]
            if (existingVar != null) {
                lightDecls.add("$cssVar:var($existingVar)")
            } else {
                val mime = when (ext) {
                    "svg" -> "image/svg+xml"
                    "webp" -> "image/webp"
                    else -> "image/png"
                }
                val b64 = Base64.getEncoder().encodeToString(bytes)
                lightDecls.add("""$cssVar:url("data:$mime;base64,$b64")""")
                dedupVarByAssetKey[assetKey] = cssVar
            }
        }

        val sb = StringBuilder()
        if (lightDecls.isNotEmpty()) {
            sb.append(":root{").append(lightDecls.joinToString(";")).append("}")
        }
        if (darkDecls.isNotEmpty()) {
            val dBody = darkDecls.joinToString(";")
            sb.append(":root[data-theme=\"dark\"]{").append(dBody).append("}")
            sb.append("@media (prefers-color-scheme:dark){:root:not([data-theme=\"light\"]){").append(dBody).append("}}")
        }
        if (missingBoxes.isNotEmpty()) {
            val sel = missingBoxes.joinToString(",") { ".slot-box.$it" }
            sb.append(sel)
                .append("{border-image:none;border:1.5px solid var(--line-strong);border-radius:12px;background:var(--paper-tint);padding:10px 14px}")
        }
        if (tid == "sketch-board") {
            sb.append(":root[data-theme=\"dark\"] .slot-box{border-style:dashed;border-radius:10px}")
            sb.append(":root[data-theme=\"dark\"] .zz-arr,:root[data-theme=\"dark\"] .zz-loop-art{filter:invert(.88)}")
            sb.append("@media (prefers-color-scheme:dark){")
            sb.append(":root:not([data-theme=\"light\"]) .slot-box{border-style:dashed;border-radius:10px}")
            sb.append(":root:not([data-theme=\"light\"]) .zz-arr,:root:not([data-theme=\"light\"]) .zz-loop-art{filter:invert(.88)}}")
        } else if (tid == "editorial-ink") {
            sb.append(":root[data-theme=\"dark\"] .slot-box{border-width:1.2px;border-radius:6px}")
            sb.append(":root[data-theme=\"dark\"] .zz-arr,:root[data-theme=\"dark\"] .zz-loop-art{filter:invert(.86)}")
            sb.append("@media (prefers-color-scheme:dark){")
            sb.append(":root:not([data-theme=\"light\"]) .slot-box{border-width:1.2px;border-radius:6px}")
            sb.append(":root:not([data-theme=\"light\"]) .zz-arr,:root:not([data-theme=\"light\"]) .zz-loop-art{filter:invert(.86)}}")
        }

        val css = sb.toString()
        cssCache[tid] = css
        return css
    }

    /**
     * Imports and validates an external `.zip` / `.zztheme.zip` theme pack atomically.
     * Supports both root-level `manifest.json` and single-folder-wrapped ZIP archives.
     */
    @Synchronized
    @Throws(IOException::class)
    fun importThemePackZip(zipBytes: ByteArray): ThemePackInfo {
        require(zipBytes.isNotEmpty()) { "主题包文件为空" }
        require(zipBytes.size <= MAX_ZIP_BYTES) { "主题包压缩文件超过上限（最大 8 MB）" }
        require(zipBytes.size >= 4 && zipBytes[0] == 0x50.toByte() && zipBytes[1] == 0x4B.toByte()) {
            "所选文件不是有效的 ZIP 主题包"
        }

        val rawEntries = LinkedHashMap<String, ByteArray>()
        var totalUncompressed = 0L

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val rawName = entry.name.replace('\\', '/').trimStart('/')
                if (rawName.isBlank() || entry.isDirectory || shouldIgnoreZipEntry(rawName)) {
                    zis.closeEntry()
                    continue
                }
                require(rawEntries.size < MAX_ENTRY_COUNT) { "主题包内文件数量超过上限（最多 $MAX_ENTRY_COUNT 个）" }
                require(isSafeRelativePath(rawName)) { "主题包包含非法路径：$rawName" }

                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var entrySize = 0L
                while (true) {
                    val n = zis.read(chunk)
                    if (n <= 0) break
                    entrySize += n
                    totalUncompressed += n
                    require(entrySize <= MAX_SINGLE_ASSET_BYTES) { "单张素材超过上限（2 MB）：$rawName" }
                    require(totalUncompressed <= MAX_UNCOMPRESSED_BYTES) { "主题包解压总大小超过上限（16 MB）" }
                    buf.write(chunk, 0, n)
                }
                rawEntries[rawName] = buf.toByteArray()
                zis.closeEntry()
            }
        }

        require(rawEntries.isNotEmpty()) { "主题包内没有有效文件" }

        // Auto-strip a single wrapping root folder (e.g. Windows right-click -> Compress folder)
        val normalizedEntries = stripSingleRootFolderIfNeeded(rawEntries)
        val manifestBytes = normalizedEntries["manifest.json"]
            ?: throw IllegalArgumentException("主题包缺少根目录 manifest.json")

        val manifestText = String(manifestBytes, StandardCharsets.UTF_8).removePrefix("\uFEFF")
        val mf = runCatching { JSONObject(manifestText) }.getOrNull()
            ?: throw IllegalArgumentException("manifest.json 不是有效的 JSON 对象")

        val schemaVer = mf.optInt("schemaVersion", 1)
        require(schemaVer == 1) { "不支持的主题包协议版本：schemaVersion=$schemaVer（当前仅支持 1）" }

        val themeId = mf.optString("themeId", "").trim()
        require(isValidThemeId(themeId)) { "themeId 格式无效（仅允许 2–48 位字母、数字、-、_）：$themeId" }
        require(themeId !in RESERVED_IDS) { "themeId「$themeId」与内置保留名称冲突，请改用自定义 ID" }

        val themeName = mf.optString("name", "").trim().take(40)
        require(themeName.isNotEmpty()) { "manifest.json 缺少有效的主题名称 name" }

        // Validate every asset file in the pack
        for ((rel, bytes) in normalizedEntries) {
            if (rel == "manifest.json") continue
            val ext = rel.substringAfterLast('.', "").lowercase()
            require(ext in ALLOWED_ASSET_EXTS) { "主题包包含不允许的文件类型：$rel（仅允许 PNG / SVG / WebP）" }
            if (ext == "svg") {
                require(!isUnsafeSvgBytes(bytes)) { "SVG 素材包含不安全脚本或外链，已拦截：$rel" }
            }
        }

        // Validate declarative CSS properties strictly
        validateManifestCssOrThrow(mf)

        // Ensure at least one valid book slot asset exists in the archive
        val slotsObj = mf.optJSONObject("slots")
            ?: throw IllegalArgumentException("manifest.json 缺少 slots 字段")
        var validSlotCount = 0
        val iter = slotsObj.keys()
        while (iter.hasNext()) {
            val k = iter.next()
            if (!SLOT_KEY_REGEX.matches(k)) continue
            val rel = slotsObj.optString(k, "").trim()
            if (rel.isEmpty()) continue
            require(isSafeRelativePath(rel)) { "slots.$k 路径非法：$rel" }
            require(normalizedEntries.containsKey(rel)) { "slots.$k 引用的素材文件不存在：$rel" }
            validSlotCount++
        }
        require(validSlotCount > 0) { "manifest.json 的 slots 中至少需要包含 1 项有效素材" }

        // Validate optional app.growth / app.icons references if present
        validateAppSectionRefs(mf.optJSONObject("app"), normalizedEntries)

        // Stage atomically and swap into customThemesDir/<themeId>
        val stageDir = File(customThemesDir, ".stage_${themeId}_${UUID.randomUUID().toString().take(8)}")
        val targetDir = AtomicFileStore.resolveSafeChild(customThemesDir, themeId)
        val backupDir = File(customThemesDir, ".bak_${themeId}_${UUID.randomUUID().toString().take(8)}")
        try {
            if (!stageDir.mkdirs()) throw IOException("无法创建主题暂存目录")
            for ((rel, bytes) in normalizedEntries) {
                val outFile = resolveSafeNestedFile(stageDir, rel)
                outFile.parentFile?.mkdirs()
                AtomicFileStore.writeBytesAtomic(outFile, bytes)
            }
            if (targetDir.exists()) {
                if (!targetDir.renameTo(backupDir)) {
                    AtomicFileStore.deleteRecursivelySafe(customThemesDir, targetDir)
                }
            }
            if (!stageDir.renameTo(targetDir)) {
                if (backupDir.exists() && !targetDir.exists()) backupDir.renameTo(targetDir)
                throw IOException("主题包落盘失败")
            }
            if (backupDir.exists()) {
                AtomicFileStore.deleteRecursivelySafe(customThemesDir, backupDir)
            }
        } catch (t: Throwable) {
            if (stageDir.exists()) runCatching { AtomicFileStore.deleteRecursivelySafe(customThemesDir, stageDir) }
            if (backupDir.exists() && !targetDir.exists()) runCatching { backupDir.renameTo(targetDir) }
            throw t
        }

        evictCachesFor(themeId)
        return loadCustomInfoLocked(targetDir)
            ?: throw IOException("主题包已写入但重新读取失败")
    }

    @Synchronized
    fun deleteCustomTheme(themeId: String): Boolean {
        if (!isValidThemeId(themeId) || themeId in RESERVED_IDS) return false
        val dir = AtomicFileStore.resolveSafeChild(customThemesDir, themeId)
        if (!dir.exists()) return false
        evictCachesFor(themeId)
        return AtomicFileStore.deleteRecursivelySafe(customThemesDir, dir)
    }

    /** Optional C-class custom bookshelf growth artwork (`stage0..stage3`), null -> fallback to built-in drawable. */
    fun loadAppGrowthBitmap(themeId: String?, stageIndex: Int): Bitmap? {
        val tid = resolveEffectiveThemeId(themeId)
        if (tid == BOOK_DEFAULT_ID || tid in BUILT_IN_IDS) return null
        val key = "growth|$tid|$stageIndex"
        bitmapCache[key]?.let { if (!it.isRecycled) return it }
        val mf = synchronized(this) { loadManifestLocked(tid) } ?: return null
        val rel = mf.optJSONObject("app")
            ?.optJSONObject("growth")
            ?.optString("stage${stageIndex.coerceIn(0, 3)}", "")
            ?.trim()
            .orEmpty()
        if (rel.isEmpty() || !isSafeRelativePath(rel)) return null
        val bytes = synchronized(this) { readThemeAssetBytesLocked(tid, rel) } ?: return null
        val bmp = decodeBoundedBitmap(bytes, maxDim = 384) ?: return null
        bitmapCache[key] = bmp
        return bmp
    }

    /** Optional C-class custom toolbar/bookshelf icon (`highlighter`, `pencil`, `eraser`, `undo`, `gear`, `import_sprout`). */
    fun loadAppIconBitmap(themeId: String?, iconSlot: String): Bitmap? {
        val tid = resolveEffectiveThemeId(themeId)
        if (tid == BOOK_DEFAULT_ID || tid in BUILT_IN_IDS) return null
        if (iconSlot !in ALLOWED_APP_ICONS) return null
        val key = "icon|$tid|$iconSlot"
        bitmapCache[key]?.let { if (!it.isRecycled) return it }
        val mf = synchronized(this) { loadManifestLocked(tid) } ?: return null
        val rel = mf.optJSONObject("app")
            ?.optJSONObject("icons")
            ?.optString(iconSlot, "")
            ?.trim()
            .orEmpty()
        if (rel.isEmpty() || !isSafeRelativePath(rel)) return null
        val bytes = synchronized(this) { readThemeAssetBytesLocked(tid, rel) } ?: return null
        val bmp = decodeBoundedBitmap(bytes, maxDim = 256) ?: return null
        bitmapCache[key] = bmp
        return bmp
    }

    private fun evictCachesFor(themeId: String) {
        cssCache.remove(themeId)
        val keys = bitmapCache.keys.filter { it.contains("|$themeId|") }
        for (k in keys) bitmapCache.remove(k)
    }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            val w = opts.outWidth
            val h = opts.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while ((w / sample) > maxDim || (h / sample) > maxDim) sample *= 2
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        }.getOrNull()
    }

    private fun loadBuiltInInfo(themeId: String): ThemePackInfo? {
        val mf = loadManifestLocked(themeId) ?: return null
        return ThemePackInfo(
            id = themeId,
            name = mf.optString("name", themeId).take(40),
            description = mf.optString("description", "").take(120),
            author = mf.optString("author", "知枝内置").take(40),
            isBuiltIn = true,
            hasAppGrowth = false,
            hasAppIcons = false
        )
    }

    private fun loadCustomInfoLocked(dir: File): ThemePackInfo? {
        val mf = loadManifestLocked(dir.name) ?: return null
        val appObj = mf.optJSONObject("app")
        val hasGrowth = appObj?.optJSONObject("growth")?.let { g ->
            (0..3).any { g.optString("stage$it", "").isNotBlank() }
        } ?: false
        val hasIcons = appObj?.optJSONObject("icons")?.let { ic ->
            ALLOWED_APP_ICONS.any { ic.optString(it, "").isNotBlank() }
        } ?: false
        return ThemePackInfo(
            id = dir.name,
            name = mf.optString("name", dir.name).take(40),
            description = mf.optString("description", "").take(120),
            author = mf.optString("author", "自导入主题").take(40),
            isBuiltIn = false,
            hasAppGrowth = hasGrowth,
            hasAppIcons = hasIcons
        )
    }

    private fun loadManifestLocked(themeId: String): JSONObject? {
        val bytes = readThemeAssetBytesLocked(themeId, "manifest.json") ?: return null
        val text = String(bytes, StandardCharsets.UTF_8).removePrefix("\uFEFF")
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private fun readThemeAssetBytesLocked(themeId: String, relPath: String): ByteArray? {
        if (!isSafeRelativePath(relPath)) return null
        if (themeId in BUILT_IN_IDS) {
            return builtInProvider.readAssetBytes(themeId, relPath)
        }
        if (!isValidThemeId(themeId) || themeId in RESERVED_IDS) return null
        val dir = AtomicFileStore.resolveSafeChild(customThemesDir, themeId)
        if (!dir.isDirectory) return null
        val f = runCatching { resolveSafeNestedFile(dir, relPath) }.getOrNull() ?: return null
        if (!f.isFile || f.length() > MAX_SINGLE_ASSET_BYTES) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    private fun collectTokenDecls(obj: JSONObject?, out: MutableList<String>) {
        if (obj == null) return
        val iter = obj.keys()
        while (iter.hasNext()) {
            val k = iter.next()
            val v = obj.optString(k, "").trim()
            if (v.isEmpty()) continue
            if (k in ALLOWED_COLOR_TOKENS && CSS_COLOR_REGEX.matches(v)) {
                out.add("$k:$v")
            } else if (k in ALLOWED_LEN_TOKENS && CSS_SINGLE_LEN_REGEX.matches(v)) {
                out.add("$k:$v")
            }
        }
    }

    private fun appendValidatedProp(out: MutableList<String>, prop: String, raw: String?, regex: Regex) {
        val v = raw?.trim().orEmpty()
        if (v.isNotEmpty() && regex.matches(v)) {
            out.add("$prop:$v")
        }
    }

    private fun validateManifestCssOrThrow(mf: JSONObject) {
        val b9 = mf.optJSONObject("box9Slice")
        if (b9 != null) {
            checkOptRegex(b9.optString("slice", ""), CSS_SLICE_REGEX, "box9Slice.slice")
            checkOptRegex(b9.optString("width", ""), CSS_LENGTHS_REGEX, "box9Slice.width")
            checkOptRegex(b9.optString("borderWidth", ""), CSS_LENGTHS_REGEX, "box9Slice.borderWidth")
        }
        val a3 = mf.optJSONObject("arrow3Slice")
        if (a3 != null) {
            checkOptRegex(a3.optString("slice", ""), CSS_SLICE_REGEX, "arrow3Slice.slice")
            checkOptRegex(a3.optString("headWidth", ""), CSS_SINGLE_LEN_REGEX, "arrow3Slice.headWidth")
            checkOptRegex(a3.optString("tailWidth", ""), CSS_SINGLE_LEN_REGEX, "arrow3Slice.tailWidth")
            checkOptRegex(a3.optString("height", ""), CSS_SINGLE_LEN_REGEX, "arrow3Slice.height")
        }
        val tokens = mf.optJSONObject("tokens")
        if (tokens != null) {
            for (groupName in listOf("light", "dark")) {
                val bucket = tokens.optJSONObject(groupName) ?: continue
                val iter = bucket.keys()
                while (iter.hasNext()) {
                    val k = iter.next()
                    val v = bucket.optString(k, "").trim()
                    if (v.isEmpty()) continue
                    if (k in ALLOWED_COLOR_TOKENS) {
                        require(CSS_COLOR_REGEX.matches(v)) { "tokens.$groupName.$k 颜色值非法：$v" }
                    } else if (k in ALLOWED_LEN_TOKENS) {
                        require(CSS_SINGLE_LEN_REGEX.matches(v)) { "tokens.$groupName.$k 尺寸值非法：$v" }
                    } else {
                        throw IllegalArgumentException("tokens.$groupName 包含不在白名单内的变量：$k")
                    }
                }
            }
        }
    }

    private fun validateAppSectionRefs(appObj: JSONObject?, entries: Map<String, ByteArray>) {
        if (appObj == null) return
        val growth = appObj.optJSONObject("growth")
        if (growth != null) {
            for (i in 0..3) {
                val rel = growth.optString("stage$i", "").trim()
                if (rel.isEmpty()) continue
                require(isSafeRelativePath(rel)) { "app.growth.stage$i 路径非法：$rel" }
                require(entries.containsKey(rel)) { "app.growth.stage$i 指向的文件不存在：$rel" }
                val ext = rel.substringAfterLast('.', "").lowercase()
                require(ext == "png" || ext == "webp") { "app.growth.stage$i 仅支持 PNG/WebP 位图：$rel" }
            }
        }
        val icons = appObj.optJSONObject("icons")
        if (icons != null) {
            val iter = icons.keys()
            while (iter.hasNext()) {
                val k = iter.next()
                if (k !in ALLOWED_APP_ICONS) continue
                val rel = icons.optString(k, "").trim()
                if (rel.isEmpty()) continue
                require(isSafeRelativePath(rel)) { "app.icons.$k 路径非法：$rel" }
                require(entries.containsKey(rel)) { "app.icons.$k 指向的文件不存在：$rel" }
                val ext = rel.substringAfterLast('.', "").lowercase()
                require(ext == "png" || ext == "webp") { "app.icons.$k 仅支持 PNG/WebP 位图：$rel" }
            }
        }
    }

    private fun checkOptRegex(raw: String, regex: Regex, label: String) {
        val v = raw.trim()
        if (v.isNotEmpty()) {
            require(regex.matches(v)) { "$label 含有非法 CSS 值：$v" }
        }
    }

    private fun stripSingleRootFolderIfNeeded(entries: Map<String, ByteArray>): Map<String, ByteArray> {
        if (entries.containsKey("manifest.json")) return entries
        val prefixes = entries.keys.map { it.substringBefore('/', "") }.toSet()
        if (prefixes.size == 1 && prefixes.first().isNotEmpty()) {
            val prefix = prefixes.first() + "/"
            if (entries.containsKey(prefix + "manifest.json")) {
                val stripped = LinkedHashMap<String, ByteArray>(entries.size)
                for ((k, v) in entries) {
                    val clean = k.removePrefix(prefix)
                    if (clean.isNotEmpty()) {
                        require(isSafeRelativePath(clean)) { "解包后路径非法：$clean" }
                        stripped[clean] = v
                    }
                }
                return stripped
            }
        }
        return entries
    }

    private fun shouldIgnoreZipEntry(path: String): Boolean {
        val segs = path.split('/')
        return segs.any { it == "__MACOSX" || it == ".DS_Store" || it.startsWith("._") }
    }

    private fun resolveSafeNestedFile(baseDir: File, relPath: String): File {
        require(isSafeRelativePath(relPath)) { "非法相对路径：$relPath" }
        val baseCanon = baseDir.canonicalFile
        val target = File(baseCanon, relPath).canonicalFile
        require(target.path.startsWith(baseCanon.path + File.separator)) { "路径越界：$relPath" }
        return target
    }

    companion object {
        const val DEFAULT_THEME_ID = "the-tree"
        const val BOOK_DEFAULT_ID = "book-default"
        val BUILT_IN_IDS = listOf("the-tree", "sketch-board", "editorial-ink")
        private val RESERVED_IDS = setOf(BOOK_DEFAULT_ID, "the-tree", "sketch-board", "editorial-ink")

        const val MAX_ZIP_BYTES = 8 * 1024 * 1024
        const val MAX_UNCOMPRESSED_BYTES = 16 * 1024 * 1024L
        const val MAX_SINGLE_ASSET_BYTES = 2 * 1024 * 1024L
        const val MAX_ENTRY_COUNT = 40

        private val THEME_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{1,47}$")
        private val SLOT_KEY_REGEX = Regex("^[a-z0-9._-]{2,40}$")
        private val PATH_SEG_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")

        private val CSS_COLOR_REGEX = Regex(
            """^(?:#(?:[0-9A-Fa-f]{3}|[0-9A-Fa-f]{4}|[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})|(?:rgb|hsl)a?\(\s*[0-9.,%\s/+-]+\s*\)|[A-Za-z]{3,24})$"""
        )
        private val CSS_SLICE_REGEX = Regex(
            """^(?:\d+(?:\.\d+)?%?(?:\s+\d+(?:\.\d+)?%?){0,3})(?:\s+fill)?$"""
        )
        private val CSS_LENGTHS_REGEX = Regex(
            """^(?:\d+(?:\.\d+)?(?:px|em|rem|%))(?:\s+\d+(?:\.\d+)?(?:px|em|rem|%)){0,3}$"""
        )
        private val CSS_SINGLE_LEN_REGEX = Regex("""^\d+(?:\.\d+)?(?:px|em|rem|%)$""")
        private val SVG_SAFE_NS_REGEX = Regex(
            """\bxmlns(?::xlink)?\s*=\s*(?:"https?://www\.w3\.org/(?:2000/svg|1999/xlink)"|'https?://www\.w3\.org/(?:2000/svg|1999/xlink)')""",
            RegexOption.IGNORE_CASE
        )
        private val UNSAFE_SVG_REGEX = Regex(
            """<\s*script\b|<\s*foreignObject\b|\bon[a-z]+\s*=|javascript:|https?://""",
            RegexOption.IGNORE_CASE
        )

        private val ALLOWED_ASSET_EXTS = setOf("png", "svg", "webp")
        private val ALLOWED_APP_ICONS = setOf(
            "highlighter", "pencil", "eraser", "undo", "gear", "import_sprout", "theme", "toc"
        )
        private val REQUIRED_SLOTS = listOf(
            "box.sage", "box.sky", "box.honey", "box.coral", "box.wood", "box.lavender",
            "arrow.sage", "arrow.sky", "arrow.honey", "arrow.coral", "arrow.wood", "arrow.loop"
        )
        private val ALLOWED_COLOR_TOKENS = setOf(
            "--bg", "--surface", "--paper-tint", "--paper-deep", "--line", "--line-strong",
            "--text", "--text-strong", "--muted", "--accent", "--head-unit", "--accent-tint",
            "--on-accent", "--sem-c", "--sem-n", "--sem-k", "--sem-f",
            "--green", "--green-tint", "--green-line",
            "--warn", "--warn-tint", "--warn-line",
            "--purple", "--purple-tint", "--purple-line",
            "--mark"
        )
        private val ALLOWED_LEN_TOKENS = setOf("--radius")

        fun isValidThemeId(id: String): Boolean = THEME_ID_REGEX.matches(id)

        fun isSafeRelativePath(relPath: String): Boolean {
            if (relPath.isBlank() || relPath.startsWith("/") || relPath.contains('\\') || relPath.contains(':')) {
                return false
            }
            val segs = relPath.split('/')
            if (segs.isEmpty() || segs.size > 4) return false
            return segs.all { it != "." && it != ".." && PATH_SEG_REGEX.matches(it) }
        }

        fun isUnsafeSvgBytes(bytes: ByteArray): Boolean {
            val cleaned = SVG_SAFE_NS_REGEX.replace(String(bytes, StandardCharsets.UTF_8), "")
            return UNSAFE_SVG_REGEX.containsMatchIn(cleaned)
        }
    }
}
