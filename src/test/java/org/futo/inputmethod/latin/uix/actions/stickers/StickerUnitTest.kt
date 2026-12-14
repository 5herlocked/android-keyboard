package org.futo.inputmethod.latin.uix.actions.stickers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class StickerUnitTest {
    // --- StickerSender.selectStickerDelivery ---

    @Test
    fun whatsappStaticWebpWithinCapSelectsWaSticker() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = 100L * 1024L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp", "image/png")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp.wasticker", usePngFallback = false), plan)
    }

    @Test
    fun whatsappStaticWebpOverCapFallsBackToRegularWebp() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = false,
            fileSizeBytes = 100L * 1024L + 1L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp", "image/png")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp", usePngFallback = false), plan)
    }

    @Test
    fun whatsappAnimatedWebpWithin500KbSelectsWaSticker() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = true,
            fileSizeBytes = 500L * 1024L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp")
        )
        assertEquals(StickerDeliveryPlan.Commit("image/webp.wasticker", usePngFallback = false), plan)
    }

    @Test
    fun whatsappAnimatedWebpOver500KbFallsBackToRegularWebp() {
        val plan = StickerSender.selectStickerDelivery(
            stickerMimeType = "image/webp",
            isAnimated = true,
            fileSizeBytes = 500L * 1024L + 1L,
            supportedMimeTypes = listOf("image/webp.wasticker", "image/webp")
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

    // --- StickerNormalizer.computeFitRect ---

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
        // Incompatible override on PNG or GIF must not spoof MIME
        assertEquals(
            "image/png",
            resolveStickerMimeType("abc.png", isPngCache = false, overrideMime = "image/webp.wasticker")
        )
        assertEquals(
            "image/gif",
            resolveStickerMimeType("abc.gif", isPngCache = false, overrideMime = "image/webp.wasticker")
        )
        // PNG cache rejects non-PNG filenames and ignores wasticker override
        assertEquals(
            "image/png",
            resolveStickerMimeType("abc.png", isPngCache = true, overrideMime = "image/webp.wasticker")
        )
        assertNull(resolveStickerMimeType("abc.webp", isPngCache = true, overrideMime = null))
        // Metadata or traversal files are rejected
        assertNull(resolveStickerMimeType("stickers.json", isPngCache = false, overrideMime = "image/webp"))
        assertNull(resolveStickerMimeType("../abc.webp", isPngCache = false, overrideMime = null))
    }

    // --- Animated header detection & tray icon filter ---

    @Test
    fun detectsAnimatedVsStaticGif() {
        val singleFrameGif = buildMinimalGif(frames = 1)
        val multiFrameGif = buildMinimalGif(frames = 2)
        assertFalse(StickerNormalizer.isAnimatedGif(singleFrameGif))
        assertTrue(StickerNormalizer.isAnimatedGif(multiFrameGif))
    }

    @Test
    fun detectsAnimatedGifWithGctLctGceAndHandlesTruncatedBytes() {
        val complexAnimated = buildComplexGif(frames = 2, hasGct = true, hasLct = true, hasGce = true)
        val complexSingle = buildComplexGif(frames = 1, hasGct = true, hasLct = true, hasGce = true)
        assertTrue(StickerNormalizer.isAnimatedGif(complexAnimated))
        assertFalse(StickerNormalizer.isAnimatedGif(complexSingle))

        // Truncated GIFs must not throw and should return false
        for (len in 0..20) {
            assertFalse(StickerNormalizer.isAnimatedGif(complexAnimated.copyOf(len)))
        }
    }

    @Test
    fun detectsAnimatedVsStaticWebP() {
        val staticWebp = buildMinimalWebP(vp8xFlags = 0x10, includeAnimChunk = false)
        val animatedFlagWebp = buildMinimalWebP(vp8xFlags = 0x12, includeAnimChunk = false)
        val animatedChunkWebp = buildMinimalWebP(vp8xFlags = 0x00, includeAnimChunk = true)

        assertFalse(StickerNormalizer.isAnimatedWebP(staticWebp))
        assertTrue(StickerNormalizer.isAnimatedWebP(animatedFlagWebp))
        assertTrue(StickerNormalizer.isAnimatedWebP(animatedChunkWebp))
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

    private fun buildMinimalGif(frames: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        // Logical screen descriptor: 1x1, no GCT
        out.write(byteArrayOf(1, 0, 1, 0, 0x00, 0, 0))
        repeat(frames) {
            // Image descriptor: 0x2C + 9 bytes (no LCT)
            out.write(0x2C)
            out.write(byteArrayOf(0, 0, 0, 0, 1, 0, 1, 0, 0x00))
            // LZW min code size + empty sub-block terminator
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
        // Logical screen descriptor: 2x2; if hasGct, flag 0x80 with size N=1 -> 4 entries (12 bytes)
        val lsdPacked = if (hasGct) 0x81 else 0x00
        out.write(byteArrayOf(2, 0, 2, 0, lsdPacked.toByte(), 0, 0))
        if (hasGct) {
            out.write(ByteArray(3 * 4))
        }
        repeat(frames) {
            if (hasGce) {
                // Graphics Control Extension: 0x21 0xF9 0x04 <4 bytes> 0x00
                out.write(byteArrayOf(0x21, 0xF9.toByte(), 4, 0, 10, 0, 0, 0))
            }
            // Image descriptor: 0x2C + 9 bytes; if hasLct, flag 0x80 with N=0 -> 2 entries (6 bytes)
            out.write(0x2C)
            val lctPacked = if (hasLct) 0x80 else 0x00
            out.write(byteArrayOf(0, 0, 0, 0, 2, 0, 2, 0, lctPacked.toByte()))
            if (hasLct) {
                out.write(ByteArray(3 * 2))
            }
            // LZW min code size + one 2-byte sub-block + terminator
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

    private fun buildMinimalWebP(vp8xFlags: Int, includeAnimChunk: Boolean): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        // VP8X chunk (10 bytes payload)
        body.write("VP8X".toByteArray(Charsets.US_ASCII))
        body.write(byteArrayOf(10, 0, 0, 0))
        body.write(byteArrayOf(vp8xFlags.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0))
        if (includeAnimChunk) {
            body.write("ANIM".toByteArray(Charsets.US_ASCII))
            body.write(byteArrayOf(6, 0, 0, 0))
            body.write(byteArrayOf(0, 0, 0, 0, 0, 0))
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
