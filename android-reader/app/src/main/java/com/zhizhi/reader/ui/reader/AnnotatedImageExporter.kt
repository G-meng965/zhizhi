package com.zhizhi.reader.ui.reader

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.View
import android.view.Window
import androidx.core.content.FileProvider
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

data class SavedImageResult(
    val uri: Uri,
    val fileName: String,
    val locationLabel: String,
    val widthPx: Int,
    val heightPx: Int,
    val truncated: Boolean,
    val stagedFilePath: String? = null
)

data class LongCanvasSpec(
    val outWidthPx: Int,
    val outHeightPx: Int,
    val outputScale: Double,
    val truncated: Boolean
)

/**
 * Hardware-accurate annotated page image exporter (WebView + HTML highlights + SVG ink + fade trails).
 * - Uses PixelCopy (API 26+) so GPU-composited WebView layers never render blank.
 * - Never recycles PixelCopy target bitmaps until PixelCopy's async callback finishes.
 * - Enforces strict ARGB byte-budget bounds (<= 24 MiB stitched canvas) and streams PNG straight to disk/MediaStore.
 */
object AnnotatedImageExporter {
    const val MAX_SLICES = 8
    const val MAX_STITCHED_HEIGHT_PX = 8192
    const val MAX_LONG_WIDTH_PX = 1600
    const val MAX_STITCHED_BYTES = 24L * 1024L * 1024L
    const val EXPORT_CACHE_DIR = "exported-images"

    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    /**
     * Pure memory-budget calculator for multi-slice long-section capture.
     * Caps output width to [MAX_LONG_WIDTH_PX] on high-DPI tablets so 2560px screens still yield
     * crisp ~4000px stitched height without ever risking OOM.
     */
    fun computeLongCanvasSpec(
        sliceWidthPx: Int,
        sliceHeightPx: Int,
        rawTargetHeightPx: Int
    ): LongCanvasSpec {
        require(sliceWidthPx > 0 && sliceHeightPx > 0) { "截图尺寸无效" }
        val safeRawH = rawTargetHeightPx.coerceAtLeast(1)
        val outScale = if (sliceWidthPx > MAX_LONG_WIDTH_PX) {
            MAX_LONG_WIDTH_PX.toDouble() / sliceWidthPx.toDouble()
        } else {
            1.0
        }
        val outW = (sliceWidthPx * outScale).roundToInt().coerceAtLeast(1)
        val scaledTargetH = (safeRawH * outScale).roundToInt().coerceAtLeast(1)
        val maxHByBytes = (MAX_STITCHED_BYTES / (outW.toLong() * 4L)).toInt().coerceAtLeast(1024)
        val maxHBySlices = (sliceHeightPx.toDouble() * MAX_SLICES * outScale).roundToInt().coerceAtLeast(1)
        val hardCapH = minOf(MAX_STITCHED_HEIGHT_PX, maxHByBytes, maxHBySlices)
        val finalH = scaledTargetH.coerceAtMost(hardCapH).coerceAtLeast(1)
        return LongCanvasSpec(
            outWidthPx = outW,
            outHeightPx = finalH,
            outputScale = outScale,
            truncated = scaledTargetH > hardCapH
        )
    }

    suspend fun captureViewPixelCopy(window: Window, targetView: View): Bitmap {
        val decor = window.decorView
        val loc = IntArray(2)
        targetView.getLocationInWindow(loc)
        val left = loc[0].coerceIn(0, decor.width)
        val top = loc[1].coerceIn(0, decor.height)
        val right = (loc[0] + targetView.width).coerceIn(left, decor.width)
        val bottom = (loc[1] + targetView.height).coerceIn(top, decor.height)
        val w = right - left
        val h = bottom - top
        require(w > 0 && h > 0) { "阅读画布尺寸无效，无法截取图片" }

        val rect = Rect(left, top, right, bottom)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return suspendCancellableCoroutine { cont ->
            val cancelled = AtomicBoolean(false)
            // NEVER recycle bmp inside invokeOnCancellation while PixelCopy may still be writing asynchronously!
            // Instead mark cancelled and let the PixelCopy completion callback safely recycle bmp when done.
            cont.invokeOnCancellation {
                cancelled.set(true)
            }
            try {
                PixelCopy.request(
                    window,
                    rect,
                    bmp,
                    { result ->
                        if (result == PixelCopy.SUCCESS && !cancelled.get() && cont.isActive) {
                            cont.resume(bmp)
                        } else {
                            if (!bmp.isRecycled) runCatching { bmp.recycle() }
                            if (!cancelled.get() && cont.isActive) {
                                cont.resumeWithException(IllegalStateException("页面画面捕获失败 (code=$result)"))
                            }
                        }
                    },
                    Handler(Looper.getMainLooper())
                )
            } catch (t: Throwable) {
                if (!bmp.isRecycled) runCatching { bmp.recycle() }
                if (cont.isActive) cont.resumeWithException(t)
            }
        }
    }

    /**
     * Streams [bitmap] directly as PNG into system Gallery (Pictures/知枝/) via atomic MediaStore pending write
     * on API 29+, or into FileProvider-scoped cache/exported-images/ on API 26-28 without duplicating bytes in RAM.
     */
    fun saveBitmapAsPng(
        context: Context,
        bitmap: Bitmap,
        fileName: String,
        truncated: Boolean
    ): SavedImageResult {
        val baseName = if (fileName.endsWith(".png", ignoreCase = true)) {
            fileName.dropLast(4)
        } else {
            fileName
        }
        val uniqueSuffix = UUID.randomUUID().toString().take(4)
        val safeName = "${baseName}_$uniqueSuffix.png"
        val widthPx = bitmap.width
        val heightPx = bitmap.height

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/知枝")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法在系统相册创建图片文件")
            try {
                resolver.openOutputStream(uri)?.use { rawOut ->
                    BufferedOutputStream(rawOut, 32 * 1024).use { bos ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)) { "PNG 编码失败" }
                        bos.flush()
                    }
                } ?: throw IllegalStateException("无法写入相册图片流")
                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                val updated = resolver.update(uri, done, null, null)
                check(updated > 0) { "相册图片发布失败（状态未更新）" }
                return SavedImageResult(
                    uri = uri,
                    fileName = safeName,
                    locationLabel = "系统相册 / Pictures / 知枝 / $safeName",
                    widthPx = widthPx,
                    heightPx = heightPx,
                    truncated = truncated,
                    stagedFilePath = null
                )
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        }

        // API 26-28 fallback: stage atomically inside FileProvider-scoped cache/exported-images/
        // Create unique target BEFORE pruning older exports so shared URIs are never clobbered mid-flight.
        val dir = File(context.cacheDir, EXPORT_CACHE_DIR).apply { mkdirs() }
        val tmp = File(dir, "$safeName.tmp")
        val target = File(dir, safeName)
        try {
            BufferedOutputStream(FileOutputStream(tmp), 32 * 1024).use { bos ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)) { "PNG 编码失败" }
                bos.flush()
            }
            check(tmp.renameTo(target)) { "保存图片文件失败" }
            pruneOldCacheImages(dir, keepNewest = 8, protectedFile = target)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
        val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        return SavedImageResult(
            uri = shareUri,
            fileName = safeName,
            locationLabel = "已生成高清图片（可点击「另存到文件夹」或「分享图片」）",
            widthPx = widthPx,
            heightPx = heightPx,
            truncated = truncated,
            stagedFilePath = target.absolutePath
        )
    }

    fun isInsideExportCacheDir(context: Context, file: File): Boolean = runCatching {
        val base = File(context.cacheDir, EXPORT_CACHE_DIR).canonicalFile
        val target = file.canonicalFile
        target.parentFile == base && target.name.endsWith(".png", ignoreCase = true)
    }.getOrDefault(false)

    private fun pruneOldCacheImages(dir: File, keepNewest: Int, protectedFile: File) {
        val files = dir.listFiles { f ->
            f.isFile && f.name.endsWith(".png", ignoreCase = true) && f.absolutePath != protectedFile.absolutePath
        }?.sortedByDescending { it.lastModified() } ?: return
        val allowedOthers = (keepNewest - 1).coerceAtLeast(1)
        for (i in allowedOthers until files.size) {
            runCatching { files[i].delete() }
        }
    }

    /**
     * Composites a viewport slice into the target long bitmap using exact non-overlapping document bounds,
     * scaling cleanly when [outputScale] < 1.0 on ultra-high-DPI tablets.
     * Returns the exact number of destination pixels drawn along Y.
     */
    fun blitSlice(
        canvas: Canvas,
        slice: Bitmap,
        destY: Int,
        srcTopPx: Int,
        srcBottomPx: Int,
        dstWidthPx: Int = slice.width,
        maxDstRemainingPx: Int = Int.MAX_VALUE,
        outputScale: Double = 1.0
    ): Int {
        val clampedTop = srcTopPx.coerceIn(0, slice.height)
        val clampedBottom = srcBottomPx.coerceIn(clampedTop, slice.height)
        val srcBandH = clampedBottom - clampedTop
        if (srcBandH <= 0 || maxDstRemainingPx <= 0) return 0
        val desiredDstH = (srcBandH * outputScale).roundToInt().coerceAtLeast(1)
        val dstBandH = desiredDstH.coerceAtMost(maxDstRemainingPx)
        val effectiveSrcBottom = if (dstBandH < desiredDstH) {
            (clampedTop + (dstBandH / outputScale).roundToInt()).coerceIn(clampedTop + 1, clampedBottom)
        } else {
            clampedBottom
        }
        val srcRect = Rect(0, clampedTop, slice.width, effectiveSrcBottom)
        val dstRect = Rect(0, destY, dstWidthPx, destY + dstBandH)
        canvas.drawBitmap(slice, srcRect, dstRect, if (outputScale < 0.999) filterPaint else null)
        return dstBandH
    }
}
