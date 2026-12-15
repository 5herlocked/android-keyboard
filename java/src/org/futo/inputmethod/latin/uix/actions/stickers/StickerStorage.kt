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
import androidx.datastore.preferences.core.booleanPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.futo.inputmethod.latin.BuildConfig
import org.futo.inputmethod.latin.R
import org.futo.inputmethod.latin.uix.SettingsKey
import org.futo.inputmethod.latin.uix.getUnlockedSetting
import org.futo.inputmethod.latin.uix.isDirectBootUnlocked
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream

private const val TAG = "StickerStorage"
const val STICKER_METADATA_FILE_NAME = "stickers.json"
const val MAX_SHARED_URIS = 50
internal const val MAX_INPUT_BYTES = 35 * 1024 * 1024
private const val MAX_ZIP_PACK_BYTES = 100 * 1024 * 1024
private const val MAX_ZIP_IMAGE_ENTRIES = 200
private const val MAX_ZIP_TOTAL_ENTRIES = 1000
private const val URI_READ_TIMEOUT_MS = 15_000L
private const val ZIP_COPY_TIMEOUT_MS = 30_000L
internal const val SYNC_PERSIST_CHUNK_SIZE = 20
internal const val MAX_SYNC_IMPORTS_PER_RUN = 200

val StickersWhiteOutlineSetting = SettingsKey(
    booleanPreferencesKey("stickers_white_outline_by_default"),
    false
)

private val VALID_STICKER_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,128}$")
private val ALLOWED_STICKER_MIMES = setOf("image/webp", "image/png", "image/gif")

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
    val hasOutline: Boolean = false,
    val width: Int = 0,
    val height: Int = 0
) {
    val effectiveWidth: Int
        get() = if (width > 0) width else if (!isAnimated) STICKER_CANVAS_SIZE else 0

    val effectiveHeight: Int
        get() = if (height > 0) height else if (!isAnimated) STICKER_CANVAS_SIZE else 0
}

@Serializable
data class StickerStoreData(
    val stickers: List<StickerEntry> = emptyList(),
    val linkedFolderUris: List<String> = emptyList(),
    val dismissedSourceUris: Set<String> = emptySet()
)

sealed class StickerImportResult {
    data class Imported(
        val entry: StickerEntry,
        val wasFlattenedAnimation: Boolean = false
    ) : StickerImportResult()

    data class Duplicate(val existing: StickerEntry) : StickerImportResult()
    data class Failed(val reason: String) : StickerImportResult()
}

data class BatchImportSummary(
    val imported: Int = 0,
    val duplicates: Int = 0,
    val failed: Int = 0,
    val flattenedAnimations: Int = 0
)

internal data class MetadataLoadOutcome(
    val data: StickerStoreData,
    val wasCorrupt: Boolean,
    val quarantinedFile: File? = null,
    val writeBlocked: Boolean = false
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

internal fun isValidStickerId(id: String?): Boolean {
    if (id.isNullOrEmpty()) return false
    return VALID_STICKER_ID_REGEX.matches(id)
}

internal fun isValidStickerEntry(entry: StickerEntry, stickersDir: File? = null): Boolean {
    if (!isValidStickerId(entry.id)) return false
    if (!isSafeStickerFileName(entry.fileName)) return false
    if (!isSafeStickerFileName(entry.thumbFileName)) return false
    if (entry.sizeBytes < 0L) return false

    val normalizedMime = entry.mimeType.trim().lowercase(Locale.ROOT)
    if (normalizedMime !in ALLOWED_STICKER_MIMES) return false

    val fileMime = mimeTypeForStickerFileName(entry.fileName) ?: return false
    if (fileMime != normalizedMime) return false

    if (mimeTypeForStickerFileName(entry.thumbFileName) == null) return false

    if (stickersDir != null) {
        val stickerFile = File(stickersDir, entry.fileName)
        if (!stickerFile.isFile || stickerFile.length() <= 0L) return false
    }
    return true
}

internal fun isAllowedExternalUriSchemeAndAuthority(
    scheme: String?,
    authority: String?,
    ownPackageName: String,
    resolvedProviderPackage: String?,
    ownAuthorities: Set<String> = emptySet()
): Boolean {
    if (!"content".equals(scheme, ignoreCase = true)) return false
    if (authority.isNullOrBlank()) return false
    if (authority in ownAuthorities) return false
    if (resolvedProviderPackage != null && resolvedProviderPackage == ownPackageName) return false
    return true
}

internal fun isAllowedExternalStickerUri(context: Context, uri: Uri): Boolean {
    val authority = uri.authority
    val ownAuthorities = setOf(
        STICKER_AUTHORITY,
        "${BuildConfig.APPLICATION_ID}.clipboard",
        "${BuildConfig.APPLICATION_ID}.font"
    )
    val resolvedPkg = if (!authority.isNullOrBlank()) {
        try {
            context.packageManager.resolveContentProvider(authority, 0)?.packageName
        } catch (_: Exception) {
            null
        }
    } else {
        null
    }
    return isAllowedExternalUriSchemeAndAuthority(
        scheme = uri.scheme,
        authority = authority,
        ownPackageName = context.packageName,
        resolvedProviderPackage = resolvedPkg,
        ownAuthorities = ownAuthorities
    )
}

internal fun formatBatchImportToast(context: Context, summary: BatchImportSummary): String {
    return when {
        summary.imported == 1 && summary.duplicates == 0 && summary.flattenedAnimations > 0 ->
            context.getString(R.string.action_stickers_toast_saved_flattened)
        summary.imported == 1 && summary.duplicates == 0 ->
            context.getString(R.string.action_stickers_toast_saved_one)
        summary.imported > 0 && summary.flattenedAnimations > 0 ->
            context.getString(R.string.action_stickers_toast_saved_many_flattened, summary.imported)
        summary.imported > 0 ->
            context.getString(R.string.action_stickers_toast_saved_many, summary.imported)
        summary.duplicates > 0 ->
            context.getString(R.string.action_stickers_toast_already_saved)
        else ->
            context.getString(R.string.action_stickers_toast_save_failed)
    }
}

internal fun formatSyncToast(context: Context, summary: BatchImportSummary): String {
    return when {
        summary.imported > 0 ->
            context.getString(R.string.action_stickers_toast_synced_added, summary.imported)
        summary.failed > 0 ->
            context.getString(R.string.action_stickers_toast_sync_failed)
        else ->
            context.getString(R.string.action_stickers_toast_synced_up_to_date)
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

internal fun shouldSkipSafDisplayName(displayName: String?): Boolean {
    if (displayName == null) return false
    return displayName.startsWith(".")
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

private fun copyBoundedToFile(stream: InputStream, dst: File, maxBytes: Int): Boolean {
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    FileOutputStream(dst).use { out ->
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) return false
            out.write(buffer, 0, read)
        }
        out.flush()
    }
    return total > 0L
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

internal fun sha256Hex(bytes: ByteArray): String {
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

internal fun loadMetadataFromDir(
    dir: File,
    metaFile: File,
    json: Json = StickerStorage.json,
    nowMs: Long = System.currentTimeMillis()
): MetadataLoadOutcome {
    val bakFile = File(metaFile.parentFile ?: dir, "${metaFile.name}.bak")
    val readableFile = when {
        bakFile.isFile -> bakFile
        metaFile.isFile -> metaFile
        else -> return MetadataLoadOutcome(StickerStoreData(), wasCorrupt = false)
    }

    return try {
        val raw = readableFile.readBytes().decodeToString()
        val decoded = json.decodeFromString<StickerStoreData>(raw)
        val validStickers = decoded.stickers.mapNotNull { entry ->
            val normalizedMime = entry.mimeType.trim().lowercase(Locale.ROOT)
            val normalized = if (normalizedMime != entry.mimeType) {
                entry.copy(mimeType = normalizedMime)
            } else {
                entry
            }
            if (isValidStickerEntry(normalized, dir)) normalized else null
        }
        val cleaned = if (validStickers != decoded.stickers) {
            decoded.copy(stickers = validStickers)
        } else {
            decoded
        }
        MetadataLoadOutcome(data = cleaned, wasCorrupt = false)
    } catch (_: Exception) {
        val quarantined = quarantineCorruptMetadata(dir, metaFile, bakFile, nowMs)
        if (quarantined != null) {
            val recovered = recoverEntriesFromDir(dir)
            MetadataLoadOutcome(
                data = StickerStoreData(stickers = recovered),
                wasCorrupt = true,
                quarantinedFile = quarantined,
                writeBlocked = false
            )
        } else {
            MetadataLoadOutcome(
                data = StickerStoreData(),
                wasCorrupt = true,
                quarantinedFile = null,
                writeBlocked = true
            )
        }
    }
}

private fun quarantineCorruptMetadata(
    dir: File,
    metaFile: File,
    bakFile: File,
    nowMs: Long
): File? {
    var quarantined: File? = null
    if (metaFile.exists()) {
        val target = uniqueCorruptFile(dir, metaFile.name, nowMs)
        if (!metaFile.renameTo(target)) {
            return null
        }
        quarantined = target
    }
    if (bakFile.exists()) {
        val bakTarget = uniqueCorruptFile(dir, bakFile.name, nowMs)
        if (!bakFile.renameTo(bakTarget)) {
            return null
        }
        if (quarantined == null) {
            quarantined = bakTarget
        }
    }
    return quarantined
}

private fun uniqueCorruptFile(dir: File, baseName: String, nowMs: Long): File {
    var candidate = File(dir, "$baseName.corrupt-$nowMs")
    var suffix = 1
    while (candidate.exists()) {
        candidate = File(dir, "$baseName.corrupt-$nowMs-$suffix")
        suffix++
    }
    return candidate
}

private fun recoverEntriesFromDir(dir: File): List<StickerEntry> {
    val files = dir.listFiles() ?: return emptyList()
    val result = mutableListOf<StickerEntry>()
    val seenIds = HashSet<String>()

    for (file in files.sortedBy { it.lastModified() }) {
        if (!file.isFile) continue
        val name = file.name
        if (name == STICKER_METADATA_FILE_NAME || name.startsWith("$STICKER_METADATA_FILE_NAME.")) continue
        if (name.endsWith("_thumb.webp", ignoreCase = true)) continue
        val mime = mimeTypeForStickerFileName(name) ?: continue
        if (file.length() <= 0L || file.length() > MAX_INPUT_BYTES) continue

        val stem = name.substringBeforeLast('.')
        val rawId = stem.removeSuffix("_outlined")
        if (!isValidStickerId(rawId) || rawId in seenIds) continue

        val bytes = try {
            file.readBytes()
        } catch (_: Exception) {
            continue
        }
        val animated = when (mime) {
            "image/webp" -> StickerNormalizer.isAnimatedWebP(bytes)
            "image/gif" -> StickerNormalizer.isAnimatedGif(bytes)
            else -> false
        }
        val dims = when {
            animated && mime == "image/webp" -> StickerNormalizer.parseWebPCanvasSize(bytes)
            animated && mime == "image/gif" -> StickerNormalizer.parseGifLogicalScreenSize(bytes)
            !animated -> STICKER_CANVAS_SIZE to STICKER_CANVAS_SIZE
            else -> null
        }
        val preferredThumb = "${stem}_thumb.webp"
        val thumbName = if (File(dir, preferredThumb).isFile) preferredThumb else name

        seenIds.add(rawId)
        result.add(
            StickerEntry(
                id = rawId,
                fileName = name,
                thumbFileName = thumbName,
                mimeType = mime,
                sizeBytes = file.length(),
                isAnimated = animated,
                pinned = false,
                createdAt = file.lastModified().coerceAtLeast(1L),
                lastUsedAt = 0L,
                contentHash = sha256Hex(bytes),
                sourceUri = null,
                hasOutline = stem.endsWith("_outlined"),
                width = dims?.first ?: 0,
                height = dims?.second ?: 0
            )
        )
    }
    return result
}

internal fun sweepOrphanStickerFiles(
    stickersDir: File,
    pngCacheDir: File?,
    validEntries: List<StickerEntry>
): Int {
    var deleted = 0
    val referencedNames = HashSet<String>(validEntries.size * 2)
    val referencedIds = HashSet<String>(validEntries.size)
    for (entry in validEntries) {
        referencedNames.add(entry.fileName)
        referencedNames.add(entry.thumbFileName)
        referencedIds.add(entry.id)
    }

    stickersDir.listFiles()?.forEach { file ->
        if (!file.isFile) return@forEach
        val name = file.name
        if (name == STICKER_METADATA_FILE_NAME || name.startsWith("$STICKER_METADATA_FILE_NAME.")) {
            return@forEach
        }
        val isTemp = name.endsWith(".tmp", ignoreCase = true)
        val isStickerAsset = mimeTypeForStickerFileName(name) != null
        if ((isTemp || isStickerAsset) && name !in referencedNames) {
            if (file.delete()) deleted++
        }
    }

    pngCacheDir?.listFiles()?.forEach { file ->
        if (!file.isFile) return@forEach
        val name = file.name
        val isTemp = name.endsWith(".tmp", ignoreCase = true)
        val stem = if (name.endsWith(".png", ignoreCase = true)) name.dropLast(4) else null
        if (isTemp || (stem != null && stem !in referencedIds)) {
            if (file.delete()) deleted++
        }
    }

    return deleted
}

internal fun mergeRestoredStickerDirs(
    current: StickerStoreData,
    stagedDir: File,
    targetDir: File,
    destructive: Boolean,
    json: Json = StickerStorage.json
): StickerStoreData {
    if (!targetDir.exists()) {
        targetDir.mkdirs()
    }

    val stagedMeta = File(stagedDir, STICKER_METADATA_FILE_NAME)
    val restoredValid = if (stagedMeta.isFile) {
        try {
            val decoded = json.decodeFromString<StickerStoreData>(stagedMeta.readBytes().decodeToString())
            decoded.stickers.mapNotNull { entry ->
                val normalized = entry.copy(mimeType = entry.mimeType.trim().lowercase(Locale.ROOT))
                if (isValidStickerEntry(normalized, stagedDir)) normalized else null
            }
        } catch (_: Exception) {
            emptyList()
        }
    } else {
        emptyList()
    }

    if (destructive) {
        targetDir.listFiles()?.forEach { file ->
            if (file.name != STICKER_METADATA_FILE_NAME &&
                !file.name.startsWith("$STICKER_METADATA_FILE_NAME.")
            ) {
                file.delete()
            }
        }
        val copied = mutableListOf<StickerEntry>()
        for (entry in restoredValid) {
            val srcSticker = File(stagedDir, entry.fileName)
            val dstSticker = File(targetDir, entry.fileName)
            srcSticker.copyTo(dstSticker, overwrite = true)

            val srcThumb = File(stagedDir, entry.thumbFileName)
            val finalThumbName = if (srcThumb.isFile && entry.thumbFileName != entry.fileName) {
                srcThumb.copyTo(File(targetDir, entry.thumbFileName), overwrite = true)
                entry.thumbFileName
            } else {
                entry.fileName
            }

            copied.add(
                entry.copy(
                    thumbFileName = finalThumbName,
                    sourceUri = null
                )
            )
        }
        return StickerStoreData(
            stickers = copied,
            linkedFolderUris = emptyList(),
            dismissedSourceUris = emptySet()
        )
    }

    // Non-destructive merge: keep existing stickers and local linkedFolderUris, merge new restored stickers
    val existingHashes = current.stickers.map { it.contentHash }.toHashSet()
    val existingIds = current.stickers.map { it.id }.toHashSet()
    val existingFileNames = current.stickers.flatMap { listOf(it.fileName, it.thumbFileName) }.toHashSet()
    val mergedStickers = current.stickers.toMutableList()

    for (entry in restoredValid) {
        if (entry.contentHash in existingHashes) continue

        val ext = entry.fileName.substringAfterLast('.', "webp").lowercase(Locale.ROOT)
        val needsNewId = entry.id in existingIds || entry.fileName in existingFileNames
        val finalId = if (needsNewId) UUID.randomUUID().toString() else entry.id
        val finalFileName = if (needsNewId) "$finalId.$ext" else entry.fileName
        val srcThumb = File(stagedDir, entry.thumbFileName)
        val hasSeparateThumb = srcThumb.isFile && entry.thumbFileName != entry.fileName
        val finalThumbName = when {
            !hasSeparateThumb -> finalFileName
            needsNewId || entry.thumbFileName in existingFileNames -> "${finalId}_thumb.webp"
            else -> entry.thumbFileName
        }

        File(stagedDir, entry.fileName).copyTo(File(targetDir, finalFileName), overwrite = true)
        if (hasSeparateThumb) {
            srcThumb.copyTo(File(targetDir, finalThumbName), overwrite = true)
        }

        existingHashes.add(entry.contentHash)
        existingIds.add(finalId)
        existingFileNames.add(finalFileName)
        existingFileNames.add(finalThumbName)

        mergedStickers.add(
            entry.copy(
                id = finalId,
                fileName = finalFileName,
                thumbFileName = finalThumbName,
                sourceUri = null
            )
        )
    }

    return current.copy(stickers = mergedStickers)
}

object StickerStorage {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val ioContext = Dispatchers.IO.limitedParallelism(1)

    // Unmanaged IO scope so a hung external ContentProvider pipe can be abandoned on timeout
    // without blocking ioContext or the caller's coroutine.
    private val uriReadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _state = MutableStateFlow(StickerStoreData())
    val state: StateFlow<StickerStoreData> = _state.asStateFlow()

    @Volatile
    private var loaded = false

    @Volatile
    private var metadataWriteBlocked = false

    // Accessed only on ioContext
    private val unpersistedFiles = mutableListOf<File>()

    fun stickersDir(context: Context): File = File(context.filesDir, STICKER_DIR_NAME)

    fun metadataFile(context: Context): File = File(stickersDir(context), STICKER_METADATA_FILE_NAME)

    fun stickerFile(context: Context, entry: StickerEntry): File =
        File(stickersDir(context), entry.fileName)

    fun thumbFile(context: Context, entry: StickerEntry): File =
        File(stickersDir(context), entry.thumbFileName)

    private fun pngCacheDir(context: Context): File =
        File(context.cacheDir, STICKER_PNG_CACHE_DIR_NAME)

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
        val outcome = loadMetadataFromDir(dir, meta, json)
        metadataWriteBlocked = outcome.writeBlocked
        if (outcome.wasCorrupt) {
            Log.e(
                TAG,
                "Sticker metadata was corrupt; quarantined=${outcome.quarantinedFile?.name}, " +
                    "recovered=${outcome.data.stickers.size}, writeBlocked=${outcome.writeBlocked}"
            )
        } else if (dir.isDirectory) {
            sweepOrphanStickerFiles(dir, pngCacheDir(context), outcome.data.stickers)
        }
        _state.value = outcome.data
        loaded = true
        return outcome.data
    }

    private suspend fun persistLocked(context: Context, data: StickerStoreData) {
        if (!context.isDirectBootUnlocked) return
        if (metadataWriteBlocked) {
            throw IllegalStateException("Sticker metadata is corrupt and write-protected")
        }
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
        unpersistedFiles.clear()
        _state.value = data
        loaded = true
    }

    private fun rollbackUnpersistedLocked(context: Context) {
        unpersistedFiles.forEach { it.delete() }
        unpersistedFiles.clear()
        loaded = false
        loadLocked(context)
    }

    private suspend fun readUriBytesSafely(
        context: Context,
        uri: Uri,
        timeoutMs: Long = URI_READ_TIMEOUT_MS
    ): ByteArray? {
        if (!isAllowedExternalStickerUri(context, uri)) {
            Log.w(TAG, "Rejected disallowed sticker URI scheme/authority")
            return null
        }

        val deferred = CompletableDeferred<ByteArray?>()
        val streamRef = AtomicReference<InputStream?>(null)
        uriReadScope.launch {
            try {
                val stream = context.contentResolver.openInputStream(uri)
                if (stream == null) {
                    deferred.complete(null)
                    return@launch
                }
                streamRef.set(stream)
                val bytes = stream.use { readBoundedBytes(it, MAX_INPUT_BYTES) }
                streamRef.set(null)
                deferred.complete(bytes)
            } catch (_: Exception) {
                streamRef.getAndSet(null)?.let {
                    try {
                        it.close()
                    } catch (_: Exception) {
                    }
                }
                deferred.complete(null)
            }
        }

        val result = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            if (!deferred.isCompleted) {
                streamRef.getAndSet(null)?.let {
                    try {
                        it.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return result
    }

    private suspend fun copyUriToTempFileSafely(
        context: Context,
        uri: Uri,
        tempFile: File,
        timeoutMs: Long = ZIP_COPY_TIMEOUT_MS
    ): Boolean {
        if (!isAllowedExternalStickerUri(context, uri)) {
            Log.w(TAG, "Rejected disallowed ZIP URI scheme/authority")
            return false
        }

        val deferred = CompletableDeferred<Boolean>()
        val streamRef = AtomicReference<InputStream?>(null)
        uriReadScope.launch {
            try {
                val stream = context.contentResolver.openInputStream(uri)
                if (stream == null) {
                    deferred.complete(false)
                    return@launch
                }
                streamRef.set(stream)
                val ok = stream.use { copyBoundedToFile(it, tempFile, MAX_ZIP_PACK_BYTES) }
                streamRef.set(null)
                deferred.complete(ok)
            } catch (_: Exception) {
                streamRef.getAndSet(null)?.let {
                    try {
                        it.close()
                    } catch (_: Exception) {
                    }
                }
                deferred.complete(false)
            }
        }

        val ok = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        } finally {
            if (!deferred.isCompleted) {
                streamRef.getAndSet(null)?.let {
                    try {
                        it.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return ok
    }

    private suspend fun readOutlinePreference(context: Context): Boolean {
        return try {
            context.getUnlockedSetting(StickersWhiteOutlineSetting)
                ?: StickersWhiteOutlineSetting.default
        } catch (_: Exception) {
            StickersWhiteOutlineSetting.default
        }
    }

    private data class PreparedSticker(
        val contentHash: String,
        val normalized: NormalizedSticker
    )

    private suspend fun prepareBytesOffLane(
        rawBytes: ByteArray,
        addWhiteOutline: Boolean,
        knownHashes: Set<String>
    ): Pair<String, NormalizedSticker?> = withContext(Dispatchers.Default) {
        val hash = sha256Hex(rawBytes)
        if (hash in knownHashes) {
            return@withContext hash to null
        }
        val normalized = StickerNormalizer.normalizeImage(
            inputBytes = rawBytes,
            addWhiteOutline = addWhiteOutline
        )
        hash to normalized
    }

    private fun stagePreparedLocked(
        context: Context,
        current: StickerStoreData,
        contentHash: String,
        normalized: NormalizedSticker?,
        sourceUri: String?
    ): Pair<StickerStoreData, StickerImportResult> {
        val existing = current.stickers.firstOrNull { it.contentHash == contentHash }
        if (existing != null) {
            return current to StickerImportResult.Duplicate(existing)
        }
        if (normalized == null) {
            return current to StickerImportResult.Failed("Could not decode image")
        }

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
            writeBytesDurably(stickerOut, normalized.bytes)
            writeBytesDurably(thumbOut, normalized.thumbBytes)
        } catch (e: Exception) {
            stickerOut.delete()
            thumbOut.delete()
            return current to StickerImportResult.Failed("Could not write sticker file: ${e.message}")
        }
        unpersistedFiles.add(stickerOut)
        unpersistedFiles.add(thumbOut)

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
            hasOutline = normalized.hasOutline,
            width = normalized.width,
            height = normalized.height
        )

        val updated = current.copy(stickers = current.stickers + entry)
        return updated to StickerImportResult.Imported(
            entry = entry,
            wasFlattenedAnimation = normalized.wasFlattenedAnimation
        )
    }

    suspend fun importFromUri(context: Context, uri: Uri): StickerImportResult {
        if (!context.isDirectBootUnlocked) {
            return StickerImportResult.Failed("Device is locked")
        }
        val bytes = readUriBytesSafely(context, uri)
            ?: return StickerImportResult.Failed("Image is empty, disallowed, timed out, or exceeds size limit")
        if (bytes.isEmpty()) {
            return StickerImportResult.Failed("Empty image")
        }

        val addOutline = readOutlinePreference(context)
        val snapshotHashes = load(context).stickers.map { it.contentHash }.toHashSet()
        val (hash, preNormalized) = prepareBytesOffLane(bytes, addOutline, snapshotHashes)

        return withContext(ioContext) {
            val current = ensureLoadedLocked(context)
            val normalized = if (preNormalized == null && current.stickers.none { it.contentHash == hash }) {
                StickerNormalizer.normalizeImage(bytes, addWhiteOutline = addOutline)
            } else {
                preNormalized
            }
            val (staged, result) = stagePreparedLocked(
                context = context,
                current = current,
                contentHash = hash,
                normalized = normalized,
                sourceUri = null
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
                    rollbackUnpersistedLocked(context)
                    throw e
                }
            }
            result
        }
    }

    suspend fun importFromUris(context: Context, uris: List<Uri>): BatchImportSummary {
        if (!context.isDirectBootUnlocked) {
            return BatchImportSummary(failed = uris.size)
        }
        val cappedUris = uris.take(MAX_SHARED_URIS)
        val addOutline = readOutlinePreference(context)
        load(context)

        var imported = 0
        var duplicates = 0
        var failed = 0
        var flattened = 0
        var dirtySincePersist = 0

        try {
            for (uri in cappedUris) {
                yield()
                val bytes = readUriBytesSafely(context, uri)
                if (bytes == null || bytes.isEmpty()) {
                    failed++
                    continue
                }

                val snapshotHashes = _state.value.stickers.map { it.contentHash }.toHashSet()
                val (hash, preNormalized) = prepareBytesOffLane(bytes, addOutline, snapshotHashes)

                val result = withContext(ioContext) {
                    val current = ensureLoadedLocked(context)
                    val normalized = if (preNormalized == null && current.stickers.none { it.contentHash == hash }) {
                        StickerNormalizer.normalizeImage(bytes, addWhiteOutline = addOutline)
                    } else {
                        preNormalized
                    }
                    val (next, res) = stagePreparedLocked(
                        context = context,
                        current = current,
                        contentHash = hash,
                        normalized = normalized,
                        sourceUri = null
                    )
                    val uriStr = uri.toString()
                    val cleanedNext = if (uriStr in next.dismissedSourceUris) {
                        next.copy(dismissedSourceUris = next.dismissedSourceUris - uriStr)
                    } else {
                        next
                    }
                    if (cleanedNext != current) {
                        _state.value = cleanedNext
                        dirtySincePersist++
                        if (dirtySincePersist >= SYNC_PERSIST_CHUNK_SIZE) {
                            try {
                                persistLocked(context, cleanedNext)
                                dirtySincePersist = 0
                            } catch (e: Exception) {
                                rollbackUnpersistedLocked(context)
                                throw e
                            }
                        }
                    }
                    res
                }

                when (result) {
                    is StickerImportResult.Imported -> {
                        imported++
                        if (result.wasFlattenedAnimation) flattened++
                    }
                    is StickerImportResult.Duplicate -> duplicates++
                    is StickerImportResult.Failed -> failed++
                }
            }
        } finally {
            if (dirtySincePersist > 0) {
                withContext(ioContext + NonCancellable) {
                    try {
                        persistLocked(context, _state.value)
                    } catch (e: Exception) {
                        rollbackUnpersistedLocked(context)
                        throw e
                    }
                }
            }
        }

        return BatchImportSummary(
            imported = imported,
            duplicates = duplicates,
            failed = failed,
            flattenedAnimations = flattened
        )
    }

    suspend fun importFromFile(
        context: Context,
        file: File
    ): StickerImportResult {
        if (!context.isDirectBootUnlocked) {
            return StickerImportResult.Failed("Device is locked")
        }
        if (!file.isFile) {
            return StickerImportResult.Failed("Source file not found")
        }
        if (file.length() > MAX_INPUT_BYTES) {
            return StickerImportResult.Failed("Image is too large")
        }

        val bytes = withContext(Dispatchers.IO) {
            try {
                file.readBytes()
            } catch (_: Exception) {
                null
            }
        } ?: return StickerImportResult.Failed("Could not read file")
        if (bytes.isEmpty()) {
            return StickerImportResult.Failed("Empty image")
        }

        val addOutline = readOutlinePreference(context)
        val snapshotHashes = load(context).stickers.map { it.contentHash }.toHashSet()
        val (hash, preNormalized) = prepareBytesOffLane(bytes, addOutline, snapshotHashes)

        return withContext(ioContext) {
            val current = ensureLoadedLocked(context)
            val normalized = if (preNormalized == null && current.stickers.none { it.contentHash == hash }) {
                StickerNormalizer.normalizeImage(bytes, addWhiteOutline = addOutline)
            } else {
                preNormalized
            }
            val (staged, result) = stagePreparedLocked(
                context = context,
                current = current,
                contentHash = hash,
                normalized = normalized,
                sourceUri = null
            )
            if (result is StickerImportResult.Imported) {
                try {
                    persistLocked(context, staged)
                } catch (e: Exception) {
                    rollbackUnpersistedLocked(context)
                    throw e
                }
            }
            result
        }
    }

    suspend fun importZipPack(context: Context, uri: Uri): BatchImportSummary {
        if (!context.isDirectBootUnlocked) {
            return BatchImportSummary(failed = 1)
        }
        val tempZip = withContext(Dispatchers.IO) {
            File.createTempFile("sticker_pack_", ".zip", context.cacheDir)
        }
        try {
            val copied = copyUriToTempFileSafely(context, uri, tempZip)
            if (!copied) {
                return BatchImportSummary(failed = 1)
            }

            val addOutline = readOutlinePreference(context)
            load(context)

            var imported = 0
            var duplicates = 0
            var failed = 0
            var flattened = 0
            var dirtySincePersist = 0
            var processedImages = 0
            var totalEntries = 0

            try {
                ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                    while (processedImages < MAX_ZIP_IMAGE_ENTRIES && totalEntries < MAX_ZIP_TOTAL_ENTRIES) {
                        yield()
                        val entry = zis.nextEntry ?: break
                        totalEntries++
                        try {
                            val name = entry.name
                            if (entry.isDirectory || shouldSkipZipEntry(name)) {
                                continue
                            }
                            if (mimeForZipImageExtension(name) == null) continue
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

                            val snapshotHashes = _state.value.stickers.map { it.contentHash }.toHashSet()
                            val (hash, preNormalized) = prepareBytesOffLane(bytes, addOutline, snapshotHashes)

                            val result = withContext(ioContext) {
                                val current = ensureLoadedLocked(context)
                                val normalized = if (preNormalized == null && current.stickers.none { it.contentHash == hash }) {
                                    StickerNormalizer.normalizeImage(bytes, addWhiteOutline = addOutline)
                                } else {
                                    preNormalized
                                }
                                val (next, res) = stagePreparedLocked(
                                    context = context,
                                    current = current,
                                    contentHash = hash,
                                    normalized = normalized,
                                    sourceUri = null
                                )
                                if (res is StickerImportResult.Imported) {
                                    _state.value = next
                                    dirtySincePersist++
                                    if (dirtySincePersist >= SYNC_PERSIST_CHUNK_SIZE) {
                                        try {
                                            persistLocked(context, next)
                                            dirtySincePersist = 0
                                        } catch (e: Exception) {
                                            rollbackUnpersistedLocked(context)
                                            throw e
                                        }
                                    }
                                }
                                res
                            }

                            when (result) {
                                is StickerImportResult.Imported -> {
                                    imported++
                                    if (result.wasFlattenedAnimation) flattened++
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
                if (dirtySincePersist > 0) {
                    withContext(ioContext + NonCancellable) {
                        try {
                            persistLocked(context, _state.value)
                        } catch (e: Exception) {
                            rollbackUnpersistedLocked(context)
                            throw e
                        }
                    }
                }
            }

            return BatchImportSummary(
                imported = imported,
                duplicates = duplicates,
                failed = failed,
                flattenedAnimations = flattened
            )
        } finally {
            tempZip.delete()
        }
    }

    suspend fun addLinkedFolder(context: Context, treeUri: Uri): BatchImportSummary {
        if (!context.isDirectBootUnlocked) {
            return BatchImportSummary()
        }
        withContext(ioContext) {
            val current = ensureLoadedLocked(context)
            try {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                Log.w(TAG, "Could not persist read permission for linked folder", e)
            }

            val uriStr = treeUri.toString()
            if (uriStr !in current.linkedFolderUris) {
                persistLocked(
                    context,
                    current.copy(linkedFolderUris = current.linkedFolderUris + uriStr)
                )
            }
        }
        return syncSingleFolder(context, treeUri)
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

    suspend fun syncLinkedFolders(context: Context): BatchImportSummary {
        if (!context.isDirectBootUnlocked) {
            return BatchImportSummary()
        }
        val linkedFolders = load(context).linkedFolderUris
        var imported = 0
        var duplicates = 0
        var failed = 0
        var flattened = 0

        for (treeUriStr in linkedFolders) {
            val summary = try {
                syncSingleFolder(context, Uri.parse(treeUriStr))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Failed syncing linked folder", e)
                BatchImportSummary(failed = 1)
            }
            imported += summary.imported
            duplicates += summary.duplicates
            failed += summary.failed
            flattened += summary.flattenedAnimations
        }

        return BatchImportSummary(
            imported = imported,
            duplicates = duplicates,
            failed = failed,
            flattenedAnimations = flattened
        )
    }

    private data class SafCandidate(val uri: Uri, val uriString: String)

    private suspend fun querySafCandidatesOffLane(
        context: Context,
        treeUri: Uri,
        existingSourceUris: Set<String>,
        dismissedSourceUris: Set<String>
    ): List<SafCandidate>? {
        val treeDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: Exception) {
            Log.w(TAG, "Invalid linked folder tree URI", e)
            return null
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )

        val deferred = CompletableDeferred<List<SafCandidate>?>()
        uriReadScope.launch {
            try {
                val cursor = context.contentResolver.query(childrenUri, projection, null, null, null)
                if (cursor == null) {
                    deferred.complete(null)
                    return@launch
                }
                val candidates = mutableListOf<SafCandidate>()
                cursor.use { c ->
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    if (idIdx < 0) {
                        deferred.complete(emptyList())
                        return@launch
                    }

                    while (c.moveToNext() && candidates.size < MAX_SYNC_IMPORTS_PER_RUN) {
                        val docId = c.getString(idIdx) ?: continue
                        val displayName = if (nameIdx >= 0) c.getString(nameIdx) else null
                        if (shouldSkipSafDisplayName(displayName)) continue

                        val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                        if (mime == null || !mime.startsWith("image/", ignoreCase = true)) continue

                        if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                            val size = c.getLong(sizeIdx)
                            if (size <= 0L || size > MAX_INPUT_BYTES) continue
                        }

                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val docUriStr = docUri.toString()
                        if (docUriStr in existingSourceUris || docUriStr in dismissedSourceUris) {
                            continue
                        }
                        candidates.add(SafCandidate(docUri, docUriStr))
                    }
                }
                deferred.complete(candidates)
            } catch (e: Exception) {
                Log.w(TAG, "Could not query linked folder", e)
                deferred.complete(null)
            }
        }

        return withTimeoutOrNull(URI_READ_TIMEOUT_MS) { deferred.await() }
    }

    private suspend fun syncSingleFolder(
        context: Context,
        treeUri: Uri
    ): BatchImportSummary {
        val initial = load(context)
        val existingSourceUris = initial.stickers.mapNotNull { it.sourceUri }.toHashSet()
        val candidates = querySafCandidatesOffLane(
            context = context,
            treeUri = treeUri,
            existingSourceUris = existingSourceUris,
            dismissedSourceUris = initial.dismissedSourceUris
        ) ?: return BatchImportSummary(failed = 1)

        if (candidates.isEmpty()) return BatchImportSummary()

        val addOutline = readOutlinePreference(context)
        var imported = 0
        var duplicates = 0
        var failed = 0
        var flattened = 0
        var dirtySincePersist = 0

        try {
            for (candidate in candidates) {
                yield()
                val bytes = readUriBytesSafely(context, candidate.uri)
                if (bytes == null || bytes.isEmpty()) {
                    failed++
                    continue
                }

                val snapshotHashes = _state.value.stickers.map { it.contentHash }.toHashSet()
                val (hash, preNormalized) = prepareBytesOffLane(bytes, addOutline, snapshotHashes)

                val result = withContext(ioContext) {
                    val current = ensureLoadedLocked(context)
                    if (candidate.uriString in current.dismissedSourceUris ||
                        current.stickers.any { it.sourceUri == candidate.uriString }
                    ) {
                        return@withContext null
                    }

                    val normalized = if (preNormalized == null && current.stickers.none { it.contentHash == hash }) {
                        StickerNormalizer.normalizeImage(bytes, addWhiteOutline = addOutline)
                    } else {
                        preNormalized
                    }
                    val (next, res) = stagePreparedLocked(
                        context = context,
                        current = current,
                        contentHash = hash,
                        normalized = normalized,
                        sourceUri = candidate.uriString
                    )

                    val updatedState = when (res) {
                        is StickerImportResult.Imported -> next
                        is StickerImportResult.Duplicate -> {
                            val existing = res.existing
                            if (existing.sourceUri == null) {
                                current.copy(
                                    stickers = current.stickers.map { entry ->
                                        if (entry.id == existing.id) {
                                            entry.copy(sourceUri = candidate.uriString)
                                        } else {
                                            entry
                                        }
                                    }
                                )
                            } else if (existing.sourceUri != candidate.uriString) {
                                current.copy(
                                    dismissedSourceUris = current.dismissedSourceUris + candidate.uriString
                                )
                            } else {
                                current
                            }
                        }
                        is StickerImportResult.Failed -> current
                    }

                    if (updatedState != current) {
                        _state.value = updatedState
                        dirtySincePersist++
                        if (dirtySincePersist >= SYNC_PERSIST_CHUNK_SIZE) {
                            try {
                                persistLocked(context, updatedState)
                                dirtySincePersist = 0
                            } catch (e: Exception) {
                                rollbackUnpersistedLocked(context)
                                throw e
                            }
                        }
                    }
                    res
                }

                when (result) {
                    is StickerImportResult.Imported -> {
                        imported++
                        if (result.wasFlattenedAnimation) flattened++
                    }
                    is StickerImportResult.Duplicate -> duplicates++
                    is StickerImportResult.Failed -> failed++
                    null -> {}
                }
            }
        } finally {
            if (dirtySincePersist > 0) {
                withContext(ioContext + NonCancellable) {
                    try {
                        persistLocked(context, _state.value)
                    } catch (e: Exception) {
                        rollbackUnpersistedLocked(context)
                        throw e
                    }
                }
            }
        }

        return BatchImportSummary(
            imported = imported,
            duplicates = duplicates,
            failed = failed,
            flattenedAnimations = flattened
        )
    }

    suspend fun restoreFrom(
        context: Context,
        stagedDir: File,
        destructive: Boolean
    ) = withContext(ioContext) {
        if (!context.isDirectBootUnlocked) return@withContext
        val current = if (destructive) StickerStoreData() else ensureLoadedLocked(context)
        if (destructive) {
            metadataWriteBlocked = false
        }

        val dir = stickersDir(context)
        val merged = mergeRestoredStickerDirs(
            current = current,
            stagedDir = stagedDir,
            targetDir = dir,
            destructive = destructive,
            json = json
        )

        StickerThumbCache.clear()
        pngCacheDir(context).listFiles()?.forEach { it.delete() }
        persistLocked(context, merged)
        sweepOrphanStickerFiles(dir, pngCacheDir(context), merged.stickers)
    }

    suspend fun applyWhiteOutlineToSticker(context: Context, id: String): Boolean =
        withContext(ioContext) {
            if (!context.isDirectBootUnlocked) return@withContext false
            if (!isValidStickerId(id)) return@withContext false
            val current = ensureLoadedLocked(context)
            val target = current.stickers.firstOrNull { it.id == id } ?: return@withContext false
            if (target.isAnimated || target.hasOutline) return@withContext false

            val dir = stickersDir(context)
            val srcFile = File(dir, target.fileName)
            if (!srcFile.isFile) return@withContext false

            val outlined = StickerNormalizer.addWhiteOutlineToExisting(srcFile)
                ?: return@withContext false

            // Write to fresh filenames so old files remain untouched if persistLocked fails (L7).
            val newFileName = "${target.id}_outlined.${outlined.extension}"
            val newThumbName = "${target.id}_outlined_thumb.webp"
            val dstFile = File(dir, newFileName)
            val dstThumb = File(dir, newThumbName)

            val oldFile = File(dir, target.fileName)
            val oldThumb = File(dir, target.thumbFileName)

            try {
                writeBytesDurably(dstFile, outlined.bytes)
                writeBytesDurably(dstThumb, outlined.thumbBytes)

                // Evict caches BEFORE persistLocked updates _state (M4).
                StickerThumbCache.remove(oldThumb)
                StickerThumbCache.remove(dstThumb)
                File(pngCacheDir(context), "${target.id}.png").delete()

                val updatedStickers = current.stickers.map { entry ->
                    if (entry.id == id) {
                        entry.copy(
                            fileName = newFileName,
                            thumbFileName = newThumbName,
                            mimeType = outlined.mimeType,
                            sizeBytes = outlined.bytes.size.toLong(),
                            hasOutline = true,
                            width = outlined.width,
                            height = outlined.height
                        )
                    } else {
                        entry
                    }
                }
                persistLocked(context, current.copy(stickers = updatedStickers))

                if (oldFile.name != dstFile.name) {
                    oldFile.delete()
                }
                if (oldThumb.name != dstThumb.name) {
                    oldThumb.delete()
                }
                true
            } catch (e: Exception) {
                if (dstFile.name != oldFile.name) dstFile.delete()
                if (dstThumb.name != oldThumb.name) dstThumb.delete()
                throw e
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
        if (!isValidStickerId(id)) return@withContext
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
        val thumb = thumbFile(context, target)
        StickerThumbCache.remove(thumb)
        File(pngCacheDir(context), "${target.id}.png").delete()

        persistLocked(context, updated)

        stickerFile(context, target).delete()
        thumb.delete()
    }

    suspend fun clearAll(context: Context) = withContext(ioContext) {
        if (!context.isDirectBootUnlocked) return@withContext
        val current = ensureLoadedLocked(context)
        metadataWriteBlocked = false
        // Clear dismissedSourceUris so manual Refresh can re-import from linked folders (M3).
        val updated = current.copy(
            stickers = emptyList(),
            dismissedSourceUris = emptySet()
        )
        StickerThumbCache.clear()
        pngCacheDir(context).listFiles()?.forEach { it.delete() }
        persistLocked(context, updated)

        val dir = stickersDir(context)
        dir.listFiles()?.forEach { file ->
            if (file.name != STICKER_METADATA_FILE_NAME &&
                !file.name.startsWith("$STICKER_METADATA_FILE_NAME.")
            ) {
                file.delete()
            }
        }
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
}
