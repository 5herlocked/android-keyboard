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
import kotlin.math.roundToInt

const val STICKER_CANVAS_SIZE = 512
const val STICKER_THUMB_SIZE = 192
const val MAX_STATIC_STICKER_BYTES = 100 * 1024
const val MAX_ANIMATED_STICKER_BYTES = 500 * 1024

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
    val isAnimated: Boolean
)

object StickerNormalizer {
    private val LOSSY_QUALITIES = intArrayOf(92, 85, 75, 65, 55, 45, 35)

    fun computeFitRect(
        srcWidth: Int,
        srcHeight: Int,
        canvasSize: Int = STICKER_CANVAS_SIZE
    ): FitRect {
        require(srcWidth > 0 && srcHeight > 0) { "Source dimensions must be positive: ${srcWidth}x$srcHeight" }
        require(canvasSize > 0) { "Canvas size must be positive: $canvasSize" }

        val scale = minOf(
            1.0f,
            canvasSize.toFloat() / srcWidth.toFloat(),
            canvasSize.toFloat() / srcHeight.toFloat()
        )
        val dstWidth = (srcWidth * scale).roundToInt().coerceIn(1, canvasSize)
        val dstHeight = (srcHeight * scale).roundToInt().coerceIn(1, canvasSize)
        val left = (canvasSize - dstWidth) / 2
        val top = (canvasSize - dstHeight) / 2
        return FitRect(
            left = left,
            top = top,
            right = left + dstWidth,
            bottom = top + dstHeight
        )
    }

    internal fun isAnimatedGif(bytes: ByteArray): Boolean {
        if (bytes.size < 14) return false
        val isGif87a = bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte() &&
            bytes[4] == '7'.code.toByte() && bytes[5] == 'a'.code.toByte()
        val isGif89a = bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte() &&
            bytes[4] == '9'.code.toByte() && bytes[5] == 'a'.code.toByte()
        if (!isGif87a && !isGif89a) return false

        var pos = 6
        // Logical Screen Descriptor (7 bytes)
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
                    // LZW minimum code size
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

    internal fun isAnimatedWebP(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
            bytes[8] != 'W'.code.toByte() || bytes[9] != 'E'.code.toByte() ||
            bytes[10] != 'B'.code.toByte() || bytes[11] != 'P'.code.toByte()
        ) {
            return false
        }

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
            if (isVp8x && chunkSizeU >= 1L) {
                val flags = bytes[dataStart.toInt()].toInt() and 0xFF
                if ((flags and 0x02) != 0) return true
            }
            val isAnim = c0 == 'A'.code && c1 == 'N'.code && c2 == 'I'.code && c3 == 'M'.code
            if (isAnim) return true

            val paddedSize = chunkSizeU + (chunkSizeU and 1L)
            pos = dataStart + paddedSize
        }
        return false
    }

    fun normalizeImage(
        inputBytes: ByteArray,
        declaredMimeType: String? = null
    ): NormalizedSticker? {
        if (inputBytes.isEmpty()) return null

        val animatedWebp = isAnimatedWebP(inputBytes)
        val animatedGif = !animatedWebp && isAnimatedGif(inputBytes)

        if ((animatedWebp || animatedGif) && inputBytes.size <= MAX_ANIMATED_STICKER_BYTES) {
            val frame0 = decodeSampledBitmap(inputBytes, STICKER_THUMB_SIZE) ?: return null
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
                isAnimated = true
            )
        }

        val rawBitmap = decodeSampledBitmap(inputBytes, STICKER_CANVAS_SIZE) ?: return null
        val orientedBitmap = applyExifOrientationIfNeeded(rawBitmap, inputBytes)
        val canvasBitmap = Bitmap.createBitmap(
            STICKER_CANVAS_SIZE,
            STICKER_CANVAS_SIZE,
            Bitmap.Config.ARGB_8888
        )

        return try {
            canvasBitmap.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(canvasBitmap)
            val fit = computeFitRect(orientedBitmap.width, orientedBitmap.height, STICKER_CANVAS_SIZE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                orientedBitmap,
                null,
                Rect(fit.left, fit.top, fit.right, fit.bottom),
                paint
            )

            val webpBytes = encodeStaticStickerWebP(canvasBitmap) ?: return null
            val thumbBytes = encodeThumbnail(canvasBitmap) ?: return null

            NormalizedSticker(
                bytes = webpBytes,
                thumbBytes = thumbBytes,
                mimeType = "image/webp",
                extension = "webp",
                isAnimated = false
            )
        } finally {
            canvasBitmap.recycle()
            if (orientedBitmap !== rawBitmap) {
                orientedBitmap.recycle()
            }
            rawBitmap.recycle()
        }
    }

    fun ensurePngFallback(context: Context, stickerFile: File, stickerId: String): File? {
        if (!isSafeStickerFileName(stickerId)) return null
        if (!stickerFile.isFile) return null

        val pngDir = File(context.cacheDir, STICKER_PNG_CACHE_DIR_NAME)
        if (!pngDir.exists() && !pngDir.mkdirs()) return null

        val target = File(pngDir, "$stickerId.png")
        if (target.isFile && target.length() > 0L && target.lastModified() >= stickerFile.lastModified()) {
            return target
        }

        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeFile(stickerFile.absolutePath, options) ?: return null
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
            if (tempFile.renameTo(target)) {
                target
            } else {
                tempFile.copyTo(target, overwrite = true)
                tempFile.delete()
                target
            }
        } catch (_: Exception) {
            tempFile.delete()
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeSampledBitmap(bytes: ByteArray, targetSize: Int): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val outW = boundsOpts.outWidth
        val outH = boundsOpts.outHeight
        if (outW <= 0 || outH <= 0) return null

        var sampleSize = 1
        while (maxOf(outW, outH) / (sampleSize * 2) >= targetSize) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lossless = compressBitmap(bitmap, Bitmap.CompressFormat.WEBP_LOSSLESS, 100)
            if (lossless != null && lossless.size <= MAX_STATIC_STICKER_BYTES) {
                return lossless
            }
            var lastBytes: ByteArray? = lossless
            for (quality in LOSSY_QUALITIES) {
                val candidate = compressBitmap(bitmap, Bitmap.CompressFormat.WEBP_LOSSY, quality)
                    ?: continue
                lastBytes = candidate
                if (candidate.size <= MAX_STATIC_STICKER_BYTES) {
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
                if (candidate.size <= MAX_STATIC_STICKER_BYTES) {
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
