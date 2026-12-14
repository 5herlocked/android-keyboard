package org.futo.inputmethod.latin.uix.actions.stickers

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.futo.inputmethod.latin.BuildConfig
import org.futo.inputmethod.latin.uix.isDirectBootUnlocked
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

val STICKER_AUTHORITY: String = BuildConfig.APPLICATION_ID + ".stickers"

const val STICKER_DIR_NAME = "stickers"
const val STICKER_PNG_CACHE_DIR_NAME = "sticker_png"

private const val PATH_STICKERS = "stickers"
private const val PATH_STICKERS_PNG = "stickers-png"

private const val CODE_STICKER = 1
private const val CODE_STICKER_PNG = 2

private val SAFE_FILENAME_REGEX = Regex("^[a-zA-Z0-9._-]+$")

internal fun isSafeStickerFileName(fileName: String?): Boolean {
    if (fileName.isNullOrEmpty() || fileName.length > 255) return false
    if (fileName == "." || fileName == ".." || fileName.contains("..")) return false
    if (fileName.indexOf('\u0000') >= 0 || fileName.contains('/') || fileName.contains('\\')) return false
    return SAFE_FILENAME_REGEX.matches(fileName)
}

internal fun mimeTypeForStickerFileName(fileName: String): String? {
    if (!isSafeStickerFileName(fileName)) return null
    return when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "webp" -> "image/webp"
        "png" -> "image/png"
        "gif" -> "image/gif"
        else -> null
    }
}

internal fun resolveStickerMimeType(
    fileName: String,
    isPngCache: Boolean,
    overrideMime: String?
): String? {
    if (!isSafeStickerFileName(fileName)) return null

    val realMime = if (isPngCache) {
        if (fileName.endsWith(".png", ignoreCase = true)) "image/png" else return null
    } else {
        mimeTypeForStickerFileName(fileName) ?: return null
    }

    val normalizedOverride = overrideMime?.trim()?.lowercase(Locale.ROOT)
    if (normalizedOverride != null) {
        if (!isPngCache && realMime == "image/webp" && normalizedOverride == WASTICKER_MIME_TYPE) {
            return WASTICKER_MIME_TYPE
        }
        if (normalizedOverride == realMime) {
            return realMime
        }
    }
    return realMime
}

class StickerProvider : ContentProvider() {
    companion object {
        fun stickerUri(fileName: String, mimeOverride: String? = null): Uri {
            require(isSafeStickerFileName(fileName)) { "Unsafe sticker filename: $fileName" }
            val builder = Uri.Builder()
                .scheme("content")
                .authority(STICKER_AUTHORITY)
                .appendPath(PATH_STICKERS)
                .appendPath(fileName)
            if (!mimeOverride.isNullOrBlank()) {
                builder.appendQueryParameter("mime", mimeOverride)
            }
            return builder.build()
        }

        fun stickerPngUri(fileName: String): Uri {
            require(isSafeStickerFileName(fileName)) { "Unsafe sticker PNG filename: $fileName" }
            return Uri.Builder()
                .scheme("content")
                .authority(STICKER_AUTHORITY)
                .appendPath(PATH_STICKERS_PNG)
                .appendPath(fileName)
                .build()
        }
    }

    private val uriMatcher by lazy {
        UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(STICKER_AUTHORITY, "$PATH_STICKERS/*", CODE_STICKER)
            addURI(STICKER_AUTHORITY, "$PATH_STICKERS_PNG/*", CODE_STICKER_PNG)
        }
    }

    override fun onCreate(): Boolean = true

    private fun resolveFile(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("Provider context unavailable")
        if (!ctx.isDirectBootUnlocked) {
            throw FileNotFoundException("Device is locked")
        }

        val match = uriMatcher.match(uri)
        val fileName = uri.lastPathSegment
        if (!isSafeStickerFileName(fileName)) {
            throw SecurityException("Invalid sticker filename in URI: $uri")
        }
        val safeName = fileName!!

        val baseDir: File = when (match) {
            CODE_STICKER -> {
                if (mimeTypeForStickerFileName(safeName) == null) {
                    throw SecurityException("Unsupported sticker file type: $safeName")
                }
                File(ctx.filesDir, STICKER_DIR_NAME)
            }
            CODE_STICKER_PNG -> {
                if (!safeName.endsWith(".png", ignoreCase = true)) {
                    throw SecurityException("Unsupported PNG cache file type: $safeName")
                }
                File(ctx.cacheDir, STICKER_PNG_CACHE_DIR_NAME)
            }
            else -> throw IllegalArgumentException("Unsupported URI: $uri")
        }

        return try {
            val canonicalBase = baseDir.canonicalFile
            val canonicalTarget = File(baseDir, safeName).canonicalFile
            if (canonicalTarget.parentFile != canonicalBase) {
                throw SecurityException("Path traversal rejected for URI: $uri")
            }
            canonicalTarget
        } catch (e: IOException) {
            throw FileNotFoundException("Could not resolve sticker file: ${e.message}")
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String?>?,
        selection: String?,
        selectionArgs: Array<out String?>?,
        sortOrder: String?
    ): Cursor? {
        val file = try {
            resolveFile(uri)
        } catch (_: Exception) {
            return null
        }
        if (!file.isFile) return null

        val cols = projection?.map { it ?: "" }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { idx ->
            when (cols[idx]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun getType(uri: Uri): String? {
        val match = uriMatcher.match(uri)
        if (match != CODE_STICKER && match != CODE_STICKER_PNG) return null
        val fileName = uri.lastPathSegment ?: return null
        val overrideMime = uri.getQueryParameter("mime")
        return resolveStickerMimeType(
            fileName = fileName,
            isPngCache = match == CODE_STICKER_PNG,
            overrideMime = overrideMime
        )
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("StickerProvider is read-only")
        }
        val file = resolveFile(uri)
        if (!file.isFile) {
            throw FileNotFoundException("Sticker file not found: ${file.name}")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("StickerProvider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String?>?): Int =
        throw UnsupportedOperationException("StickerProvider is read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String?>?
    ): Int = throw UnsupportedOperationException("StickerProvider is read-only")
}
