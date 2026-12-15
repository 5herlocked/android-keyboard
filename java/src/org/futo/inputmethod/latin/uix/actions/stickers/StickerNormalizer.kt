package org.futo.inputmethod.latin.uix.actions.stickers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.os.Build
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val STICKER_CANVAS_SIZE = 512
const val STICKER_THUMB_SIZE = 192
const val MAX_ANIMATED_GIF_BYTES = 4L * 1024L * 1024L
const val MAX_ANIMATED_CANVAS_SIZE = 1024
const val DEFAULT_WHITE_OUTLINE_PX = 14

private const val EDT_INF = 1e12f
private const val OUTLINE_ALPHA_THRESHOLD = 128

data class FitRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

data class NormalizedSticker(
    val bytes: ByteArray,
    val thumbBytes: ByteArray,
    val mimeType: String,
    val extension: String,
    val isAnimated: Boolean,
    val hasOutline: Boolean = false,
    val width: Int = STICKER_CANVAS_SIZE,
    val height: Int = STICKER_CANVAS_SIZE,
    val wasFlattenedAnimation: Boolean = false
)

internal fun replaceFileAtomically(src: File, dst: File) {
    if (!src.renameTo(dst)) {
        src.copyTo(dst, overwrite = true)
        src.delete()
    }
}

internal fun writeBytesDurably(target: File, bytes: ByteArray) {
    FileOutputStream(target).use { out ->
        out.write(bytes)
        out.flush()
        try {
            out.fd.sync()
        } catch (_: Exception) {
            // Best-effort fsync
        }
    }
}

object StickerNormalizer {
    private val LOSSY_QUALITIES = intArrayOf(92, 85, 75, 65, 55, 45, 35)

    private data class DecodedBitmap(
        val bitmap: Bitmap,
        val mimeType: String?
    )

    fun computeFitRect(
        srcWidth: Int,
        srcHeight: Int,
        canvasSize: Int = STICKER_CANVAS_SIZE,
        paddingPx: Int = 0
    ): FitRect {
        require(srcWidth > 0 && srcHeight > 0) { "Source dimensions must be positive: ${srcWidth}x$srcHeight" }
        require(canvasSize > 0) { "Canvas size must be positive: $canvasSize" }
        require(paddingPx >= 0 && paddingPx * 2 < canvasSize) {
            "Invalid paddingPx=$paddingPx for canvasSize=$canvasSize"
        }

        val available = canvasSize - paddingPx * 2
        val scale = minOf(
            1.0f,
            available.toFloat() / srcWidth.toFloat(),
            available.toFloat() / srcHeight.toFloat()
        )
        val dstWidth = (srcWidth * scale).roundToInt().coerceIn(1, available)
        val dstHeight = (srcHeight * scale).roundToInt().coerceIn(1, available)
        val left = paddingPx + (available - dstWidth) / 2
        val top = paddingPx + (available - dstHeight) / 2
        return FitRect(
            left = left,
            top = top,
            right = left + dstWidth,
            bottom = top + dstHeight
        )
    }

    internal fun shouldApplyManualExifOrientation(decodedMimeType: String?): Boolean {
        return when (decodedMimeType?.trim()?.lowercase(Locale.ROOT)) {
            "image/jpeg", "image/jpg", "image/webp", "image/png", "image/x-adobe-dng" -> true
            else -> false
        }
    }

    fun hasSignificantTransparency(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || !bitmap.hasAlpha()) return false
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return hasSignificantTransparency(pixels, w, h)
    }

    internal fun hasSignificantTransparency(pixels: IntArray, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return false

        val borderStep = maxOf(1, maxOf(width, height) / 64)
        var borderTotal = 0
        var borderTransparent = 0

        var x = 0
        while (x < width) {
            borderTotal += 2
            if (((pixels[x] ushr 24) and 0xFF) < OUTLINE_ALPHA_THRESHOLD) borderTransparent++
            if (((pixels[(height - 1) * width + x] ushr 24) and 0xFF) < OUTLINE_ALPHA_THRESHOLD) borderTransparent++
            x += borderStep
        }
        var y = 0
        while (y < height) {
            borderTotal += 2
            if (((pixels[y * width] ushr 24) and 0xFF) < OUTLINE_ALPHA_THRESHOLD) borderTransparent++
            if (((pixels[y * width + (width - 1)] ushr 24) and 0xFF) < OUTLINE_ALPHA_THRESHOLD) borderTransparent++
            y += borderStep
        }

        val gridStepX = maxOf(1, width / 24)
        val gridStepY = maxOf(1, height / 24)
        var gridTotal = 0
        var gridTransparent = 0
        var hasOpaque = false

        var gy = 0
        while (gy < height) {
            val rowOffset = gy * width
            var gx = 0
            while (gx < width) {
                val alpha = (pixels[rowOffset + gx] ushr 24) and 0xFF
                gridTotal++
                if (alpha < OUTLINE_ALPHA_THRESHOLD) {
                    gridTransparent++
                } else {
                    hasOpaque = true
                }
                gx += gridStepX
            }
            gy += gridStepY
        }

        if (!hasOpaque) return false
        val borderRatio = if (borderTotal > 0) borderTransparent.toFloat() / borderTotal else 0f
        val gridRatio = if (gridTotal > 0) gridTransparent.toFloat() / gridTotal else 0f
        return (borderRatio >= 0.35f && gridRatio >= 0.08f) || gridRatio >= 0.15f
    }

    fun applyWhiteOutline(source: Bitmap, strokePx: Int = DEFAULT_WHITE_OUTLINE_PX): Bitmap {
        require(strokePx > 0) { "strokePx must be positive: $strokePx" }
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        val distSq = computeAlphaDistanceSquared(pixels, w, h)
        val outlinePixels = IntArray(w * h)
        val outerRadius = strokePx.toFloat() + 0.5f
        val outerRadiusSq = outerRadius * outerRadius

        for (i in 0 until w * h) {
            val d2 = distSq[i]
            if (d2 <= outerRadiusSq) {
                val d = sqrt(d2)
                val edgeAlpha = ((outerRadius - d).coerceIn(0f, 1f) * 255f).roundToInt()
                if (edgeAlpha > 0) {
                    outlinePixels[i] = (edgeAlpha shl 24) or 0x00FFFFFF
                }
            }
        }

        val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        output.setPixels(outlinePixels, 0, w, 0, 0, w, h)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, 0f, 0f, paint)
        return output
    }

    internal fun computeAlphaDistanceSquared(pixels: IntArray, width: Int, height: Int): FloatArray {
        val grid = FloatArray(width * height) { i ->
            val alpha = (pixels[i] ushr 24) and 0xFF
            if (alpha >= OUTLINE_ALPHA_THRESHOLD) 0f else EDT_INF
        }

        val maxDim = maxOf(width, height)
        val f = FloatArray(maxDim)
        val d = FloatArray(maxDim)
        val v = IntArray(maxDim)
        val z = FloatArray(maxDim + 1)

        // Row pass
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                f[x] = grid[rowOffset + x]
            }
            distanceTransform1D(f, width, d, v, z)
            for (x in 0 until width) {
                grid[rowOffset + x] = d[x]
            }
        }

        // Column pass
        for (x in 0 until width) {
            for (y in 0 until height) {
                f[y] = grid[y * width + x]
            }
            distanceTransform1D(f, height, d, v, z)
            for (y in 0 until height) {
                grid[y * width + x] = d[y]
            }
        }

        return grid
    }

    internal fun distanceTransform1D(
        f: FloatArray,
        n: Int,
        out: FloatArray,
        v: IntArray,
        z: FloatArray
    ) {
        if (n <= 0) return
        var k = 0
        v[0] = 0
        z[0] = Float.NEGATIVE_INFINITY
        z[1] = Float.POSITIVE_INFINITY

        for (q in 1 until n) {
            val fq = f[q]
            if (fq >= EDT_INF) continue
            while (true) {
                val r = v[k]
                val fr = f[r]
                if (fr >= EDT_INF) {
                    v[k] = q
                    z[k] = Float.NEGATIVE_INFINITY
                    z[k + 1] = Float.POSITIVE_INFINITY
                    break
                }
                val s = ((fq + q * q) - (fr + r * r)) / (2f * (q - r))
                if (s <= z[k]) {
                    k--
                } else {
                    k++
                    v[k] = q
                    z[k] = s
                    z[k + 1] = Float.POSITIVE_INFINITY
                    break
                }
            }
        }

        if (f[v[0]] >= EDT_INF) {
            for (q in 0 until n) out[q] = EDT_INF
            return
        }

        k = 0
        for (q in 0 until n) {
            while (z[k + 1] < q) {
                k++
            }
            val dq = q - v[k]
            out[q] = dq * dq + f[v[k]]
        }
    }

    internal fun isAnimatedGif(bytes: ByteArray): Boolean {
        if (bytes.size < 14) return false
        if (!hasGifHeader(bytes)) return false

        var pos = 6
        if (pos + 7 > bytes.size) return false
        val lsdPacked = bytes[pos + 4].toInt() and 0xFF
        pos += 7
        if ((lsdPacked and 0x80) != 0) {
            val gctSize = 3 * (1 shl ((lsdPacked and 0x07) + 1))
            pos += gctSize
        }

        var frameCount = 0
        while (pos < bytes.size) {
            when (bytes[pos].toInt() and 0xFF) {
                0x2C -> { // Image Descriptor
                    frameCount++
                    if (frameCount >= 2) return true
                    if (pos + 10 > bytes.size) return false
                    val packed = bytes[pos + 9].toInt() and 0xFF
                    pos += 10
                    if ((packed and 0x80) != 0) {
                        val lctSize = 3 * (1 shl ((packed and 0x07) + 1))
                        pos += lctSize
                    }
                    if (pos >= bytes.size) return false
                    pos += 1
                    pos = skipGifSubBlocks(bytes, pos)
                }
                0x21 -> { // Extension block
                    if (pos + 2 > bytes.size) return false
                    pos += 2
                    pos = skipGifSubBlocks(bytes, pos)
                }
                0x3B -> break // Trailer
                else -> break
            }
        }
        return frameCount >= 2
    }

    private fun hasGifHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 6) return false
        val isGif87a = bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte() &&
            bytes[4] == '7'.code.toByte() && bytes[5] == 'a'.code.toByte()
        val isGif89a = bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte() &&
            bytes[4] == '9'.code.toByte() && bytes[5] == 'a'.code.toByte()
        return isGif87a || isGif89a
    }

    internal fun parseGifLogicalScreenSize(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 10 || !hasGifHeader(bytes)) return null
        val w = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
        val h = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
        if (w <= 0 || h <= 0) return null
        return w to h
    }

    private fun skipGifSubBlocks(bytes: ByteArray, start: Int): Int {
        var pos = start
        while (pos < bytes.size) {
            val blockSize = bytes[pos].toInt() and 0xFF
            pos += 1
            if (blockSize == 0) return pos
            if (pos + blockSize > bytes.size) return bytes.size
            pos += blockSize
        }
        return pos
    }

    private fun hasRiffWebPHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        return bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
    }

    internal fun isAnimatedWebP(bytes: ByteArray): Boolean {
        if (!hasRiffWebPHeader(bytes)) return false

        var anmfCount = 0
        var pos = 12L
        val totalLen = bytes.size.toLong()
        while (pos + 8L <= totalLen) {
            val p = pos.toInt()
            val c0 = bytes[p].toInt() and 0xFF
            val c1 = bytes[p + 1].toInt() and 0xFF
            val c2 = bytes[p + 2].toInt() and 0xFF
            val c3 = bytes[p + 3].toInt() and 0xFF
            val chunkSizeU = (bytes[p + 4].toLong() and 0xFFL) or
                ((bytes[p + 5].toLong() and 0xFFL) shl 8) or
                ((bytes[p + 6].toLong() and 0xFFL) shl 16) or
                ((bytes[p + 7].toLong() and 0xFFL) shl 24)
            val dataStart = pos + 8L
            if (chunkSizeU > totalLen - dataStart) break

            val isAnmf = c0 == 'A'.code && c1 == 'N'.code && c2 == 'M'.code && c3 == 'F'.code
            if (isAnmf) {
                anmfCount++
                if (anmfCount >= 2) return true
            }

            val paddedSize = chunkSizeU + (chunkSizeU and 1L)
            pos = dataStart + paddedSize
        }
        return false
    }

    internal fun parseWebPCanvasSize(bytes: ByteArray): Pair<Int, Int>? {
        if (!hasRiffWebPHeader(bytes)) return null
        var pos = 12L
        val totalLen = bytes.size.toLong()
        while (pos + 8L <= totalLen) {
            val p = pos.toInt()
            val c0 = bytes[p].toInt() and 0xFF
            val c1 = bytes[p + 1].toInt() and 0xFF
            val c2 = bytes[p + 2].toInt() and 0xFF
            val c3 = bytes[p + 3].toInt() and 0xFF
            val chunkSizeU = (bytes[p + 4].toLong() and 0xFFL) or
                ((bytes[p + 5].toLong() and 0xFFL) shl 8) or
                ((bytes[p + 6].toLong() and 0xFFL) shl 16) or
                ((bytes[p + 7].toLong() and 0xFFL) shl 24)
            val dataStart = pos + 8L
            if (chunkSizeU > totalLen - dataStart) break

            val isVp8x = c0 == 'V'.code && c1 == 'P'.code && c2 == '8'.code && c3 == 'X'.code
            if (isVp8x && chunkSizeU >= 10L) {
                val d = dataStart.toInt()
                val wMinus1 = (bytes[d + 4].toInt() and 0xFF) or
                    ((bytes[d + 5].toInt() and 0xFF) shl 8) or
                    ((bytes[d + 6].toInt() and 0xFF) shl 16)
                val hMinus1 = (bytes[d + 7].toInt() and 0xFF) or
                    ((bytes[d + 8].toInt() and 0xFF) shl 8) or
                    ((bytes[d + 9].toInt() and 0xFF) shl 16)
                val w = wMinus1 + 1
                val h = hMinus1 + 1
                if (w > 0 && h > 0) return w to h
            }

            val paddedSize = chunkSizeU + (chunkSizeU and 1L)
            pos = dataStart + paddedSize
        }
        return null
    }

    internal fun isAnimatedCanvasWithinCap(width: Int, height: Int): Boolean {
        return width in 1..MAX_ANIMATED_CANVAS_SIZE && height in 1..MAX_ANIMATED_CANVAS_SIZE
    }

    fun normalizeImage(
        inputBytes: ByteArray,
        addWhiteOutline: Boolean = false
    ): NormalizedSticker? {
        if (inputBytes.isEmpty()) return null

        val animatedWebp = isAnimatedWebP(inputBytes)
        val animatedGif = !animatedWebp && isAnimatedGif(inputBytes)
        val isAnimatedInput = animatedWebp || animatedGif
        val animatedByteCap = if (animatedWebp) MAX_ANIMATED_WASTICKER_BYTES else MAX_ANIMATED_GIF_BYTES

        if (isAnimatedInput && inputBytes.size.toLong() <= animatedByteCap) {
            val headerDims = if (animatedWebp) {
                parseWebPCanvasSize(inputBytes)
            } else {
                parseGifLogicalScreenSize(inputBytes)
            }
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size, boundsOpts)
            val canvasW = maxOf(headerDims?.first ?: 0, boundsOpts.outWidth.coerceAtLeast(0))
            val canvasH = maxOf(headerDims?.second ?: 0, boundsOpts.outHeight.coerceAtLeast(0))

            if (isAnimatedCanvasWithinCap(canvasW, canvasH)) {
                val frame0 = decodeSampledBitmap(inputBytes, STICKER_THUMB_SIZE)?.bitmap ?: return null
                val thumbBytes = try {
                    encodeThumbnail(frame0)
                } finally {
                    frame0.recycle()
                } ?: return null

                return NormalizedSticker(
                    bytes = inputBytes,
                    thumbBytes = thumbBytes,
                    mimeType = if (animatedWebp) "image/webp" else "image/gif",
                    extension = if (animatedWebp) "webp" else "gif",
                    isAnimated = true,
                    hasOutline = false,
                    width = canvasW,
                    height = canvasH,
                    wasFlattenedAnimation = false
                )
            }
        }

        val decoded = decodeSampledBitmap(inputBytes, STICKER_CANVAS_SIZE) ?: return null
        val rawBitmap = decoded.bitmap
        val orientedBitmap = if (shouldApplyManualExifOrientation(decoded.mimeType)) {
            applyExifOrientationIfNeeded(rawBitmap, inputBytes)
        } else {
            rawBitmap
        }
        val shouldOutline = addWhiteOutline && hasSignificantTransparency(orientedBitmap)
        val paddingPx = if (shouldOutline) DEFAULT_WHITE_OUTLINE_PX else 0
        val canvasBitmap = Bitmap.createBitmap(
            STICKER_CANVAS_SIZE,
            STICKER_CANVAS_SIZE,
            Bitmap.Config.ARGB_8888
        )
        var outlinedBitmap: Bitmap? = null

        return try {
            canvasBitmap.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(canvasBitmap)
            val fit = computeFitRect(
                srcWidth = orientedBitmap.width,
                srcHeight = orientedBitmap.height,
                canvasSize = STICKER_CANVAS_SIZE,
                paddingPx = paddingPx
            )
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                orientedBitmap,
                null,
                Rect(fit.left, fit.top, fit.right, fit.bottom),
                paint
            )

            val finalBitmap = if (shouldOutline) {
                applyWhiteOutline(canvasBitmap, DEFAULT_WHITE_OUTLINE_PX).also {
                    outlinedBitmap = it
                }
            } else {
                canvasBitmap
            }

            val webpBytes = encodeStaticStickerWebP(finalBitmap) ?: return null
            val thumbBytes = encodeThumbnail(finalBitmap) ?: return null

            NormalizedSticker(
                bytes = webpBytes,
                thumbBytes = thumbBytes,
                mimeType = "image/webp",
                extension = "webp",
                isAnimated = false,
                hasOutline = shouldOutline,
                width = STICKER_CANVAS_SIZE,
                height = STICKER_CANVAS_SIZE,
                wasFlattenedAnimation = isAnimatedInput
            )
        } finally {
            outlinedBitmap?.recycle()
            canvasBitmap.recycle()
            if (orientedBitmap !== rawBitmap) {
                orientedBitmap.recycle()
            }
            rawBitmap.recycle()
        }
    }

    fun addWhiteOutlineToExisting(
        stickerFile: File,
        strokePx: Int = DEFAULT_WHITE_OUTLINE_PX
    ): NormalizedSticker? {
        if (!stickerFile.isFile) return null
        val decoded = decodeSampledFile(stickerFile, STICKER_CANVAS_SIZE) ?: return null
        var canvasBitmap: Bitmap? = null
        var outlinedBitmap: Bitmap? = null

        return try {
            if (!hasSignificantTransparency(decoded)) return null

            val bounds = findOpaqueBounds(decoded) ?: return null
            canvasBitmap = Bitmap.createBitmap(
                STICKER_CANVAS_SIZE,
                STICKER_CANVAS_SIZE,
                Bitmap.Config.ARGB_8888
            ).apply { eraseColor(Color.TRANSPARENT) }

            val fit = computeFitRect(
                srcWidth = bounds.width(),
                srcHeight = bounds.height(),
                canvasSize = STICKER_CANVAS_SIZE,
                paddingPx = strokePx
            )
            val canvas = Canvas(canvasBitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                decoded,
                bounds,
                Rect(fit.left, fit.top, fit.right, fit.bottom),
                paint
            )

            outlinedBitmap = applyWhiteOutline(canvasBitmap, strokePx)
            val webpBytes = encodeStaticStickerWebP(outlinedBitmap) ?: return null
            val thumbBytes = encodeThumbnail(outlinedBitmap) ?: return null

            NormalizedSticker(
                bytes = webpBytes,
                thumbBytes = thumbBytes,
                mimeType = "image/webp",
                extension = "webp",
                isAnimated = false,
                hasOutline = true,
                width = STICKER_CANVAS_SIZE,
                height = STICKER_CANVAS_SIZE,
                wasFlattenedAnimation = false
            )
        } finally {
            outlinedBitmap?.recycle()
            canvasBitmap?.recycle()
            decoded.recycle()
        }
    }

    private fun findOpaqueBounds(bitmap: Bitmap): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                val alpha = (pixels[rowOffset + x] ushr 24) and 0xFF
                if (alpha > 16) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) return null
        return Rect(minX, minY, maxX + 1, maxY + 1)
    }

    fun ensurePngFallback(context: Context, stickerFile: File, stickerId: String): File? {
        if (!isValidStickerId(stickerId)) return null
        if (!stickerFile.isFile) return null

        val pngDir = File(context.cacheDir, STICKER_PNG_CACHE_DIR_NAME)
        if (!pngDir.exists() && !pngDir.mkdirs()) return null

        val target = File(pngDir, "$stickerId.png")
        if (target.isFile && target.length() > 0L && target.lastModified() >= stickerFile.lastModified()) {
            return target
        }

        val bitmap = decodeSampledFile(stickerFile, STICKER_CANVAS_SIZE) ?: return null
        val tempFile = try {
            File.createTempFile("sticker_", ".png.tmp", pngDir)
        } catch (_: Exception) {
            bitmap.recycle()
            return null
        }
        return try {
            FileOutputStream(tempFile).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    tempFile.delete()
                    return null
                }
                out.flush()
            }
            replaceFileAtomically(tempFile, target)
            target
        } catch (_: Exception) {
            tempFile.delete()
            null
        } finally {
            bitmap.recycle()
        }
    }

    internal fun computeSampleSize(outWidth: Int, outHeight: Int, targetSize: Int): Int {
        if (outWidth <= 0 || outHeight <= 0 || targetSize <= 0) return 1
        var sampleSize = 1
        while (maxOf(outWidth, outHeight) / (sampleSize * 2) >= targetSize) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun decodeSampledBitmap(bytes: ByteArray, targetSize: Int): DecodedBitmap? {
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val outW = boundsOpts.outWidth
        val outH = boundsOpts.outHeight
        if (outW <= 0 || outH <= 0) return null

        val sampleSize = computeSampleSize(outW, outH, targetSize)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        return DecodedBitmap(bitmap = bitmap, mimeType = boundsOpts.outMimeType)
    }

    private fun decodeSampledFile(file: File, targetSize: Int): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val outW = boundsOpts.outWidth
        val outH = boundsOpts.outHeight
        if (outW <= 0 || outH <= 0) return null

        val sampleSize = computeSampleSize(outW, outH, targetSize)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
    }

    private fun applyExifOrientationIfNeeded(bitmap: Bitmap, bytes: ByteArray): Bitmap {
        val orientation = try {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }

        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun encodeStaticStickerWebP(bitmap: Bitmap): ByteArray? {
        val maxBytes = MAX_STATIC_WASTICKER_BYTES.toInt()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lossless = compressBitmap(bitmap, Bitmap.CompressFormat.WEBP_LOSSLESS, 100)
            if (lossless != null && lossless.size <= maxBytes) {
                return lossless
            }
            var lastBytes: ByteArray? = lossless
            for (quality in LOSSY_QUALITIES) {
                val candidate = compressBitmap(bitmap, Bitmap.CompressFormat.WEBP_LOSSY, quality)
                    ?: continue
                lastBytes = candidate
                if (candidate.size <= maxBytes) {
                    return candidate
                }
            }
            return lastBytes
        } else {
            @Suppress("DEPRECATION")
            val format = Bitmap.CompressFormat.WEBP
            var lastBytes: ByteArray? = null
            for (quality in LOSSY_QUALITIES) {
                val candidate = compressBitmap(bitmap, format, quality) ?: continue
                lastBytes = candidate
                if (candidate.size <= maxBytes) {
                    return candidate
                }
            }
            return lastBytes
        }
    }

    private fun encodeThumbnail(source: Bitmap): ByteArray? {
        val thumbBitmap = Bitmap.createBitmap(
            STICKER_THUMB_SIZE,
            STICKER_THUMB_SIZE,
            Bitmap.Config.ARGB_8888
        )
        return try {
            thumbBitmap.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(thumbBitmap)
            val fit = computeFitRect(source.width, source.height, STICKER_THUMB_SIZE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                source,
                null,
                Rect(fit.left, fit.top, fit.right, fit.bottom),
                paint
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                compressBitmap(thumbBitmap, Bitmap.CompressFormat.WEBP_LOSSY, 80)
            } else {
                @Suppress("DEPRECATION")
                compressBitmap(thumbBitmap, Bitmap.CompressFormat.WEBP, 80)
            }
        } finally {
            thumbBitmap.recycle()
        }
    }

    private fun compressBitmap(
        bitmap: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(format, quality, out)) return null
        return out.toByteArray()
    }
}
