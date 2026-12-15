package org.futo.inputmethod.latin.uix.actions.stickers

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.futo.inputmethod.latin.R
import org.futo.inputmethod.latin.uix.isDirectBootUnlocked

private const val SAVE_STICKER_TAG = "SaveStickerActivity"

class SaveStickerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) {
            finish()
            return
        }

        if (!isDirectBootUnlocked) {
            Toast.makeText(
                this,
                getString(R.string.action_stickers_error_device_locked_text),
                Toast.LENGTH_SHORT
            ).show()
            finish()
            return
        }

        val uris = extractSharedUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(
                this,
                getString(R.string.action_stickers_toast_save_failed),
                Toast.LENGTH_SHORT
            ).show()
            finish()
            return
        }

        lifecycleScope.launch {
            val message = try {
                val summary = StickerStorage.importFromUris(applicationContext, uris)
                formatBatchImportToast(applicationContext, summary)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(SAVE_STICKER_TAG, "Failed saving shared sticker(s)", e)
                getString(R.string.action_stickers_toast_save_failed)
            }
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val result = LinkedHashSet<Uri>()

        fun addIfAllowed(uri: Uri?) {
            if (uri == null || result.size >= MAX_SHARED_URIS) return
            if (isAllowedExternalStickerUri(applicationContext, uri)) {
                result.add(uri)
            } else {
                Log.w(SAVE_STICKER_TAG, "Rejected disallowed shared URI scheme/authority")
            }
        }

        try {
            when (intent.action) {
                Intent.ACTION_SEND -> {
                    addIfAllowed(
                        IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    )
                }
                Intent.ACTION_SEND_MULTIPLE -> {
                    IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                        ?.forEach { uri -> addIfAllowed(uri) }
                }
            }
        } catch (e: Exception) {
            Log.w(SAVE_STICKER_TAG, "Malformed EXTRA_STREAM in share intent", e)
        }

        if (result.isEmpty()) {
            try {
                val clipData = intent.clipData
                if (clipData != null) {
                    for (i in 0 until clipData.itemCount) {
                        addIfAllowed(clipData.getItemAt(i)?.uri)
                        if (result.size >= MAX_SHARED_URIS) break
                    }
                }
            } catch (e: Exception) {
                Log.w(SAVE_STICKER_TAG, "Malformed clipData in share intent", e)
            }
        }

        return result.toList()
    }
}
