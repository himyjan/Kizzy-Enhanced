package com.himyjan.kizzy.data.get_current_data.media

import android.media.MediaMetadata
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaMetadataReaderTest {

    /**
     * Builds a [MediaMetadata] mock with String-valued keys.
     *
     * Real Android [MediaMetadata] / [android.os.Bundle] instances throw [ClassCastException]
     * when [MediaMetadata.getLong] is invoked on a String key. Mocking this behavior allows
     * testing the defensive fallback in [MediaMetadataReader.safeExplicit].
     */
    private fun stringMetadata(vararg pairs: Pair<String, String>): MediaMetadata {
        val meta = mockk<MediaMetadata>(relaxed = true)
        val keys = pairs.map { it.first }.toSet()
        every { meta.keySet() } returns keys
        for ((key, value) in pairs) {
            every { meta.containsKey(key) } returns true
            every { meta.getString(key) } returns value
            every { meta.getText(key) } returns (value as CharSequence)
            every { meta.getLong(key) } throws ClassCastException("Stored as String, not a Long")
        }
        return meta
    }

    /**
     * Builds a [MediaMetadata] mock with Long-valued keys.
     *
     * Real Android [MediaMetadata] / [android.os.Bundle] instances throw [ClassCastException]
     * when [MediaMetadata.getString] or [MediaMetadata.getText] is invoked on a Long key.
     */
    private fun longMetadata(vararg pairs: Pair<String, Long>): MediaMetadata {
        val meta = mockk<MediaMetadata>(relaxed = true)
        val keys = pairs.map { it.first }.toSet()
        every { meta.keySet() } returns keys
        for ((key, value) in pairs) {
            every { meta.containsKey(key) } returns true
            every { meta.getLong(key) } returns value
            every { meta.getText(key) } throws ClassCastException("Stored as Long, not a CharSequence")
            every { meta.getString(key) } throws ClassCastException("Stored as Long, not a String")
        }
        return meta
    }

    // --- safeText ---

    @Test
    fun safeTextReturnsNullOnNullMetadata() {
        assertNull(MediaMetadataReader.safeText(null, "any_key"))
    }

    @Test
    fun safeTextReturnsNullOnMissingKey() {
        val meta = stringMetadata(MediaMetadata.METADATA_KEY_TITLE to "Song")
        assertNull(MediaMetadataReader.safeText(meta, "missing_key"))
    }

    @Test
    fun safeTextReturnsStringValue() {
        val meta = stringMetadata(MediaMetadata.METADATA_KEY_TITLE to "Come Over")
        assertEquals("Come Over", MediaMetadataReader.safeText(meta, MediaMetadata.METADATA_KEY_TITLE))
    }

    @Test
    fun safeTextReturnsNullOnBlankString() {
        val meta = stringMetadata(MediaMetadata.METADATA_KEY_TITLE to "   ")
        assertNull(MediaMetadataReader.safeText(meta, MediaMetadata.METADATA_KEY_TITLE))
    }

    @Test
    fun safeTextReturnsNullOnNonStringKey() {
        val meta = stringMetadata(MediaMetadata.METADATA_KEY_DURATION to "12345")
        assertNull(MediaMetadataReader.safeText(meta, MediaMetadata.METADATA_KEY_DURATION))
    }

    // --- readDurationMs ---

    @Test
    fun readDurationMsReadsLongValue() {
        val meta = longMetadata(MediaMetadata.METADATA_KEY_DURATION to 180_000L)
        assertEquals(180_000L, MediaMetadataReader.readDurationMs(meta))
    }

    @Test
    fun readDurationMsFallsBackToStringValue() {
        // Edge / browser clients publish duration as a String; getLong throws CCE.
        val meta = stringMetadata(MediaMetadata.METADATA_KEY_DURATION to "161000")
        assertEquals(161_000L, MediaMetadataReader.readDurationMs(meta))
    }

    @Test
    fun readDurationMsReturnsNullOnMissingKey() {
        val meta = stringMetadata(MediaMetadata.METADATA_KEY_TITLE to "Song")
        assertNull(MediaMetadataReader.readDurationMs(meta))
    }

    // --- safeExplicit ---

    @Test
    fun safeExplicitReturnsNullOnNullMetadata() {
        assertNull(MediaMetadataReader.safeExplicit(null))
    }

    @Test
    fun safeExplicitReturnsNullOnMissingKey() {
        val meta = stringMetadata(MediaMetadata.METADATA_KEY_TITLE to "Song")
        assertNull(MediaMetadataReader.safeExplicit(meta))
    }

    @Test
    fun safeExplicitReturnsTrueOnLongOne() {
        val meta = longMetadata(MediaMetadataReader.KEY_IS_EXPLICIT to 1L)
        assertEquals(true, MediaMetadataReader.safeExplicit(meta))
    }

    @Test
    fun safeExplicitReturnsFalseOnLongZero() {
        val meta = longMetadata(MediaMetadataReader.KEY_IS_EXPLICIT to 0L)
        assertEquals(false, MediaMetadataReader.safeExplicit(meta))
    }

    @Test
    fun safeExplicitReturnsTrueOnStringOne() {
        val meta = stringMetadata(MediaMetadataReader.KEY_IS_EXPLICIT to "1")
        assertEquals(true, MediaMetadataReader.safeExplicit(meta))
    }

    @Test
    fun safeExplicitReturnsTrueOnStringTrue() {
        val meta = stringMetadata(MediaMetadataReader.KEY_IS_EXPLICIT to "true")
        assertEquals(true, MediaMetadataReader.safeExplicit(meta))
    }

    @Test
    fun safeExplicitReturnsFalseOnStringZero() {
        val meta = stringMetadata(MediaMetadataReader.KEY_IS_EXPLICIT to "0")
        assertEquals(false, MediaMetadataReader.safeExplicit(meta))
    }

    @Test
    fun safeExplicitReturnsFalseOnStringFalse() {
        val meta = stringMetadata(MediaMetadataReader.KEY_IS_EXPLICIT to "false")
        assertEquals(false, MediaMetadataReader.safeExplicit(meta))
    }

    @Test
    fun safeExplicitReturnsNullOnUnparseableString() {
        val meta = stringMetadata(MediaMetadataReader.KEY_IS_EXPLICIT to "maybe")
        assertNull(MediaMetadataReader.safeExplicit(meta))
    }
}
