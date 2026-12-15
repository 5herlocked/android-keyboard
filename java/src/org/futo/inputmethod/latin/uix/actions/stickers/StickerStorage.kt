package org.futo.inputmethod.latin.uix.actions.stickers

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.collection.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.futo.inputmethod.latin.uix.isDirectBootUnlocked
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream

private const val TAG = "StickerStorage"
const val STICKER_METADATA_FILE_NAME = "stickers.json"
private const val MAX_INPUT_BYTES = 35 * 1024 * 1024
private const val MAX_ZIP_IMAGE_ENTRIES = 200
private const val MAX_ZIP_TOTAL_ENTRIES = 1000

@Serializable
data class StickerEntry(
    val id: String,
    val fileName: String,
    val thumbFileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val isAnimated: Boolean = false,
    val pinned: Boolean = false,
    val createdAt: Long,
    val lastUsedAt: Long = 0L,
    val contentHash: String,
    val sourceUri: String? = null,
    val hasOutline: Boolean = false
)

@Serializable
data class StickerStoreData(
    val stickers: List<StickerEntry> = emptyList(),
    val linkedFolderUris: List<String> = emptyList(),
    val dismissedSourceUris: Set<String> = emptySet(),
    val addWhiteOutlineByDefault: Boolean = false
)

sealed class StickerImportResult {
    data class Imported(val entry: StickerEntry) : StickerImportResult()
    data class Duplicate(val existing: StickerEntry) : StickerImportResult()
    data class Failed(val reason: String) : StickerImportResult()
}

data class BatchImportSummary(
    val imported: Int = 0,
    val duplicates: Int = 0,
    val failed: Int = 0
)

object StickerThumbCache {
    private val cache = LruCache<String, ImageBitmap>(48)

    fun getCached(absolutePath: String): ImageBitmap? = cache[absolutePath]

    fun getOrLoad(thumbFile: File): ImageBitmap? {
        val key = thumbFile.absolutePath
        cache[key]?.let { return it }
        if (!thumbFile.isFile) return null
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeFile(thumbFile.absolutePath, options) ?: return null
        val imageBitmap = bitmap.asImageBitmap()
        cache.put(key, imageBitmap)
        return imageBitmap
    }

    fun remove(thumbFile: File) {
        cache.remove(thumbFile.absolutePath)
    }

    fun clear() {
        cache.evictAll()
    }
}

internal fun isTrayIconEntry(entryName: String, width: Int, height: Int): Boolean {
    val normalized = entryName.replace('\\', '/')
    val baseName = normalized.substringAfterLast('/').lowercase(Locale.ROOT)
    val stem = baseName.substringBeforeLast('.')
    if (stem == "tray" || stem == "cover") return true
    if (width in 1..96 && height in 1..96) {
        if (stem.contains("tray") || stem.contains("cover") || stem.contains("icon")) {
            return true
        }
        if (width == 96 && height == 96 && baseName.endsWith(".png")) {
            return true
        }
    }
    return false
}

internal fun shouldSkipZipEntry(name: String): Boolean {
    val normalized = name.replace('\\', '/')
    if (normalized.startsWith("__MACOSX/") || normalized.contains("/__MACOSX/")) return true
    val base = normalized.substringAfterLast('/')
    return base.isEmpty() || base.startsWith(".")
}

internal fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0
    while (true) {
        val read = stream.read(buffer)
        if (read == -1) break
        total += read
        if (total > maxBytes) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

internal fun mimeForZipImageExtension(name: String): String? {
    val normalized = name.replace('\\', '/')
    return when (normalized.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "webp" -> "image/webp"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "jpg", "jpeg" -> "image/jpeg"
        else -> null
    }
}

object StickerStorage {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val ioContext = Dispatchers.IO.limitedParallelism(1)

    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _state = MutableStateFlow(StickerStoreData())
    val state: StateFlow<StickerStoreData> = _state.asStateFlow()

    @Volatile
    private var loaded = false

    fun stickersDir(context: Context): File = File(context.filesDir, STICKER_DIR_NAME)

    fun metadataFile(context: Context): File = File(stickersDir(context), STICKER_METADATA_FILE_NAME)

    fun stickerFile(context: Context, entry: StickerEntry): File =
        File(stickersDir(context), entry.fileName)

    fun thumbFile(context: Context, entry: StickerEntry): File =
        File(stickersDir(context), entry.thumbFileName)

    suspend fun load(context: Context, force: Boolean = false): StickerStoreData =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) {
                return@withContext _state.value
            }
            if (loaded && !force) {
                return@withContext _state.value
            }
            loadLocked(context)
        }

    private fun ensureLoadedLocked(context: Context): StickerStoreData {
        if (!loaded) {
            return loadLocked(context)
        }
        return _state.value
    }

    private fun loadLocked(context: Context): StickerStoreData {
        val dir = stickersDir(context)
        val meta = metadataFile(context)
        if (!meta.isFile) {
            val empty = StickerStoreData()
            _state.value = empty
            loaded = true
            return empty
        }
        return try {
            val raw = AtomicFile(meta).readFully().decodeToString()
            val decoded = json.decodeFromString<StickerStoreData>(raw)
            val validStickers = decoded.stickers.filter { entry ->
                isSafeStickerFileName(entry.fileName) &&
                    isSafeStickerFileName(entry.thumbFileName) &&
                    File(dir, entry.fileName).isFile
            }
            val cleaned = if (validStickers.size != decoded.stickers.size) {
                decoded.copy(stickers = validStickers)
            } else {
                decoded
            }
            _state.value = cleaned
            loaded = true
            cleaned
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load stickers metadata", e)
            _state.value
        }
    }

    private suspend fun persistLocked(context: Context, data: StickerStoreData) {
        if (!context.isDirectBootUnlocked) return
        val dir = stickersDir(context)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val atomicFile = AtomicFile(metadataFile(context))
        val bytes = json.encodeToString(data).toByteArray(Charsets.UTF_8)
        withContext(NonCancellable) {
            val stream = atomicFile.startWrite()
            try {
                stream.write(bytes)
                stream.flush()
                atomicFile.finishWrite(stream)
            } catch (e: Exception) {
                atomicFile.failWrite(stream)
                throw e
            }
        }
        _state.value = data
        loaded = true
    }

    suspend fun importFromUri(context: Context, uri: Uri): StickerImportResult =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) {
                return@withContext StickerImportResult.Failed("Device is locked")
            }
            val current = ensureLoadedLocked(context)
            val writtenFiles = mutableListOf<File>()
            val (staged, result) = stageUriLocked(
                context = context,
                current = current,
                uri = uri,
                sourceUri = null,
                writtenFiles = writtenFiles
            )
            val uriStr = uri.toString()
            val cleanedStaged = if (uriStr in staged.dismissedSourceUris) {
                staged.copy(dismissedSourceUris = staged.dismissedSourceUris - uriStr)
            } else {
                staged
            }
            if (cleanedStaged != current) {
                try {
                    persistLocked(context, cleanedStaged)
                } catch (e: Exception) {
                    writtenFiles.forEach { it.delete() }
                    throw e
                }
            }
            result
        }

    suspend fun importFromUris(context: Context, uris: List<Uri>): BatchImportSummary =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) {
                return@withContext BatchImportSummary(failed = uris.size)
            }
            var staged = ensureLoadedLocked(context)
            var imported = 0
            var duplicates = 0
            var failed = 0
            var dirty = false
            val writtenFiles = mutableListOf<File>()

            try {
                for (uri in uris) {
                    val (next, result) = stageUriLocked(
                        context = context,
                        current = staged,
                        uri = uri,
                        sourceUri = null,
                        writtenFiles = writtenFiles
                    )
                    val uriStr = uri.toString()
                    val cleanedNext = if (uriStr in next.dismissedSourceUris) {
                        dirty = true
                        next.copy(dismissedSourceUris = next.dismissedSourceUris - uriStr)
                    } else {
                        next
                    }
                    when (result) {
                        is StickerImportResult.Imported -> {
                            staged = cleanedNext
                            imported++
                            dirty = true
                        }
                        is StickerImportResult.Duplicate -> {
                            staged = cleanedNext
                            duplicates++
                        }
                        is StickerImportResult.Failed -> failed++
                    }
                }
            } finally {
                if (dirty) {
                    withContext(NonCancellable) {
                        try {
                            persistLocked(context, staged)
                        } catch (e: Exception) {
                            writtenFiles.forEach { it.delete() }
                            throw e
                        }
                    }
                }
            }

            BatchImportSummary(imported = imported, duplicates = duplicates, failed = failed)
        }

    suspend fun importFromFile(
        context: Context,
        file: File,
        mimeType: String? = null
    ): StickerImportResult = withContext(ioContext) {
        if (!context.isDirectBootUnlocked) {
            return@withContext StickerImportResult.Failed("Device is locked")
        }
        if (!file.isFile) {
            return@withContext StickerImportResult.Failed("Source file not found")
        }
        if (file.length() > MAX_INPUT_BYTES) {
            return@withContext StickerImportResult.Failed("Image is too large")
        }
        val current = ensureLoadedLocked(context)
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            return@withContext StickerImportResult.Failed("Could not read file: ${e.message}")
        }
        val writtenFiles = mutableListOf<File>()
        val (staged, result) = stageBytesLocked(
            context = context,
            current = current,
            rawBytes = bytes,
            declaredMimeType = mimeType,
            sourceUri = null,
            writtenFiles = writtenFiles
        )
        if (result is StickerImportResult.Imported) {
            try {
                persistLocked(context, staged)
            } catch (e: Exception) {
                writtenFiles.forEach { it.delete() }
                throw e
            }
        }
        result
    }

    suspend fun importZipPack(context: Context, uri: Uri): BatchImportSummary =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) {
                return@withContext BatchImportSummary(failed = 1)
            }
            var staged = ensureLoadedLocked(context)

            var imported = 0
            var duplicates = 0
            var failed = 0
            var dirty = false
            var processedImages = 0
            var totalEntries = 0
            val writtenFiles = mutableListOf<File>()

            val inputStream = try {
                context.contentResolver.openInputStream(uri)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Could not open ZIP URI: $uri", e)
                return@withContext BatchImportSummary(failed = 1)
            } ?: return@withContext BatchImportSummary(failed = 1)

            try {
                ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                    while (processedImages < MAX_ZIP_IMAGE_ENTRIES && totalEntries < MAX_ZIP_TOTAL_ENTRIES) {
                        val entry = zis.nextEntry ?: break
                        totalEntries++
                        try {
                            val name = entry.name
                            if (entry.isDirectory || shouldSkipZipEntry(name)) {
                                continue
                            }
                            val mime = mimeForZipImageExtension(name) ?: continue
                            processedImages++

                            val bytes = readBoundedBytes(zis, MAX_INPUT_BYTES)
                            if (bytes == null || bytes.isEmpty()) {
                                failed++
                                continue
                            }

                            val bounds = BitmapFactory.Options().apply {
                                inJustDecodeBounds = true
                            }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                            if (isTrayIconEntry(name, bounds.outWidth, bounds.outHeight)) {
                                continue
                            }

                            val (next, result) = stageBytesLocked(
                                context = context,
                                current = staged,
                                rawBytes = bytes,
                                declaredMimeType = mime,
                                sourceUri = null,
                                writtenFiles = writtenFiles
                            )
                            when (result) {
                                is StickerImportResult.Imported -> {
                                    staged = next
                                    imported++
                                    dirty = true
                                }
                                is StickerImportResult.Duplicate -> duplicates++
                                is StickerImportResult.Failed -> failed++
                            }
                        } finally {
                            zis.closeEntry()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Error importing sticker pack ZIP", e)
                failed++
            } finally {
                if (dirty) {
                    withContext(NonCancellable) {
                        try {
                            persistLocked(context, staged)
                        } catch (e: Exception) {
                            writtenFiles.forEach { it.delete() }
                            throw e
                        }
                    }
                }
            }

            BatchImportSummary(imported = imported, duplicates = duplicates, failed = failed)
        }

    suspend fun addLinkedFolder(context: Context, treeUri: Uri): BatchImportSummary =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) {
                return@withContext BatchImportSummary()
            }
            val current = ensureLoadedLocked(context)
            try {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                Log.w(TAG, "Could not persist read permission for $treeUri", e)
            }

            val uriStr = treeUri.toString()
            if (uriStr !in current.linkedFolderUris) {
                persistLocked(
                    context,
                    current.copy(linkedFolderUris = current.linkedFolderUris + uriStr)
                )
            }
            syncSingleFolderLocked(context, treeUri)
        }

    suspend fun removeLinkedFolder(context: Context, treeUriString: String) =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) return@withContext
            val current = ensureLoadedLocked(context)
            if (treeUriString !in current.linkedFolderUris) return@withContext

            val updatedDismissed = current.dismissedSourceUris.filterNot {
                it == treeUriString || it.startsWith("$treeUriString/")
            }.toSet()

            val updated = current.copy(
                linkedFolderUris = current.linkedFolderUris.filterNot { it == treeUriString },
                dismissedSourceUris = updatedDismissed
            )
            persistLocked(context, updated)

            try {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(treeUriString),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
                // Best effort release
            }
        }

    suspend fun syncLinkedFolders(context: Context): BatchImportSummary =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) {
                return@withContext BatchImportSummary()
            }
            val current = ensureLoadedLocked(context)
            var imported = 0
            var duplicates = 0
            var failed = 0

            for (treeUriStr in current.linkedFolderUris) {
                val summary = try {
                    syncSingleFolderLocked(context, Uri.parse(treeUriStr))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Failed syncing linked folder $treeUriStr", e)
                    BatchImportSummary(failed = 1)
                }
                imported += summary.imported
                duplicates += summary.duplicates
                failed += summary.failed
            }

            BatchImportSummary(imported = imported, duplicates = duplicates, failed = failed)
        }

    private suspend fun syncSingleFolderLocked(
        context: Context,
        treeUri: Uri
    ): BatchImportSummary {
        val treeDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: Exception) {
            Log.w(TAG, "Invalid tree URI: $treeUri", e)
            return BatchImportSummary(failed = 1)
        }

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )

        var staged = ensureLoadedLocked(context)
        val existingSourceUris = staged.stickers.mapNotNull { it.sourceUri }.toHashSet()
        var imported = 0
        var duplicates = 0
        var failed = 0
        var dirty = false
        val writtenFiles = mutableListOf<File>()

        val cursor = try {
            context.contentResolver.query(childrenUri, projection, null, null, null)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Could not query linked folder $treeUri", e)
            return BatchImportSummary(failed = 1)
        } ?: return BatchImportSummary()

        try {
            cursor.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (idIdx < 0) return BatchImportSummary()

                while (c.moveToNext()) {
                    val docId = c.getString(idIdx) ?: continue
                    val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    if (mime == null || !mime.startsWith("image/", ignoreCase = true)) continue

                    val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else -1L
                    if (size > MAX_INPUT_BYTES) continue

                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val docUriStr = docUri.toString()
                    if (docUriStr in existingSourceUris || docUriStr in staged.dismissedSourceUris) {
                        continue
                    }

                    val (next, result) = stageUriLocked(
                        context = context,
                        current = staged,
                        uri = docUri,
                        sourceUri = docUriStr,
                        writtenFiles = writtenFiles
                    )
                    when (result) {
                        is StickerImportResult.Imported -> {
                            staged = next
                            existingSourceUris.add(docUriStr)
                            imported++
                            dirty = true
                        }
                        is StickerImportResult.Duplicate -> {
                            val existing = result.existing
                            if (existing.sourceUri == null) {
                                staged = staged.copy(
                                    stickers = staged.stickers.map { entry ->
                                        if (entry.id == existing.id) {
                                            entry.copy(sourceUri = docUriStr)
                                        } else {
                                            entry
                                        }
                                    }
                                )
                                existingSourceUris.add(docUriStr)
                                dirty = true
                            } else if (existing.sourceUri != docUriStr) {
                                staged = staged.copy(
                                    dismissedSourceUris = staged.dismissedSourceUris + docUriStr
                                )
                                dirty = true
                            }
                            duplicates++
                        }
                        is StickerImportResult.Failed -> failed++
                    }
                }
            }
        } finally {
            if (dirty) {
                withContext(NonCancellable) {
                    try {
                        persistLocked(context, staged)
                    } catch (e: Exception) {
                        writtenFiles.forEach { it.delete() }
                        throw e
                    }
                }
            }
        }

        return BatchImportSummary(imported = imported, duplicates = duplicates, failed = failed)
    }

    private fun stageUriLocked(
        context: Context,
        current: StickerStoreData,
        uri: Uri,
        sourceUri: String?,
        writtenFiles: MutableList<File>
    ): Pair<StickerStoreData, StickerImportResult> {
        val declaredMime = try {
            context.contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                readBoundedBytes(stream, MAX_INPUT_BYTES)
            }
        } catch (e: Exception) {
            return current to StickerImportResult.Failed("Could not open image: ${e.message}")
        } ?: return current to StickerImportResult.Failed("Image is empty or exceeds size limit")

        return stageBytesLocked(
            context = context,
            current = current,
            rawBytes = bytes,
            declaredMimeType = declaredMime,
            sourceUri = sourceUri,
            writtenFiles = writtenFiles
        )
    }

    private fun stageBytesLocked(
        context: Context,
        current: StickerStoreData,
        rawBytes: ByteArray,
        declaredMimeType: String?,
        sourceUri: String?,
        writtenFiles: MutableList<File>
    ): Pair<StickerStoreData, StickerImportResult> {
        if (rawBytes.isEmpty()) {
            return current to StickerImportResult.Failed("Empty image")
        }

        val contentHash = sha256Hex(rawBytes)
        val existing = current.stickers.firstOrNull { it.contentHash == contentHash }
        if (existing != null) {
            return current to StickerImportResult.Duplicate(existing)
        }

        val normalized = StickerNormalizer.normalizeImage(
            inputBytes = rawBytes,
            declaredMimeType = declaredMimeType,
            addWhiteOutline = current.addWhiteOutlineByDefault
        ) ?: return current to StickerImportResult.Failed("Could not decode image")

        val id = UUID.randomUUID().toString()
        val fileName = "$id.${normalized.extension}"
        val thumbFileName = "${id}_thumb.webp"

        val dir = stickersDir(context)
        if (!dir.exists() && !dir.mkdirs()) {
            return current to StickerImportResult.Failed("Could not create stickers directory")
        }

        val stickerOut = File(dir, fileName)
        val thumbOut = File(dir, thumbFileName)
        try {
            FileOutputStream(stickerOut).use { it.write(normalized.bytes) }
            FileOutputStream(thumbOut).use { it.write(normalized.thumbBytes) }
        } catch (e: Exception) {
            stickerOut.delete()
            thumbOut.delete()
            return current to StickerImportResult.Failed("Could not write sticker file: ${e.message}")
        }
        writtenFiles.add(stickerOut)
        writtenFiles.add(thumbOut)

        val entry = StickerEntry(
            id = id,
            fileName = fileName,
            thumbFileName = thumbFileName,
            mimeType = normalized.mimeType,
            sizeBytes = normalized.bytes.size.toLong(),
            isAnimated = normalized.isAnimated,
            pinned = false,
            createdAt = System.currentTimeMillis(),
            lastUsedAt = 0L,
            contentHash = contentHash,
            sourceUri = sourceUri,
            hasOutline = normalized.hasOutline
        )

        val updated = current.copy(stickers = current.stickers + entry)
        return updated to StickerImportResult.Imported(entry)
    }

    suspend fun setAddWhiteOutlineByDefault(context: Context, enabled: Boolean) =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) return@withContext
            val current = ensureLoadedLocked(context)
            if (current.addWhiteOutlineByDefault == enabled) return@withContext
            persistLocked(context, current.copy(addWhiteOutlineByDefault = enabled))
        }

    suspend fun applyWhiteOutlineToSticker(context: Context, id: String): Boolean =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) return@withContext false
            val current = ensureLoadedLocked(context)
            val target = current.stickers.firstOrNull { it.id == id } ?: return@withContext false
            if (target.isAnimated || target.hasOutline) return@withContext false

            val dir = stickersDir(context)
            val srcFile = File(dir, target.fileName)
            if (!srcFile.isFile) return@withContext false

            val outlined = StickerNormalizer.addWhiteOutlineToExisting(srcFile)
                ?: return@withContext false

            val newFileName = "${target.id}.${outlined.extension}"
            val newThumbName = "${target.id}_thumb.webp"
            val dstFile = File(dir, newFileName)
            val dstThumb = File(dir, newThumbName)

            val tmpSticker = File.createTempFile("sticker_outline_", ".tmp", dir)
            val tmpThumb = File.createTempFile("thumb_outline_", ".tmp", dir)
            try {
                FileOutputStream(tmpSticker).use { it.write(outlined.bytes) }
                FileOutputStream(tmpThumb).use { it.write(outlined.thumbBytes) }

                replaceFileAtomically(tmpSticker, dstFile)
                replaceFileAtomically(tmpThumb, dstThumb)

                if (target.fileName != newFileName) {
                    File(dir, target.fileName).delete()
                }
                if (target.thumbFileName != newThumbName) {
                    File(dir, target.thumbFileName).delete()
                }

                val updatedStickers = current.stickers.map { entry ->
                    if (entry.id == id) {
                        entry.copy(
                            fileName = newFileName,
                            thumbFileName = newThumbName,
                            mimeType = outlined.mimeType,
                            sizeBytes = outlined.bytes.size.toLong(),
                            hasOutline = true
                        )
                    } else {
                        entry
                    }
                }
                persistLocked(context, current.copy(stickers = updatedStickers))

                StickerThumbCache.remove(File(dir, target.thumbFileName))
                StickerThumbCache.remove(dstThumb)
                File(File(context.cacheDir, STICKER_PNG_CACHE_DIR_NAME), "${target.id}.png").delete()
                true
            } catch (e: Exception) {
                tmpSticker.delete()
                tmpThumb.delete()
                throw e
            }
        }

    private fun replaceFileAtomically(src: File, dst: File) {
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    suspend fun togglePin(context: Context, id: String) = withContext(ioContext) {
        if (!context.isDirectBootUnlocked) return@withContext
        val current = ensureLoadedLocked(context)
        var changed = false
        val updatedStickers = current.stickers.map { entry ->
            if (entry.id == id) {
                changed = true
                entry.copy(pinned = !entry.pinned)
            } else {
                entry
            }
        }
        if (changed) {
            persistLocked(context, current.copy(stickers = updatedStickers))
        }
    }

    suspend fun markUsed(context: Context, id: String) = withContext(ioContext) {
        if (!context.isDirectBootUnlocked) return@withContext
        val current = ensureLoadedLocked(context)
        var changed = false
        val now = System.currentTimeMillis()
        val updatedStickers = current.stickers.map { entry ->
            if (entry.id == id) {
                changed = true
                entry.copy(lastUsedAt = now)
            } else {
                entry
            }
        }
        if (changed) {
            persistLocked(context, current.copy(stickers = updatedStickers))
        }
    }

    suspend fun deleteSticker(context: Context, id: String) = withContext(ioContext) {
        if (!context.isDirectBootUnlocked) return@withContext
        val current = ensureLoadedLocked(context)
        val target = current.stickers.firstOrNull { it.id == id } ?: return@withContext
        val updatedDismissed = if (target.sourceUri != null) {
            current.dismissedSourceUris + target.sourceUri
        } else {
            current.dismissedSourceUris
        }
        val updated = current.copy(
            stickers = current.stickers.filterNot { it.id == id },
            dismissedSourceUris = updatedDismissed
        )
        persistLocked(context, updated)

        val thumb = thumbFile(context, target)
        stickerFile(context, target).delete()
        thumb.delete()
        File(File(context.cacheDir, STICKER_PNG_CACHE_DIR_NAME), "${target.id}.png").delete()
        StickerThumbCache.remove(thumb)
    }

    suspend fun clearAll(context: Context) = withContext(ioContext) {
        if (!context.isDirectBootUnlocked) return@withContext
        val current = ensureLoadedLocked(context)
        val clearedSources = current.stickers.mapNotNull { it.sourceUri }
        val updated = current.copy(
            stickers = emptyList(),
            dismissedSourceUris = current.dismissedSourceUris + clearedSources
        )
        persistLocked(context, updated)

        val dir = stickersDir(context)
        dir.listFiles()?.forEach { file ->
            if (file.name != STICKER_METADATA_FILE_NAME) {
                file.delete()
            }
        }
        File(context.cacheDir, STICKER_PNG_CACHE_DIR_NAME).listFiles()?.forEach { it.delete() }
        StickerThumbCache.clear()
    }

    fun formatLinkedFolderDisplayName(context: Context, treeUriString: String): String {
        return try {
            val uri = Uri.parse(treeUriString)
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val readable = docId.substringAfter(':', docId)
            readable.ifBlank { uri.lastPathSegment ?: treeUriString }
        } catch (_: Exception) {
            treeUriString
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
