package org.futo.inputmethod.latin.uix.actions.stickers

import android.content.Context
import android.content.res.Resources
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.futo.inputmethod.latin.R
import org.futo.inputmethod.latin.common.Constants
import org.futo.inputmethod.latin.uix.Action
import org.futo.inputmethod.latin.uix.ActionWindow
import org.futo.inputmethod.latin.uix.DialogRequestItem
import org.futo.inputmethod.latin.uix.KeyboardManagerForAction
import org.futo.inputmethod.latin.uix.LocalKeyboardScheme
import org.futo.inputmethod.latin.uix.PersistentActionState
import org.futo.inputmethod.latin.uix.actions.BackspaceKey
import org.futo.inputmethod.latin.uix.actions.EmojiAction
import org.futo.inputmethod.latin.uix.actions.LettersKey
import org.futo.inputmethod.latin.uix.settings.NavigationItem
import org.futo.inputmethod.latin.uix.settings.NavigationItemStyle
import org.futo.inputmethod.latin.uix.settings.ScreenTitle
import org.futo.inputmethod.latin.uix.settings.ScrollableList
import org.futo.inputmethod.latin.uix.settings.SettingItem
import org.futo.inputmethod.latin.uix.settings.SettingsActivity
import org.futo.inputmethod.latin.uix.settings.Tip
import org.futo.inputmethod.latin.uix.settings.UserSetting
import org.futo.inputmethod.latin.uix.settings.UserSettingsMenu
import org.futo.inputmethod.latin.uix.settings.pages.ParagraphText
import org.futo.inputmethod.latin.uix.settings.pages.PaymentSurface
import org.futo.inputmethod.latin.uix.settings.pages.PaymentSurfaceHeading
import org.futo.inputmethod.latin.uix.settings.userSettingDecorationOnly
import org.futo.inputmethod.latin.uix.settings.userSettingToggleDataStore
import org.futo.inputmethod.latin.uix.theme.Typography
import java.io.File
import kotlin.math.roundToInt

const val STICKERS_SETTINGS_NAV_PATH = "actions/stickers"
private const val STICKERS_ACTION_TAG = "StickersAction"
private const val AUTO_SYNC_COOLDOWN_MS = 30_000L
private const val ANIMATED_PREVIEW_REPEAT_COUNT = 2

class StickersPersistentState(
    private val manager: KeyboardManagerForAction
) : PersistentActionState {
    val isSyncing = mutableStateOf(false)
    private var lastAutoSyncElapsedMs: Long = 0L

    init {
        if (!manager.isDeviceLocked()) {
            loadAndSyncInBackground()
        }
    }

    fun loadAndSyncInBackground(
        showFeedbackToast: Boolean = false,
        forceSync: Boolean = false
    ) {
        if (manager.isDeviceLocked() || isSyncing.value) return
        manager.getLifecycleScope().launch {
            isSyncing.value = true
            try {
                val context = manager.getContext()
                StickerStorage.load(context)
                if (StickerStorage.state.value.linkedFolderUris.isNotEmpty()) {
                    val now = SystemClock.elapsedRealtime()
                    val shouldSync = forceSync ||
                        lastAutoSyncElapsedMs == 0L ||
                        (now - lastAutoSyncElapsedMs >= AUTO_SYNC_COOLDOWN_MS)
                    if (shouldSync) {
                        val summary = StickerStorage.syncLinkedFolders(context)
                        lastAutoSyncElapsedMs = SystemClock.elapsedRealtime()
                        if (showFeedbackToast) {
                            val message = formatSyncToast(context, summary)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(STICKERS_ACTION_TAG, "Failed loading or syncing stickers", e)
                if (showFeedbackToast) {
                    val context = manager.getContext()
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.action_stickers_toast_sync_failed),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } finally {
                isSyncing.value = false
            }
        }
    }

    override suspend fun onDeviceUnlocked() {
        if (!manager.isDeviceLocked()) {
            StickerStorage.load(manager.getContext(), force = true)
            loadAndSyncInBackground(forceSync = true)
        }
    }

    override suspend fun cleanUp() {
        StickerThumbCache.clear()
    }

    override fun close() {
        StickerThumbCache.clear()
    }
}

@RequiresApi(Build.VERSION_CODES.P)
private fun decodeAnimatedPreviewDrawable(file: File): Drawable? {
    if (!file.isFile) return null
    return try {
        val source = ImageDecoder.createSource(file)
        val drawable = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            if (w > 0 && h > 0 && maxOf(w, h) > STICKER_THUMB_SIZE) {
                val scale = STICKER_THUMB_SIZE.toFloat() / maxOf(w, h).toFloat()
                decoder.setTargetSize(
                    (w * scale).roundToInt().coerceAtLeast(1),
                    (h * scale).roundToInt().coerceAtLeast(1)
                )
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        if (drawable is AnimatedImageDrawable) {
            drawable.repeatCount = ANIMATED_PREVIEW_REPEAT_COUNT
            drawable
        } else {
            null
        }
    } catch (e: Exception) {
        Log.w(STICKERS_ACTION_TAG, "Failed decoding animated preview for ${file.name}", e)
        null
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickerTile(
    entry: StickerEntry,
    isScrolling: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val context = LocalContext.current
    val thumbFile = remember(entry.thumbFileName) { StickerStorage.thumbFile(context, entry) }
    val stickerFile = remember(entry.fileName) { StickerStorage.stickerFile(context, entry) }
    val supportsAnimatedPreview = entry.isAnimated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    var bitmap by remember(entry.thumbFileName, entry.hasOutline, entry.sizeBytes) {
        mutableStateOf(StickerThumbCache.getCached(thumbFile.absolutePath))
    }
    var animatedDrawable by remember(entry.fileName, entry.isAnimated, entry.sizeBytes) {
        mutableStateOf<Drawable?>(null)
    }
    var animatedDecodeFailed by remember(entry.fileName, entry.isAnimated, entry.sizeBytes) {
        mutableStateOf(false)
    }

    // Avoid decoding static thumbnail and animated drawable simultaneously when idle on API 28+.
    val needsStaticThumb = !supportsAnimatedPreview ||
        (animatedDrawable == null && (isScrolling || animatedDecodeFailed))

    LaunchedEffect(entry.thumbFileName, entry.hasOutline, entry.sizeBytes, needsStaticThumb) {
        if (needsStaticThumb && bitmap == null) {
            bitmap = withContext(Dispatchers.IO) {
                StickerThumbCache.getOrLoad(thumbFile)
            }
        }
    }

    if (supportsAnimatedPreview) {
        LaunchedEffect(entry.fileName, entry.sizeBytes, isScrolling) {
            if (!isScrolling && animatedDrawable == null && !animatedDecodeFailed) {
                val decoded = withContext(Dispatchers.IO) {
                    decodeAnimatedPreviewDrawable(stickerFile)
                }
                if (decoded != null) {
                    animatedDrawable = decoded
                } else {
                    animatedDecodeFailed = true
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(),
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        val showAnimated = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            animatedDrawable is AnimatedImageDrawable

        if (showAnimated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val anim = animatedDrawable as AnimatedImageDrawable
            LaunchedEffect(anim, isScrolling) {
                if (isScrolling) {
                    if (anim.isRunning) anim.stop()
                }
            }
            DisposableEffect(anim) {
                if (!isScrolling) {
                    anim.start()
                }
                onDispose {
                    anim.stop()
                }
            }
            AndroidView(
                factory = { ctx ->
                    ImageView(ctx).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        isClickable = false
                        isFocusable = false
                        setImageDrawable(anim)
                    }
                },
                update = { view ->
                    if (view.drawable !== anim) {
                        view.setImageDrawable(anim)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            val loaded = bitmap
            if (loaded != null) {
                Image(
                    bitmap = loaded,
                    contentDescription = stringResource(R.string.action_stickers_tile_content_description),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        if (entry.pinned) {
            Icon(
                painter = painterResource(id = R.drawable.push_pin),
                contentDescription = stringResource(R.string.action_stickers_pinned_badge),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(14.dp)
            )
        }

        if (entry.isAnimated) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(2.dp)
            ) {
                Text(
                    text = if (entry.mimeType == "image/gif") "GIF" else "ANIM",
                    style = Typography.SmallMl.copy(fontSize = 9.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp)
                )
            }
        }
    }
}

@Composable
private fun StickersNavigationBar(
    showKeys: Boolean,
    unlocked: Boolean,
    hasLinkedFolders: Boolean,
    isSyncing: Boolean,
    onSync: () -> Unit,
    onOpenSettings: () -> Unit,
    onExit: () -> Unit,
    onSwitchToEmoji: () -> Unit,
    onBackspace: (Boolean) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showKeys) {
                LettersKey(onExit)
            } else if (unlocked) {
                if (hasLinkedFolders) {
                    IconButton(
                        enabled = !isSyncing,
                        onClick = onSync,
                        modifier = Modifier.size(48.dp)
                    ) {
                        if (isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.action_stickers_sync_folders),
                                tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.75f),
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.settings),
                        contentDescription = stringResource(R.string.action_stickers_manage_settings),
                        tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.75f),
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1.0f))

            // Anchored in the exact same slot as the Stickers switcher in EmojiNavigation.
            IconButton(
                onClick = onSwitchToEmoji,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.smile),
                    contentDescription = stringResource(R.string.action_emoji_title),
                    tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.75f),
                    modifier = Modifier.size(22.dp)
                )
            }

            if (showKeys) {
                BackspaceKey(onBackspace)
            }
        }
    }
}

private fun showBatchImportToast(context: Context, summary: BatchImportSummary) {
    Toast.makeText(context, formatBatchImportToast(context, summary), Toast.LENGTH_SHORT).show()
}

private suspend fun markStickerUsedSafely(context: Context, entryId: String) {
    try {
        StickerStorage.markUsed(context, entryId)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(STICKERS_ACTION_TAG, "Failed updating sticker lastUsedAt", e)
    }
}

private fun handleStickerTap(
    context: Context,
    resources: Resources,
    view: View,
    manager: KeyboardManagerForAction,
    entry: StickerEntry
) {
    manager.performHapticAndAudioFeedback(Constants.CODE_EMOJI, view)
    val supportedMimes = manager.getSupportedContentMimeTypes(ignoreConnectionOverride = true)
    val plan = StickerSender.selectStickerDelivery(
        stickerMimeType = entry.mimeType,
        isAnimated = entry.isAnimated,
        fileSizeBytes = entry.sizeBytes,
        supportedMimeTypes = supportedMimes,
        width = entry.effectiveWidth,
        height = entry.effectiveHeight
    )

    manager.getLifecycleScope().launch {
        val file = StickerStorage.stickerFile(context, entry)
        if (!file.isFile) {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    context,
                    resources.getString(R.string.action_stickers_error_file_missing),
                    Toast.LENGTH_SHORT
                ).show()
            }
            return@launch
        }

        if (plan !is StickerDeliveryPlan.Commit) {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    context,
                    resources.getString(R.string.action_stickers_error_app_unsupported),
                    Toast.LENGTH_SHORT
                ).show()
            }
            return@launch
        }

        val commitUri = if (plan.usePngFallback) {
            val pngFile = withContext(Dispatchers.IO) {
                StickerNormalizer.ensurePngFallback(context, file, entry.id)
            }
            if (pngFile == null) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        resources.getString(R.string.action_stickers_error_send_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }
            StickerProvider.stickerPngUri(pngFile.name)
        } else {
            val mimeOverride = if (plan.mimeType == WASTICKER_MIME_TYPE) WASTICKER_MIME_TYPE else null
            StickerProvider.stickerUri(entry.fileName, mimeOverride = mimeOverride)
        }

        var committed = withContext(Dispatchers.Main) {
            manager.typeUri(
                commitUri,
                listOf(plan.mimeType),
                ignoreConnectionOverride = true,
                showUnsupportedToast = false
            )
        }

        // Retry once with PNG fallback if WebP/non-PNG commit was rejected by a host that accepts PNG.
        if (!committed && StickerSender.shouldRetryWithPngFallback(plan, supportedMimes)) {
            val pngFile = withContext(Dispatchers.IO) {
                StickerNormalizer.ensurePngFallback(context, file, entry.id)
            }
            if (pngFile != null) {
                val pngUri = StickerProvider.stickerPngUri(pngFile.name)
                committed = withContext(Dispatchers.Main) {
                    manager.typeUri(
                        pngUri,
                        listOf("image/png"),
                        ignoreConnectionOverride = true,
                        showUnsupportedToast = false
                    )
                }
            }
        }

        if (committed) {
            markStickerUsedSafely(context, entry.id)
        } else {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    context,
                    resources.getString(R.string.action_stickers_error_app_unsupported),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}

private fun showStickerOptionsDialog(
    context: Context,
    resources: Resources,
    view: View,
    manager: KeyboardManagerForAction,
    entry: StickerEntry
) {
    manager.performHapticAndAudioFeedback(Constants.CODE_TAB, view)
    val pinLabel = if (entry.pinned) {
        resources.getString(R.string.action_stickers_unpin)
    } else {
        resources.getString(R.string.action_stickers_pin)
    }
    val targetPackage = manager.getCurrentEditorPackageName(ignoreConnectionOverride = true)

    val dialogOptions = buildList {
        add(
            DialogRequestItem(pinLabel) {
                manager.getLifecycleScope().launch {
                    try {
                        StickerStorage.togglePin(context, entry.id)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.w(STICKERS_ACTION_TAG, "Failed toggling sticker pin", e)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                resources.getString(R.string.action_stickers_toast_save_failed),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        )
        if (!entry.isAnimated && !entry.hasOutline) {
            add(
                DialogRequestItem(resources.getString(R.string.action_stickers_add_outline)) {
                    manager.getLifecycleScope().launch {
                        try {
                            val applied = StickerStorage.applyWhiteOutlineToSticker(context, entry.id)
                            val msgRes = if (applied) {
                                R.string.action_stickers_toast_outline_added
                            } else {
                                R.string.action_stickers_toast_outline_skipped
                            }
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    context,
                                    resources.getString(msgRes),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(STICKERS_ACTION_TAG, "Failed adding white outline", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    context,
                                    resources.getString(R.string.action_stickers_toast_save_failed),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            )
        }
        add(
            DialogRequestItem(resources.getString(R.string.action_stickers_share)) {
                manager.getLifecycleScope().launch {
                    val file = StickerStorage.stickerFile(context, entry)
                    if (!file.isFile) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                resources.getString(R.string.action_stickers_error_file_missing),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        return@launch
                    }
                    val uri = StickerProvider.stickerUri(entry.fileName)
                    val shared = withContext(Dispatchers.Main) {
                        StickerSender.shareStickerToApp(
                            context = context,
                            uri = uri,
                            mimeType = entry.mimeType,
                            targetPackage = targetPackage,
                            fallbackToChooser = true
                        )
                    }
                    if (shared) {
                        markStickerUsedSafely(context, entry.id)
                    } else {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                resources.getString(R.string.action_stickers_error_app_unsupported),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        )
        add(
            DialogRequestItem(resources.getString(R.string.action_stickers_delete)) {
                manager.getLifecycleScope().launch {
                    try {
                        StickerStorage.deleteSticker(context, entry.id)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.w(STICKERS_ACTION_TAG, "Failed deleting sticker", e)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                resources.getString(R.string.action_stickers_toast_save_failed),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        )
        add(DialogRequestItem(resources.getString(R.string.action_stickers_cancel)) {})
    }
    manager.requestDialog(
        resources.getString(R.string.action_stickers_options_dialog_title),
        dialogOptions,
        {}
    )
}

private fun buildStickersSettingsMenu(): UserSettingsMenu = UserSettingsMenu(
    title = R.string.action_stickers_settings_title,
    navPath = STICKERS_SETTINGS_NAV_PATH,
    registerNavPath = true,
    settings = listOf(
        UserSetting(
            name = R.string.action_stickers_settings_add_stickers,
            subtitle = R.string.action_stickers_settings_add_stickers_subtitle,
            component = {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                var busy by remember { mutableStateOf(false) }

                LaunchedEffect(Unit) {
                    StickerStorage.load(context)
                }

                val pickMediaLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.PickMultipleVisualMedia()
                ) { uris ->
                    if (uris.isEmpty()) return@rememberLauncherForActivityResult
                    scope.launch {
                        busy = true
                        try {
                            val summary = StickerStorage.importFromUris(context, uris)
                            showBatchImportToast(context, summary)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(STICKERS_ACTION_TAG, "Failed importing picked stickers", e)
                            Toast.makeText(
                                context,
                                context.getString(R.string.action_stickers_toast_save_failed),
                                Toast.LENGTH_SHORT
                            ).show()
                        } finally {
                            busy = false
                        }
                    }
                }

                NavigationItem(
                    title = stringResource(R.string.action_stickers_settings_add_stickers),
                    subtitle = stringResource(R.string.action_stickers_settings_add_stickers_subtitle),
                    style = NavigationItemStyle.HomePrimary,
                    icon = painterResource(id = R.drawable.plus_circle),
                    navigate = {
                        if (!busy) {
                            pickMediaLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        }
                    }
                )
            }
        ),
        UserSetting(
            name = R.string.action_stickers_settings_link_folder,
            subtitle = R.string.action_stickers_settings_link_folder_subtitle,
            component = {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                var busy by remember { mutableStateOf(false) }

                val folderLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocumentTree()
                ) { treeUri ->
                    if (treeUri == null) return@rememberLauncherForActivityResult
                    scope.launch {
                        busy = true
                        try {
                            val summary = StickerStorage.addLinkedFolder(context, treeUri)
                            val msg = if (summary.imported > 0) {
                                context.getString(R.string.action_stickers_toast_folder_linked_imported, summary.imported)
                            } else {
                                context.getString(R.string.action_stickers_toast_folder_linked)
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(STICKERS_ACTION_TAG, "Failed linking folder", e)
                            Toast.makeText(
                                context,
                                context.getString(R.string.action_stickers_toast_save_failed),
                                Toast.LENGTH_SHORT
                            ).show()
                        } finally {
                            busy = false
                        }
                    }
                }

                NavigationItem(
                    title = stringResource(R.string.action_stickers_settings_link_folder),
                    subtitle = stringResource(R.string.action_stickers_settings_link_folder_subtitle),
                    style = NavigationItemStyle.HomeSecondary,
                    icon = painterResource(id = R.drawable.link),
                    navigate = {
                        if (!busy) {
                            folderLauncher.launch(null)
                        }
                    }
                )
            }
        ),
        UserSetting(
            name = R.string.action_stickers_settings_import_zip,
            subtitle = R.string.action_stickers_settings_import_zip_subtitle,
            component = {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                var busy by remember { mutableStateOf(false) }

                val zipLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    scope.launch {
                        busy = true
                        try {
                            val summary = StickerStorage.importZipPack(context, uri)
                            showBatchImportToast(context, summary)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(STICKERS_ACTION_TAG, "Failed importing ZIP pack", e)
                            Toast.makeText(
                                context,
                                context.getString(R.string.action_stickers_toast_save_failed),
                                Toast.LENGTH_SHORT
                            ).show()
                        } finally {
                            busy = false
                        }
                    }
                }

                NavigationItem(
                    title = stringResource(R.string.action_stickers_settings_import_zip),
                    subtitle = stringResource(R.string.action_stickers_settings_import_zip_subtitle),
                    style = NavigationItemStyle.HomeTertiary,
                    icon = painterResource(id = R.drawable.sticker),
                    navigate = {
                        if (!busy) {
                            zipLauncher.launch(arrayOf("*/*"))
                        }
                    }
                )
            }
        ),
        userSettingToggleDataStore(
            title = R.string.action_stickers_settings_white_outline,
            setting = StickersWhiteOutlineSetting,
            subtitle = R.string.action_stickers_settings_white_outline_subtitle
        ),
        userSettingDecorationOnly {
            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            val storeData by StickerStorage.state.collectAsState()
            var syncing by remember { mutableStateOf(false) }

            if (storeData.linkedFolderUris.isNotEmpty()) {
                ScreenTitle(stringResource(R.string.action_stickers_settings_linked_folders_title))

                storeData.linkedFolderUris.forEach { folderUri ->
                    val displayName = remember(folderUri) {
                        StickerStorage.formatLinkedFolderDisplayName(context, folderUri)
                    }
                    SettingItem(
                        title = displayName,
                        subtitle = stringResource(R.string.action_stickers_settings_linked_folder_item_subtitle),
                        icon = {
                            Icon(
                                painter = painterResource(id = R.drawable.link),
                                contentDescription = null
                            )
                        }
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                enabled = !syncing,
                                onClick = {
                                    scope.launch {
                                        syncing = true
                                        try {
                                            val summary = StickerStorage.syncLinkedFolders(context)
                                            Toast.makeText(
                                                context,
                                                formatSyncToast(context, summary),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        } catch (e: Exception) {
                                            if (e is CancellationException) throw e
                                            Log.w(STICKERS_ACTION_TAG, "Failed syncing linked folders", e)
                                            Toast.makeText(
                                                context,
                                                context.getString(R.string.action_stickers_toast_sync_failed),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        } finally {
                                            syncing = false
                                        }
                                    }
                                }
                            ) {
                                if (syncing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    Icon(
                                        Icons.Default.Refresh,
                                        contentDescription = stringResource(R.string.action_stickers_sync_folders)
                                    )
                                }
                            }

                            IconButton(
                                onClick = {
                                    scope.launch {
                                        try {
                                            StickerStorage.removeLinkedFolder(context, folderUri)
                                        } catch (e: Exception) {
                                            if (e is CancellationException) throw e
                                            Log.w(STICKERS_ACTION_TAG, "Failed removing linked folder", e)
                                            Toast.makeText(
                                                context,
                                                context.getString(R.string.action_stickers_toast_save_failed),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.trash),
                                    contentDescription = stringResource(R.string.action_stickers_settings_remove_folder)
                                )
                            }
                        }
                    }
                }
            }
        },
        UserSetting(
            name = R.string.action_stickers_settings_clear_all,
            component = {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                val storeData by StickerStorage.state.collectAsState()
                var showConfirmDialog by remember { mutableStateOf(false) }

                SettingItem(
                    title = stringResource(R.string.action_stickers_settings_clear_all),
                    subtitle = stringResource(
                        R.string.action_stickers_settings_library_count,
                        storeData.stickers.size
                    ),
                    disabled = storeData.stickers.isEmpty(),
                    onClick = { showConfirmDialog = true },
                    icon = {
                        Icon(
                            painter = painterResource(id = R.drawable.trash),
                            contentDescription = null
                        )
                    }
                ) {}

                if (showConfirmDialog) {
                    AlertDialog(
                        onDismissRequest = { showConfirmDialog = false },
                        title = { Text(stringResource(R.string.action_stickers_settings_clear_all)) },
                        text = { Text(stringResource(R.string.action_stickers_settings_clear_all_confirm)) },
                        confirmButton = {
                            TextButton(onClick = {
                                showConfirmDialog = false
                                scope.launch {
                                    try {
                                        StickerStorage.clearAll(context)
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.action_stickers_toast_cleared),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    } catch (e: Exception) {
                                        if (e is CancellationException) throw e
                                        Log.w(STICKERS_ACTION_TAG, "Failed clearing stickers", e)
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.action_stickers_toast_save_failed),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }) {
                                Text(stringResource(R.string.action_stickers_delete))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showConfirmDialog = false }) {
                                Text(stringResource(R.string.action_stickers_cancel))
                            }
                        }
                    )
                }
            }
        )
    )
)

val StickersAction: Action = Action(
    icon = R.drawable.sticker,
    name = R.string.action_stickers_title,
    canShowKeyboard = true,
    simplePressImpl = null,
    persistentState = { manager ->
        StickersPersistentState(manager)
    },
    windowImpl = { manager, persistent ->
        val stickersState = persistent as? StickersPersistentState

        object : ActionWindow() {
            @Composable
            override fun windowName(): String = stringResource(R.string.action_stickers_title)

            @Composable
            override fun WindowTitleBar(rowScope: RowScope) = with(rowScope) {
                val context = LocalContext.current
                val unlocked = !manager.isDeviceLocked()
                val storeData by StickerStorage.state.collectAsState()

                Text(windowName(), modifier = Modifier.align(Alignment.CenterVertically))
                Spacer(modifier = Modifier.weight(1.0f))

                if (unlocked && storeData.linkedFolderUris.isNotEmpty()) {
                    val syncing = stickersState?.isSyncing?.value == true
                    IconButton(
                        enabled = !syncing,
                        onClick = {
                            stickersState?.loadAndSyncInBackground(
                                showFeedbackToast = true,
                                forceSync = true
                            )
                        }
                    ) {
                        if (syncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.action_stickers_sync_folders)
                            )
                        }
                    }
                }

                if (unlocked) {
                    IconButton(onClick = {
                        SettingsActivity.openToNavDest(context, STICKERS_SETTINGS_NAV_PATH)
                    }) {
                        Icon(
                            painter = painterResource(id = R.drawable.settings),
                            contentDescription = stringResource(R.string.action_stickers_manage_settings)
                        )
                    }
                }
            }

            @Composable
            override fun WindowContents(keyboardShown: Boolean) {
                val context = LocalContext.current
                val view = LocalView.current
                val resources = LocalResources.current
                val unlocked = !manager.isDeviceLocked()
                val storeData by StickerStorage.state.collectAsState()

                LaunchedEffect(unlocked) {
                    if (unlocked) {
                        stickersState?.loadAndSyncInBackground()
                    }
                }

                val onOpenSettings = {
                    SettingsActivity.openToNavDest(context, STICKERS_SETTINGS_NAV_PATH)
                }
                val onManualSync = {
                    stickersState?.loadAndSyncInBackground(
                        showFeedbackToast = true,
                        forceSync = true
                    )
                    Unit
                }
                val onExit = {
                    manager.closeActionWindow()
                    manager.performHapticAndAudioFeedback(Constants.CODE_SWITCH_ALPHA_SYMBOL, view)
                }
                val onSwitchToEmoji = {
                    manager.activateAction(EmojiAction)
                    manager.performHapticAndAudioFeedback(Constants.CODE_TAB, view)
                }
                val onBackspace: (Boolean) -> Unit = { isRepeated ->
                    manager.backspace(1)
                    if (!isRepeated) {
                        manager.performHapticAndAudioFeedback(Constants.CODE_DELETE, view)
                    }
                }

                if (!unlocked) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        ScrollableList(modifier = Modifier.weight(1.0f)) {
                            PaymentSurface(isPrimary = true) {
                                PaymentSurfaceHeading(
                                    title = stringResource(R.string.action_stickers_error_device_locked_title)
                                )
                                ParagraphText(stringResource(R.string.action_stickers_error_device_locked_text))
                            }
                        }
                        StickersNavigationBar(
                            showKeys = !keyboardShown,
                            unlocked = false,
                            hasLinkedFolders = false,
                            isSyncing = false,
                            onSync = onManualSync,
                            onOpenSettings = onOpenSettings,
                            onExit = onExit,
                            onSwitchToEmoji = onSwitchToEmoji,
                            onBackspace = onBackspace
                        )
                    }
                    return
                }

                // Freeze lastUsedAt sort order for the lifetime of this open ActionWindow (M2).
                val frozenLastUsedAt = remember { mutableStateMapOf<String, Long>() }
                val sortedStickers = remember(storeData.stickers) {
                    val liveIds = HashSet<String>(storeData.stickers.size)
                    for (entry in storeData.stickers) {
                        liveIds.add(entry.id)
                        if (entry.id !in frozenLastUsedAt) {
                            frozenLastUsedAt[entry.id] = entry.lastUsedAt
                        }
                    }
                    frozenLastUsedAt.keys.retainAll(liveIds)
                    storeData.stickers.sortedWith(
                        compareByDescending<StickerEntry> { it.pinned }
                            .thenByDescending { frozenLastUsedAt[it.id] ?: it.lastUsedAt }
                            .thenByDescending { it.createdAt }
                    )
                }

                val inputStateVersion = manager.getInputStateVersion()
                val supportedMimes = remember(unlocked, inputStateVersion) {
                    manager.getSupportedContentMimeTypes(ignoreConnectionOverride = true)
                }
                val appSupportsCommit = remember(supportedMimes) {
                    StickerSender.hasAnyStickerSupport(supportedMimes)
                }

                val gridState = rememberLazyGridState()
                val isScrolling by remember(gridState) {
                    derivedStateOf { gridState.isScrollInProgress }
                }

                Column(modifier = Modifier.fillMaxSize()) {
                    if (!appSupportsCommit) {
                        Tip(stringResource(R.string.action_stickers_app_unsupported_notice))
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1.0f)
                            .background(
                                LocalKeyboardScheme.current.keyboardContainer,
                                RoundedCornerShape(9.dp)
                            )
                    ) {
                        if (sortedStickers.isEmpty()) {
                            ScrollableList(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.action_stickers_empty_title),
                                        style = Typography.Heading.RegularMl,
                                        textAlign = TextAlign.Center
                                    )
                                    Text(
                                        text = stringResource(R.string.action_stickers_empty_subtitle),
                                        style = Typography.SmallMl,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Button(onClick = onOpenSettings) {
                                        Text(stringResource(R.string.action_stickers_add_button))
                                    }
                                }
                            }
                        } else {
                            LazyVerticalGrid(
                                state = gridState,
                                columns = GridCells.Fixed(4),
                                contentPadding = PaddingValues(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(sortedStickers, key = { it.id }) { entry ->
                                    StickerTile(
                                        entry = entry,
                                        isScrolling = isScrolling,
                                        onClick = {
                                            handleStickerTap(context, resources, view, manager, entry)
                                        },
                                        onLongClick = {
                                            showStickerOptionsDialog(context, resources, view, manager, entry)
                                        }
                                    )
                                }
                            }
                        }
                    }

                    StickersNavigationBar(
                        showKeys = !keyboardShown,
                        unlocked = true,
                        hasLinkedFolders = storeData.linkedFolderUris.isNotEmpty(),
                        isSyncing = stickersState?.isSyncing?.value == true,
                        onSync = onManualSync,
                        onOpenSettings = onOpenSettings,
                        onExit = onExit,
                        onSwitchToEmoji = onSwitchToEmoji,
                        onBackspace = onBackspace
                    )
                }
            }
        }
    },
    settingsMenu = buildStickersSettingsMenu()
)
