package org.futo.inputmethod.latin.uix.actions.stickers

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import org.futo.inputmethod.latin.uix.mimeTypeMatches
import java.util.Locale

const val WASTICKER_MIME_TYPE = "image/webp.wasticker"
const val MAX_STATIC_WASTICKER_BYTES = 100L * 1024L
const val MAX_ANIMATED_WASTICKER_BYTES = 500L * 1024L

sealed class StickerDeliveryPlan {
    data class Commit(val mimeType: String, val usePngFallback: Boolean) : StickerDeliveryPlan()
    data object Unsupported : StickerDeliveryPlan()
}

object StickerSender {
    private const val TAG = "StickerSender"

    fun selectStickerDelivery(
        stickerMimeType: String,
        isAnimated: Boolean,
        fileSizeBytes: Long,
        supportedMimeTypes: List<String>,
        width: Int = STICKER_CANVAS_SIZE,
        height: Int = STICKER_CANVAS_SIZE
    ): StickerDeliveryPlan {
        if (supportedMimeTypes.isEmpty()) return StickerDeliveryPlan.Unsupported

        val normalizedStickerMime = stickerMimeType.trim().lowercase(Locale.ROOT)
        val hasExplicitWaSticker = supportedMimeTypes.any {
            it.trim().equals(WASTICKER_MIME_TYPE, ignoreCase = true)
        }
        val is512Square = width == STICKER_CANVAS_SIZE && height == STICKER_CANVAS_SIZE
        val fitsWaStickerCap = fileSizeBytes > 0L && (
            (!isAnimated && fileSizeBytes <= MAX_STATIC_WASTICKER_BYTES) ||
                (isAnimated && fileSizeBytes <= MAX_ANIMATED_WASTICKER_BYTES)
            )

        if (hasExplicitWaSticker && normalizedStickerMime == "image/webp" &&
            is512Square && fitsWaStickerCap
        ) {
            return StickerDeliveryPlan.Commit(
                mimeType = WASTICKER_MIME_TYPE,
                usePngFallback = false
            )
        }

        if (supportedMimeTypes.any { mimeTypeMatches(it, normalizedStickerMime) }) {
            return StickerDeliveryPlan.Commit(
                mimeType = normalizedStickerMime,
                usePngFallback = false
            )
        }

        if (supportedMimeTypes.any { mimeTypeMatches(it, "image/png") }) {
            return StickerDeliveryPlan.Commit(
                mimeType = "image/png",
                usePngFallback = normalizedStickerMime != "image/png"
            )
        }

        return StickerDeliveryPlan.Unsupported
    }

    fun shouldRetryWithPngFallback(
        initialPlan: StickerDeliveryPlan.Commit,
        supportedMimeTypes: List<String>
    ): Boolean {
        if (initialPlan.usePngFallback) return false
        if (initialPlan.mimeType.equals("image/png", ignoreCase = true)) return false
        return supportedMimeTypes.any { mimeTypeMatches(it, "image/png") }
    }

    fun hasAnyStickerSupport(supportedMimeTypes: List<String>): Boolean {
        if (supportedMimeTypes.isEmpty()) return false
        return supportedMimeTypes.any {
            it.trim().equals(WASTICKER_MIME_TYPE, ignoreCase = true) ||
                mimeTypeMatches(it, "image/webp") ||
                mimeTypeMatches(it, "image/png") ||
                mimeTypeMatches(it, "image/gif")
        }
    }

    fun shareStickerToApp(
        context: Context,
        uri: Uri,
        mimeType: String,
        targetPackage: String?,
        fallbackToChooser: Boolean = false
    ): Boolean {
        val targeted = !targetPackage.isNullOrBlank() && targetPackage != context.packageName

        fun buildSendIntent(pkg: String?): Intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData("", arrayOf(mimeType), ClipData.Item(uri))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) {
                setPackage(pkg)
            }
        }

        if (targeted) {
            try {
                context.startActivity(buildSendIntent(targetPackage))
                return true
            } catch (e: ActivityNotFoundException) {
                Log.d(TAG, "Target package $targetPackage does not accept ACTION_SEND ($mimeType)")
                if (!fallbackToChooser) return false
            } catch (e: SecurityException) {
                Log.w(TAG, "SecurityException sharing sticker to $targetPackage: ${e.message}")
                if (!fallbackToChooser) return false
            }
        }

        if (!fallbackToChooser) return false

        return try {
            val chooser = Intent.createChooser(buildSendIntent(null), null).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed launching share chooser for sticker: ${e.message}")
            false
        }
    }
}
