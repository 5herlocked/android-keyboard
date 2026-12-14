package org.futo.inputmethod.latin.uix

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MimeTypeMatchesTest {
    @Test
    fun exactMatchesSucceed() {
        assertTrue(mimeTypeMatches("image/webp", "image/webp"))
        assertTrue(mimeTypeMatches("image/png", "image/png"))
        assertTrue(mimeTypeMatches("image/webp.wasticker", "image/webp.wasticker"))
        assertTrue(mimeTypeMatches("IMAGE/PNG", "image/png"))
        assertTrue(mimeTypeMatches(" image/webp ", "image/webp"))
    }

    @Test
    fun subtypeWildcardMatchesSameMajorType() {
        assertTrue(mimeTypeMatches("image/*", "image/webp"))
        assertTrue(mimeTypeMatches("image/*", "image/png"))
        assertTrue(mimeTypeMatches("image/*", "image/gif"))
        assertTrue(mimeTypeMatches("image/*", "image/webp.wasticker"))
        assertFalse(mimeTypeMatches("text/*", "image/png"))
        assertFalse(mimeTypeMatches("video/*", "image/webp"))
    }

    @Test
    fun universalWildcardMatchesAnyValidMimeType() {
        assertTrue(mimeTypeMatches("*/*", "image/webp"))
        assertTrue(mimeTypeMatches("*/*", "image/png"))
        assertTrue(mimeTypeMatches("*/*", "image/gif"))
        assertTrue(mimeTypeMatches("*/*", "text/plain"))
    }

    @Test
    fun mismatchesAndMalformedInputsReturnFalse() {
        assertFalse(mimeTypeMatches("image/webp.wasticker", "image/webp"))
        assertFalse(mimeTypeMatches("image/webp", "image/webp.wasticker"))
        assertFalse(mimeTypeMatches("image/png", "image/webp"))
        assertFalse(mimeTypeMatches("*/png", "image/png"))
        assertFalse(mimeTypeMatches("", "image/png"))
        assertFalse(mimeTypeMatches("image/png", ""))
        assertFalse(mimeTypeMatches("invalid", "invalid"))
        assertFalse(mimeTypeMatches("image/", "image/png"))
        assertFalse(mimeTypeMatches("/png", "image/png"))
        assertFalse(mimeTypeMatches("image/png/extra", "image/png"))
        assertFalse(mimeTypeMatches("*/*", "invalid"))
    }
}
