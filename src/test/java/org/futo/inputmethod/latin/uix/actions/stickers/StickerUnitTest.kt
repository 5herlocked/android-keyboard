package org.futo.inputmethod.latin.uix.actions.stickers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class StickerUnitTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    // --- StickerSender.selectStickerDelivery ---

    @Test
    fun whatsappStaticWebpWithinCapSelectsWaSticker() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = 100L * 1024L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp", "image/png"),
            width = 512,
            height = 512
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp.wasticker", usePngFallback = false), plan)
    }

    @Test
    fun whatsappStaticWebpOverCapFallsBackToRegularWebp() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = 100L * 1024L + 1L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp", "image/png"),
            width = 512,
            height = 512
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp", usePngFallback = false), plan)
    }

    @Test
    fun whatsappAnimatedWebpWithin500KbAnd512SquareSelectsWaSticker() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = true,
            fileSizeBytes = 500L * 1024L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp"),
            width = 512,
            height = 512
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp.wasticker", usePngFallback = false), plan)
    }

    @Test
    fun whatsappNon512AnimatedWebpDoesNotSelectWaSticker() {
        val discordSized = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = true,
            fileSizeBytes = 120L * 1024L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp"),
            width = 320,
            height = 320
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp", usePngFallback = false), discordSized)

        val wideCanvas = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = true,
            fileSizeBytes = 120L * 1024L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp"),
            width = 480,
            height = 270
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp", usePngFallback = false), wideCanvas)

        val unknownLegacyDims = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = true,
            fileSizeBytes = 120L * 1024L,
            supportedMimeTypes = listOf("image/webp.wasticker"),
            width = 0,
            height = 0
        )
        assertEquals(StickerDeliveryPlan.Unsupported, unknownLegacyDims)
    }

    @Test
    fun whatsappAnimatedWebpOver500KbFallsBackToRegularWebp() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = true,
            fileSizeBytes = 500L * 1024L + 1L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp"),
            width = 512,
            height = 512
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp", usePngFallback = false), plan)
    }

    @Test
    fun imageWildcardCommitsNativeWebpNotWaSticker() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = 40_000L,
            supportedMimeTypes = listOf("image/*")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp", usePngFallback = false), plan)
    }

    @Test
    fun universalWildcardCommitsNativeWebp() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = 40_000L,
            supportedMimeTypes = listOf("*/*")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp", usePngFallback = false), plan)
    }

    @Test
    fun pngOnlyAppUsesPngFallbackForWebpSticker() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = 40_000L,
            supportedMimeTypes = listOf("image/png")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/png", usePngFallback = true), plan)
    }

    @Test
    fun pngOnlyAppDoesNotRegenerateFallbackForPngSticker() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/png",
            isAnimated = false,
            fileSizeBytes = 40_000L,
            supportedMimeTypes = listOf("image/png")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/png", usePngFallback = false), plan)
    }

    @Test
    fun animatedGifNegotiation() {
        val gifSupported = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/gif",
            isAnimated = true,
            fileSizeBytes = 200_000L,
            supportedMimeTypes = listOf("image/gif", "image/png")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/gif", usePngFallback = false), gifSupported)

        val pngFallback = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/gif",
            isAnimated = true,
            fileSizeBytes = 200_000L,
            supportedMimeTypes = listOf("image/png")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/png", usePngFallback = true), pngFallback)
    }

    @Test
    fun unsupportedAppReturnsUnsupported() {
        assertEquals(
            StickerDeliveryPlan.Unsupported,
            StickerSender.selectStickerDelivery("image/webp", false, 30_000L, emptyList())
        )
        assertEquals(
            StickerDeliveryPlan.Unsupported,
            StickerSender.selectStickerDelivery("image/webp", false, 30_000L, listOf("text/plain"))
        )
        assertFalse(StickerSender.hasAnyStickerSupport(emptyList()))
        assertFalse(StickerSender.hasAnyStickerSupport(listOf("text/plain")))
        assertTrue(StickerSender.hasAnyStickerSupport(listOf("image/webp.wasticker")))
        assertTrue(StickerSender.hasAnyStickerSupport(listOf("*/*")))
    }

    @Test
    fun zeroByteFileDoesNotSelectWaSticker() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = 0L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp", usePngFallback = false), plan)
    }

    @Test
    fun wastickerOnlyOverCapReturnsUnsupported() {
        val staticOver = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = MAX_STATIC_WASTICKER_BYTES + 1L,
            supportedMimeTypes = listOf("image/webp.wasticker")
        )
        assertEquals(StickerDeliveryPlan.Unsupported, staticOver)

        val animatedOver = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = true,
            fileSizeBytes = MAX_ANIMATED_WASTICKER_BYTES + 1L,
            supportedMimeTypes = listOf("image/webp.wasticker")
        )
        assertEquals(StickerDeliveryPlan.Unsupported, animatedOver)
    }

    @Test
    fun pngRetryTriggersOnlyWhenInitialNonPngCommitFailsAndHostAcceptsPng() {
        val webpPlan = StickerDeliveryPlan.Commit("image/webp", usePngFallback = false)
        assertTrue(StickerSender.shouldRetryWithPngFallback(webpPlan, listOf("image/*")))
        assertTrue(StickerSender.shouldRetryWithPngFallback(webpPlan, listOf("image/webp", "image/png")))
        assertFalse(StickerSender.shouldRetryWithPngFallback(webpPlan, listOf("image/webp")))
        assertFalse(StickerSender.shouldRetryWithPngFallback(webpPlan, emptyList()))

        val waPlan = StickerDeliveryPlan.Commit(WASTICKER_MIME_TYPE, usePngFallback = false)
        assertTrue(StickerSender.shouldRetryWithPngFallback(waPlan, listOf(WASTICKER_MIME_TYPE, "image/png")))

        val alreadyPngFallback = StickerDeliveryPlan.Commit("image/png", usePngFallback = true)
        assertFalse(StickerSender.shouldRetryWithPngFallback(alreadyPngFallback, listOf("image/*")))

        val nativePng = StickerDeliveryPlan.Commit("image/png", usePngFallback = false)
        assertFalse(StickerSender.shouldRetryWithPngFallback(nativePng, listOf("image/*")))
    }

    // --- StickerNormalizer: EXIF skip, fit rect, transparency, EDT, animation headers ---

    @Test
    fun manualExifOrientationSkipsHeicHeifAvifAndAppliesToJpegWebpPng() {
        assertFalse(StickerNormalizer.shouldApplyManualExifOrientation("image/heic"))
        assertFalse(StickerNormalizer.shouldApplyManualExifOrientation("image/HEIC"))
        assertFalse(StickerNormalizer.shouldApplyManualExifOrientation("image/heif"))
        assertFalse(StickerNormalizer.shouldApplyManualExifOrientation("image/avif"))
        assertFalse(StickerNormalizer.shouldApplyManualExifOrientation("image/gif"))
        assertFalse(StickerNormalizer.shouldApplyManualExifOrientation(null))
        assertFalse(StickerNormalizer.shouldApplyManualExifOrientation(""))

        assertTrue(StickerNormalizer.shouldApplyManualExifOrientation("image/jpeg"))
        assertTrue(StickerNormalizer.shouldApplyManualExifOrientation("image/JPEG"))
        assertTrue(StickerNormalizer.shouldApplyManualExifOrientation("image/jpg"))
        assertTrue(StickerNormalizer.shouldApplyManualExifOrientation("image/webp"))
        assertTrue(StickerNormalizer.shouldApplyManualExifOrientation("image/png"))
        assertTrue(StickerNormalizer.shouldApplyManualExifOrientation("image/x-adobe-dng"))
    }

    @Test
    fun computeFitRectPortraitLargerThanCanvas() {
        val rect = StickerNormalizer.computeFitRect(srcWidth = 600, srcHeight = 1200, canvasSize = 512)
        assertEquals(256, rect.width)
        assertEquals(512, rect.height)
        assertEquals(128, rect.left)
        assertEquals(0, rect.top)
        assertEquals(384, rect.right)
        assertEquals(512, rect.bottom)
    }

    @Test
    fun computeFitRectLandscapeLargerThanCanvas() {
        val rect = StickerNormalizer.computeFitRect(srcWidth = 1024, srcHeight = 512, canvasSize = 512)
        assertEquals(512, rect.width)
        assertEquals(256, rect.height)
        assertEquals(0, rect.left)
        assertEquals(128, rect.top)
        assertEquals(512, rect.right)
        assertEquals(384, rect.bottom)
    }

    @Test
    fun computeFitRectSquareLargerThanCanvas() {
        val rect = StickerNormalizer.computeFitRect(srcWidth = 1000, srcHeight = 1000, canvasSize = 512)
        assertEquals(FitRect(0, 0, 512, 512), rect)
    }

    @Test
    fun computeFitRectExactCanvasSize() {
        val rect = StickerNormalizer.computeFitRect(srcWidth = 512, srcHeight = 512, canvasSize = 512)
        assertEquals(FitRect(0, 0, 512, 512), rect)
    }

    @Test
    fun computeFitRectSmallerThanCanvasDoesNotUpscale() {
        val rect = StickerNormalizer.computeFitRect(srcWidth = 200, srcHeight = 100, canvasSize = 512)
        assertEquals(200, rect.width)
        assertEquals(100, rect.height)
        assertEquals(156, rect.left)
        assertEquals(206, rect.top)
        assertEquals(356, rect.right)
        assertEquals(306, rect.bottom)
    }

    @Test(expected = IllegalArgumentException::class)
    fun computeFitRectRejectsZeroDimensions() {
        StickerNormalizer.computeFitRect(srcWidth = 0, srcHeight = 100, canvasSize = 512)
    }

    @Test
    fun computeFitRectWithPaddingInsetsAndNeverOverflowsCanvas() {
        val pad = 14
        val square = StickerNormalizer.computeFitRect(512, 512, canvasSize = 512, paddingPx = pad)
        assertEquals(FitRect(14, 14, 498, 498), square)

        val portrait = StickerNormalizer.computeFitRect(600, 1200, canvasSize = 512, paddingPx = pad)
        assertEquals(242, portrait.width)
        assertEquals(484, portrait.height)
        assertTrue(portrait.left >= pad && portrait.top >= pad)
        assertTrue(portrait.right <= 512 - pad && portrait.bottom <= 512 - pad)

        val landscape = StickerNormalizer.computeFitRect(2000, 500, canvasSize = 512, paddingPx = pad)
        assertEquals(484, landscape.width)
        assertEquals(121, landscape.height)
        assertTrue(landscape.left >= pad && landscape.top >= pad)
        assertTrue(landscape.right <= 512 - pad && landscape.bottom <= 512 - pad)

        val tiny = StickerNormalizer.computeFitRect(100, 80, canvasSize = 512, paddingPx = pad)
        assertEquals(100, tiny.width)
        assertEquals(80, tiny.height)
        assertEquals(206, tiny.left)
        assertEquals(216, tiny.top)
        assertTrue(tiny.left >= pad && tiny.top >= pad)
        assertTrue(tiny.right <= 512 - pad && tiny.bottom <= 512 - pad)
    }

    @Test(expected = IllegalArgumentException::class)
    fun computeFitRectRejectsExcessivePadding() {
        StickerNormalizer.computeFitRect(100, 100, canvasSize = 512, paddingPx = 256)
    }

    @Test
    fun hasSignificantTransparencyRejectsRoundedCornerCardsAndAcceptsCutouts() {
        val size = 128
        val opaque = 0xFF336699.toInt()
        val transparent = 0x00000000

        // Fully opaque solid photo -> false
        val solid = IntArray(size * size) { opaque }
        assertFalse(StickerNormalizer.hasSignificantTransparency(solid, size, size))

        // Fully transparent -> false
        val empty = IntArray(size * size) { transparent }
        assertFalse(StickerNormalizer.hasSignificantTransparency(empty, size, size))

        // Rounded-corner screenshot (12px corner radius on 128x128 card) -> false
        val roundedCard = IntArray(size * size) { idx ->
            val x = idx % size
            val y = idx / size
            val r = 12
            val inCorner = (x < r && y < r && (r - 1 - x) * (r - 1 - x) + (r - 1 - y) * (r - 1 - y) > r * r) ||
                (x >= size - r && y < r && (x - (size - r)) * (x - (size - r)) + (r - 1 - y) * (r - 1 - y) > r * r) ||
                (x < r && y >= size - r && (r - 1 - x) * (r - 1 - x) + (y - (size - r)) * (y - (size - r)) > r * r) ||
                (x >= size - r && y >= size - r && (x - (size - r)) * (x - (size - r)) + (y - (size - r)) * (y - (size - r)) > r * r)
            if (inCorner) transparent else opaque
        }
        assertFalse(StickerNormalizer.hasSignificantTransparency(roundedCard, size, size))

        // 1px transparent border around an otherwise solid photo -> false
        val thinBorder = IntArray(size * size) { idx ->
            val x = idx % size
            val y = idx / size
            if (x == 0 || y == 0 || x == size - 1 || y == size - 1) transparent else opaque
        }
        assertFalse(StickerNormalizer.hasSignificantTransparency(thinBorder, size, size))

        // Genuine cutout: subject centered inside 128x128 canvas (radius 44 circle, ~37% transparent) -> true
        val cutout = IntArray(size * size) { idx ->
            val dx = (idx % size) - size / 2
            val dy = (idx / size) - size / 2
            if (dx * dx + dy * dy <= 44 * 44) opaque else transparent
        }
        assertTrue(StickerNormalizer.hasSignificantTransparency(cutout, size, size))
    }

    @Test
    fun computeSampleSizePreventsHugeDecodes() {
        assertEquals(1, StickerNormalizer.computeSampleSize(512, 512, 512))
        assertEquals(2, StickerNormalizer.computeSampleSize(1024, 1024, 512))
        assertEquals(32, StickerNormalizer.computeSampleSize(30000, 30000, 512))
        assertTrue(30000 / StickerNormalizer.computeSampleSize(30000, 30000, 512) <= 1024)
    }

    @Test
    fun computeAlphaDistanceSquaredMatchesExactEuclideanDistance() {
        val pixels = IntArray(25) { 0 }
        pixels[2 * 5 + 2] = 0xFF000000.toInt()
        val distSq = StickerNormalizer.computeAlphaDistanceSquared(pixels, width = 5, height = 5)
        for (y in 0 until 5) {
            for (x in 0 until 5) {
                val dx = x - 2
                val dy = y - 2
                val expected = (dx * dx + dy * dy).toFloat()
                assertEquals(expected, distSq[y * 5 + x], 0.001f)
            }
        }
    }

    // --- Metadata validation, legacy defaults, corrupt JSON, orphan sweep, restore merge ---

    @Test
    fun legacyStickerStoreJsonDeserializesWithDefaultsAndEffectiveDimensions() {
        val legacyJson = """
            {
              "stickers": [
                {
                  "id": "abc-123",
                  "fileName": "abc-123.webp",
                  "thumbFileName": "abc-123_thumb.webp",
                  "mimeType": "image/webp",
                  "sizeBytes": 12345,
                  "createdAt": 1700000000000,
                  "contentHash": "deadbeef"
                },
                {
                  "id": "anim-456",
                  "fileName": "anim-456.webp",
                  "thumbFileName": "anim-456_thumb.webp",
                  "mimeType": "image/webp",
                  "sizeBytes": 54321,
                  "isAnimated": true,
                  "createdAt": 1700000000001,
                  "contentHash": "cafebabe"
                }
              ],
              "linkedFolderUris": ["content://example/tree/primary%3APictures"],
              "addWhiteOutlineByDefault": true,
              "unknownFutureField": true
            }
        """.trimIndent()

        val decoded = StickerStorage.json.decodeFromString<StickerStoreData>(legacyJson)
        assertTrue(decoded.dismissedSourceUris.isEmpty())
        assertEquals(2, decoded.stickers.size)

        val staticEntry = decoded.stickers[0]
        assertEquals("abc-123", staticEntry.id)
        assertFalse(staticEntry.hasOutline)
        assertFalse(staticEntry.isAnimated)
        assertFalse(staticEntry.pinned)
        assertEquals(0L, staticEntry.lastUsedAt)
        assertNull(staticEntry.sourceUri)
        assertEquals(STICKER_CANVAS_SIZE, staticEntry.effectiveWidth)
        assertEquals(STICKER_CANVAS_SIZE, staticEntry.effectiveHeight)

        val animatedEntry = decoded.stickers[1]
        assertTrue(animatedEntry.isAnimated)
        // Legacy animated entries without persisted dimensions must not claim 512x512
        assertEquals(0, animatedEntry.effectiveWidth)
        assertEquals(0, animatedEntry.effectiveHeight)
    }

    @Test
    fun stickerIdAndEntryValidationRejectsTraversalAndMismatchedMime() {
        val dir = tempFolder.newFolder("stickers_validation")
        val validWebp = File(dir, "550e8400-e29b-41d4-a716-446655440000.webp").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        File(dir, "550e8400-e29b-41d4-a716-446655440000_thumb.webp").writeBytes(byteArrayOf(1, 2))

        assertTrue(isValidStickerId("550e8400-e29b-41d4-a716-446655440000"))
        assertTrue(isValidStickerId("abc_123"))
        assertFalse(isValidStickerId(null))
        assertFalse(isValidStickerId(""))
        assertFalse(isValidStickerId("../../files/x"))
        assertFalse(isValidStickerId("id.with.dots"))
        assertFalse(isValidStickerId("id/slash"))
        assertFalse(isValidStickerId("a".repeat(129)))

        val goodEntry = StickerEntry(
            id = "550e8400-e29b-41d4-a716-446655440000",
            fileName = validWebp.name,
            thumbFileName = "550e8400-e29b-41d4-a716-446655440000_thumb.webp",
            mimeType = "image/webp",
            sizeBytes = 4L,
            createdAt = 1L,
            contentHash = "hash1"
        )
        assertTrue(isValidStickerEntry(goodEntry, dir))

        // Path traversal in id
        assertFalse(isValidStickerEntry(goodEntry.copy(id = "../../files/x"), dir))
        // Mismatched mime vs file extension
        assertFalse(isValidStickerEntry(goodEntry.copy(mimeType = "image/png"), dir))
        // Disallowed mime
        assertFalse(isValidStickerEntry(goodEntry.copy(mimeType = "image/jpeg"), dir))
        // Non-image thumbFileName
        assertFalse(isValidStickerEntry(goodEntry.copy(thumbFileName = "stickers.json"), dir))
        // Missing file on disk
        assertFalse(isValidStickerEntry(goodEntry.copy(fileName = "missing.webp"), dir))
    }

    @Test
    fun corruptJsonIsMovedAsideAndExistingStickerFilesAreRecoveredNotWiped() {
        val dir = tempFolder.newFolder("stickers_corrupt")
        val meta = File(dir, STICKER_METADATA_FILE_NAME)
        meta.writeText("{ broken json !!!")

        val existingSticker = File(dir, "abc-123.webp").apply {
            writeBytes(buildMinimalWebP(vp8xFlags = 0x10, anmfCount = 0))
        }
        val existingThumb = File(dir, "abc-123_thumb.webp").apply {
            writeBytes(byteArrayOf(9, 8, 7))
        }

        val outcome = loadMetadataFromDir(dir, meta, nowMs = 1700000000000L)
        assertTrue(outcome.wasCorrupt)
        assertFalse(outcome.writeBlocked)
        assertNotNull(outcome.quarantinedFile)
        assertTrue(outcome.quarantinedFile!!.name.startsWith("stickers.json.corrupt-"))
        assertTrue(outcome.quarantinedFile!!.isFile)
        assertFalse(meta.exists())

        // Existing sticker files remain intact and are recovered
        assertTrue(existingSticker.isFile)
        assertTrue(existingThumb.isFile)
        assertEquals(1, outcome.data.stickers.size)
        assertEquals("abc-123", outcome.data.stickers.first().id)
        assertEquals("abc-123_thumb.webp", outcome.data.stickers.first().thumbFileName)
    }

    @Test
    fun sweepOrphanStickerFilesRemovesUnreferencedAssetsAndPreservesMetadataAndCorruptBackups() {
        val dir = tempFolder.newFolder("stickers_sweep")
        val pngCache = tempFolder.newFolder("stickers_png_cache")

        val kept = File(dir, "keep-1.webp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val keptThumb = File(dir, "keep-1_thumb.webp").apply { writeBytes(byteArrayOf(1, 2)) }
        val orphanWebp = File(dir, "orphan-9.webp").apply { writeBytes(byteArrayOf(4, 5)) }
        val orphanTmp = File(dir, "sticker_outline_123.tmp").apply { writeBytes(byteArrayOf(6)) }
        val meta = File(dir, STICKER_METADATA_FILE_NAME).apply { writeText("{}") }
        val corruptBackup = File(dir, "$STICKER_METADATA_FILE_NAME.corrupt-123").apply { writeText("bad") }

        val keptPng = File(pngCache, "keep-1.png").apply { writeBytes(byteArrayOf(1)) }
        val orphanPng = File(pngCache, "orphan-9.png").apply { writeBytes(byteArrayOf(2)) }

        val entry = StickerEntry(
            id = "keep-1",
            fileName = kept.name,
            thumbFileName = keptThumb.name,
            mimeType = "image/webp",
            sizeBytes = 3L,
            createdAt = 1L,
            contentHash = "h1"
        )

        val deletedCount = sweepOrphanStickerFiles(dir, pngCache, listOf(entry))
        assertEquals(3, deletedCount)
        assertTrue(kept.isFile)
        assertTrue(keptThumb.isFile)
        assertTrue(meta.isFile)
        assertTrue(corruptBackup.isFile)
        assertTrue(keptPng.isFile)
        assertFalse(orphanWebp.exists())
        assertFalse(orphanTmp.exists())
        assertFalse(orphanPng.exists())
    }

    @Test
    fun mergeRestoredStickerDirsPreservesExistingOnNonDestructiveAndDropsLinkedFolders() {
        val targetDir = tempFolder.newFolder("stickers_target")
        val stagedDir = tempFolder.newFolder("stickers_staged")

        File(targetDir, "local-1.webp").writeBytes(byteArrayOf(1, 1, 1))
        File(targetDir, "local-1_thumb.webp").writeBytes(byteArrayOf(1, 1))
        val localEntry = StickerEntry(
            id = "local-1",
            fileName = "local-1.webp",
            thumbFileName = "local-1_thumb.webp",
            mimeType = "image/webp",
            sizeBytes = 3L,
            createdAt = 100L,
            contentHash = "hash-local",
            sourceUri = "content://local/doc/1"
        )
        val current = StickerStoreData(
            stickers = listOf(localEntry),
            linkedFolderUris = listOf("content://local/tree/folder")
        )

        // Restored backup has: 1 duplicate hash, 1 colliding id with different hash, 1 poison id, and linkedFolderUris
        File(stagedDir, "dup.webp").writeBytes(byteArrayOf(1, 1, 1))
        File(stagedDir, "dup_thumb.webp").writeBytes(byteArrayOf(1, 1))
        File(stagedDir, "local-1.webp").writeBytes(byteArrayOf(2, 2, 2))
        File(stagedDir, "local-1_thumb.webp").writeBytes(byteArrayOf(2, 2))
        val restoredData = StickerStoreData(
            stickers = listOf(
                StickerEntry(
                    id = "dup",
                    fileName = "dup.webp",
                    thumbFileName = "dup_thumb.webp",
                    mimeType = "image/webp",
                    sizeBytes = 3L,
                    createdAt = 50L,
                    contentHash = "hash-local"
                ),
                StickerEntry(
                    id = "local-1",
                    fileName = "local-1.webp",
                    thumbFileName = "local-1_thumb.webp",
                    mimeType = "image/webp",
                    sizeBytes = 3L,
                    createdAt = 60L,
                    contentHash = "hash-restored-different",
                    sourceUri = "content://other-device/doc/9"
                ),
                StickerEntry(
                    id = "../../evil",
                    fileName = "dup.webp",
                    thumbFileName = "dup_thumb.webp",
                    mimeType = "image/webp",
                    sizeBytes = 3L,
                    createdAt = 70L,
                    contentHash = "hash-evil"
                )
            ),
            linkedFolderUris = listOf("content://other-device/tree/ungranted")
        )
        File(stagedDir, STICKER_METADATA_FILE_NAME).writeText(
            StickerStorage.json.encodeToString(StickerStoreData.serializer(), restoredData)
        )

        val merged = mergeRestoredStickerDirs(current, stagedDir, targetDir, destructive = false)
        assertEquals(2, merged.stickers.size)
        // Local linkedFolderUris preserved; restored ungranted linkedFolderUris NOT imported
        assertEquals(listOf("content://local/tree/folder"), merged.linkedFolderUris)
        // Original local file untouched (still [1, 1, 1])
        assertArrayEquals(byteArrayOf(1, 1, 1), File(targetDir, "local-1.webp").readBytes())
        // Colliding restored entry got a fresh id & file and dropped sourceUri
        val importedRestored = merged.stickers.first { it.contentHash == "hash-restored-different" }
        assertFalse(importedRestored.id == "local-1")
        assertNull(importedRestored.sourceUri)
        assertArrayEquals(byteArrayOf(2, 2, 2), File(targetDir, importedRestored.fileName).readBytes())

        // Destructive restore drops ALL linkedFolderUris
        val destructiveMerged = mergeRestoredStickerDirs(current, stagedDir, targetDir, destructive = true)
        assertTrue(destructiveMerged.linkedFolderUris.isEmpty())
        assertEquals(2, destructiveMerged.stickers.size)
        assertTrue(destructiveMerged.stickers.all { it.sourceUri == null })
    }

    @Test
    fun externalUriValidationRejectsNonContentAndOwnProviders() {
        val ownPkg = "org.futo.inputmethod.latin.unstable"
        val ownAuthorities = setOf("$ownPkg.stickers", "$ownPkg.clipboard", "$ownPkg.font")

        assertTrue(
            isAllowedExternalUriSchemeAndAuthority(
                scheme = "content",
                authority = "com.android.providers.media.documents",
                ownPackageName = ownPkg,
                resolvedProviderPackage = "com.android.providers.media.module",
                ownAuthorities = ownAuthorities
            )
        )
        assertFalse(
            isAllowedExternalUriSchemeAndAuthority(
                scheme = "file",
                authority = "",
                ownPackageName = ownPkg,
                resolvedProviderPackage = null,
                ownAuthorities = ownAuthorities
            )
        )
        assertFalse(
            isAllowedExternalUriSchemeAndAuthority(
                scheme = "content",
                authority = "$ownPkg.clipboard",
                ownPackageName = ownPkg,
                resolvedProviderPackage = ownPkg,
                ownAuthorities = ownAuthorities
            )
        )
        assertFalse(
            isAllowedExternalUriSchemeAndAuthority(
                scheme = "content",
                authority = "com.custom.own.provider",
                ownPackageName = ownPkg,
                resolvedProviderPackage = ownPkg,
                ownAuthorities = ownAuthorities
            )
        )
    }

    @Test
    fun safDisplayNameFilterSkipsTrashedAndHiddenFiles() {
        assertTrue(shouldSkipSafDisplayName(".trashed-1700000000-photo.png"))
        assertTrue(shouldSkipSafDisplayName(".pending-12345.webp"))
        assertTrue(shouldSkipSafDisplayName(".nomedia"))
        assertFalse(shouldSkipSafDisplayName("cat.webp"))
        assertFalse(shouldSkipSafDisplayName(null))
    }

    // --- StickerProvider filename validation ---

    @Test
    fun safeFileNameValidationAcceptsValidAndRejectsTraversal() {
        assertTrue(isSafeStickerFileName("550e8400-e29b-41d4-a716-446655440000.webp"))
        assertTrue(isSafeStickerFileName("sticker_01.png"))
        assertTrue(isSafeStickerFileName("anim.gif"))

        assertFalse(isSafeStickerFileName(null))
        assertFalse(isSafeStickerFileName(""))
        assertFalse(isSafeStickerFileName("."))
        assertFalse(isSafeStickerFileName(".."))
        assertFalse(isSafeStickerFileName("../secret.webp"))
        assertFalse(isSafeStickerFileName("a..b.webp"))
        assertFalse(isSafeStickerFileName("sub/file.webp"))
        assertFalse(isSafeStickerFileName("sub\\file.webp"))
        assertFalse(isSafeStickerFileName("bad\u0000name.webp"))
        assertFalse(isSafeStickerFileName("has space.webp"))
        assertFalse(isSafeStickerFileName("a".repeat(256)))
    }

    @Test
    fun mimeTypeForStickerFileNameMapsKnownExtensions() {
        assertEquals("image/webp", mimeTypeForStickerFileName("abc.webp"))
        assertEquals("image/webp", mimeTypeForStickerFileName("abc.WEBP"))
        assertEquals("image/png", mimeTypeForStickerFileName("abc.png"))
        assertEquals("image/gif", mimeTypeForStickerFileName("abc.gif"))
        assertNull(mimeTypeForStickerFileName("abc.jpg"))
        assertNull(mimeTypeForStickerFileName("stickers.json"))
        assertNull(mimeTypeForStickerFileName("../abc.webp"))
    }

    @Test
    fun resolveStickerMimeTypeHonorsOnlyCompatibleOverridesAndRejectsNonStickerFiles() {
        assertEquals(
            "image/webp.wasticker",
            resolveStickerMimeType("abc.webp", isPngCache = false, overrideMime = "image/webp.wasticker")
        )
        assertEquals(
            "image/webp",
            resolveStickerMimeType("abc.webp", isPngCache = false, overrideMime = null)
        )
        assertEquals(
            "image/png",
            resolveStickerMimeType("abc.png", isPngCache = false, overrideMime = "image/webp.wasticker")
        )
        assertEquals(
            "image/gif",
            resolveStickerMimeType("abc.gif", isPngCache = false, overrideMime = "image/webp.wasticker")
        )
        assertEquals(
            "image/png",
            resolveStickerMimeType("abc.png", isPngCache = true, overrideMime = "image/webp.wasticker")
        )
        assertNull(resolveStickerMimeType("abc.webp", isPngCache = true, overrideMime = null))
        assertNull(resolveStickerMimeType("stickers.json", isPngCache = false, overrideMime = "image/webp"))
        assertNull(resolveStickerMimeType("../abc.webp", isPngCache = false, overrideMime = null))
    }

    // --- Animated header detection, canvas caps & tray icon filter ---

    @Test
    fun detectsAnimatedVsStaticGifAndParsesLogicalScreenSize() {
        val singleFrameGif = buildMinimalGif(frames = 1, width = 512, height = 512)
        val multiFrameGif = buildMinimalGif(frames = 2, width = 480, height = 270)
        val hugeCanvasGif = buildMinimalGif(frames = 2, width = 30000, height = 30000)

        assertFalse(StickerNormalizer.isAnimatedGif(singleFrameGif))
        assertTrue(StickerNormalizer.isAnimatedGif(multiFrameGif))
        assertEquals(480 to 270, StickerNormalizer.parseGifLogicalScreenSize(multiFrameGif))
        assertEquals(30000 to 30000, StickerNormalizer.parseGifLogicalScreenSize(hugeCanvasGif))
        assertTrue(StickerNormalizer.isAnimatedCanvasWithinCap(480, 270))
        assertTrue(StickerNormalizer.isAnimatedCanvasWithinCap(1024, 1024))
        assertFalse(StickerNormalizer.isAnimatedCanvasWithinCap(30000, 30000))
        assertFalse(StickerNormalizer.isAnimatedCanvasWithinCap(1025, 512))
    }

    @Test
    fun detectsAnimatedGifWithGctLctGceAndHandlesTruncatedBytes() {
        val complexAnimated = buildComplexGif(frames = 2, hasGct = true, hasLct = true, hasGce = true)
        val complexSingle = buildComplexGif(frames = 1, hasGct = true, hasLct = true, hasGce = true)
        assertTrue(StickerNormalizer.isAnimatedGif(complexAnimated))
        assertFalse(StickerNormalizer.isAnimatedGif(complexSingle))

        for (len in 0..20) {
            assertFalse(StickerNormalizer.isAnimatedGif(complexAnimated.copyOf(len)))
        }
    }

    @Test
    fun isAnimatedWebPRequiresAtLeastTwoAnmfChunksAndParsesCanvasSize() {
        val staticWebp = buildMinimalWebP(vp8xFlags = 0x10, anmfCount = 0, width = 512, height = 512)
        val zeroAnmfFlagWebp = buildMinimalWebP(vp8xFlags = 0x12, includeAnimChunk = true, anmfCount = 0, width = 512, height = 512)
        val singleAnmfWebp = buildMinimalWebP(vp8xFlags = 0x12, includeAnimChunk = true, anmfCount = 1, width = 512, height = 512)
        val twoAnmfWebp = buildMinimalWebP(vp8xFlags = 0x12, includeAnimChunk = true, anmfCount = 2, width = 320, height = 240)

        assertFalse(StickerNormalizer.isAnimatedWebP(staticWebp))
        assertFalse(StickerNormalizer.isAnimatedWebP(zeroAnmfFlagWebp))
        assertFalse(StickerNormalizer.isAnimatedWebP(singleAnmfWebp))
        assertTrue(StickerNormalizer.isAnimatedWebP(twoAnmfWebp))

        assertEquals(512 to 512, StickerNormalizer.parseWebPCanvasSize(staticWebp))
        assertEquals(320 to 240, StickerNormalizer.parseWebPCanvasSize(twoAnmfWebp))
    }

    @Test
    fun isAnimatedWebPHandlesOverflowingChunkSizesSafely() {
        val maxIntChunk = buildWebPWithRawChunkSize(Int.MAX_VALUE)
        val maxUnsignedChunk = buildWebPWithRawChunkSize(-1) // 0xFFFFFFFF
        assertFalse(StickerNormalizer.isAnimatedWebP(maxIntChunk))
        assertFalse(StickerNormalizer.isAnimatedWebP(maxUnsignedChunk))
    }

    @Test
    fun trayIconEntryFilterSkipsTrayIconsAndKeepsStickers() {
        assertTrue(isTrayIconEntry("tray.png", 96, 96))
        assertTrue(isTrayIconEntry("pack/cover.webp", 512, 512))
        assertTrue(isTrayIconEntry("pack\\cover.webp", 512, 512))
        assertTrue(isTrayIconEntry("pack/pack_tray.png", 96, 96))
        assertTrue(isTrayIconEntry("pack/icon_01.png", 96, 96))
        assertFalse(isTrayIconEntry("pack/01.webp", 512, 512))
        assertFalse(isTrayIconEntry("pack/small_cat.webp", 96, 96))
    }

    @Test
    fun shouldSkipZipEntryHandlesSlashAndBackslash() {
        assertTrue(shouldSkipZipEntry("__MACOSX/foo.webp"))
        assertTrue(shouldSkipZipEntry("__MACOSX\\foo.webp"))
        assertTrue(shouldSkipZipEntry("pack/__MACOSX/foo.webp"))
        assertTrue(shouldSkipZipEntry("pack\\__MACOSX\\foo.webp"))
        assertTrue(shouldSkipZipEntry(".DS_Store"))
        assertTrue(shouldSkipZipEntry("pack/.hidden.png"))
        assertTrue(shouldSkipZipEntry("pack\\.hidden.png"))
        assertTrue(shouldSkipZipEntry("pack/"))
        assertFalse(shouldSkipZipEntry("pack/01.webp"))
        assertFalse(shouldSkipZipEntry("pack\\01.jpg"))
    }

    @Test
    fun readBoundedBytesEnforcesExactBoundary() {
        val exact = ByteArray(16) { it.toByte() }
        val over = ByteArray(17) { it.toByte() }
        assertArrayEquals(exact, readBoundedBytes(ByteArrayInputStream(exact), maxBytes = 16))
        assertNull(readBoundedBytes(ByteArrayInputStream(over), maxBytes = 16))
    }

    private fun buildMinimalGif(frames: Int, width: Int = 1, height: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (width and 0xFF).toByte(),
                ((width ushr 8) and 0xFF).toByte(),
                (height and 0xFF).toByte(),
                ((height ushr 8) and 0xFF).toByte(),
                0x00,
                0,
                0
            )
        )
        repeat(frames) {
            out.write(0x2C)
            out.write(byteArrayOf(0, 0, 0, 0, 1, 0, 1, 0, 0x00))
            out.write(2)
            out.write(0)
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    private fun buildComplexGif(
        frames: Int,
        hasGct: Boolean,
        hasLct: Boolean,
        hasGce: Boolean
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        val lsdPacked = if (hasGct) 0x81 else 0x00
        out.write(byteArrayOf(2, 0, 2, 0, lsdPacked.toByte(), 0, 0))
        if (hasGct) {
            out.write(ByteArray(3 * 4))
        }
        repeat(frames) {
            if (hasGce) {
                out.write(byteArrayOf(0x21, 0xF9.toByte(), 4, 0, 10, 0, 0, 0))
            }
            out.write(0x2C)
            val lctPacked = if (hasLct) 0x80 else 0x00
            out.write(byteArrayOf(0, 0, 0, 0, 2, 0, 2, 0, lctPacked.toByte()))
            if (hasLct) {
                out.write(ByteArray(3 * 2))
            }
            out.write(byteArrayOf(2, 2, 0x44, 0x01, 0))
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    private fun buildWebPWithRawChunkSize(rawChunkSize: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(20, 0, 0, 0))
        out.write("WEBP".toByteArray(Charsets.US_ASCII))
        out.write("JUNK".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (rawChunkSize and 0xFF).toByte(),
                ((rawChunkSize ushr 8) and 0xFF).toByte(),
                ((rawChunkSize ushr 16) and 0xFF).toByte(),
                ((rawChunkSize ushr 24) and 0xFF).toByte()
            )
        )
        out.write(ByteArray(8))
        return out.toByteArray()
    }

    private fun buildMinimalWebP(
        vp8xFlags: Int,
        includeAnimChunk: Boolean = false,
        anmfCount: Int = 0,
        width: Int = 512,
        height: Int = 512
    ): ByteArray {
        val wMinus1 = (width - 1).coerceAtLeast(0)
        val hMinus1 = (height - 1).coerceAtLeast(0)
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        body.write("VP8X".toByteArray(Charsets.US_ASCII))
        body.write(byteArrayOf(10, 0, 0, 0))
        body.write(
            byteArrayOf(
                vp8xFlags.toByte(),
                0,
                0,
                0,
                (wMinus1 and 0xFF).toByte(),
                ((wMinus1 ushr 8) and 0xFF).toByte(),
                ((wMinus1 ushr 16) and 0xFF).toByte(),
                (hMinus1 and 0xFF).toByte(),
                ((hMinus1 ushr 8) and 0xFF).toByte(),
                ((hMinus1 ushr 16) and 0xFF).toByte()
            )
        )
        if (includeAnimChunk) {
            body.write("ANIM".toByteArray(Charsets.US_ASCII))
            body.write(byteArrayOf(6, 0, 0, 0))
            body.write(byteArrayOf(0, 0, 0, 0, 0, 0))
        }
        repeat(anmfCount) {
            body.write("ANMF".toByteArray(Charsets.US_ASCII))
            body.write(byteArrayOf(16, 0, 0, 0))
            body.write(ByteArray(16))
        }
        val payload = body.toByteArray()
        val riff = ByteArrayOutputStream()
        riff.write("RIFF".toByteArray(Charsets.US_ASCII))
        val size = payload.size
        riff.write(
            byteArrayOf(
                (size and 0xFF).toByte(),
                ((size ushr 8) and 0xFF).toByte(),
                ((size ushr 16) and 0xFF).toByte(),
                ((size ushr 24) and 0xFF).toByte()
            )
        )
        riff.write(payload)
        return riff.toByteArray()
    }
}
