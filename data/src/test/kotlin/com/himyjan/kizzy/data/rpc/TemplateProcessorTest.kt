/*
 * ******************************************************************
 *  * TemplateProcessorTest.kt is part of Kizzy
 *  *  and can not be copied and/or distributed without the express
 *  * permission of yzziK(Vaibhav)
 * ******************************************************************
 */
package com.himyjan.kizzy.data.rpc

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Covers template expansion guardrails that do not require a real MediaSession:
 * app-context resolution, battery/playback tokens, token stripping, and the
 * fallback rule for separator-only results.
 */
class TemplateProcessorTest {

    @Test
    fun `blank template returns null`() {
        val processor = TemplateProcessor()
        assertNull(processor.process(null))
        assertNull(processor.process("   "))
    }

    @Test
    fun `app context resolves app name and strips media tokens`() {
        val processor = TemplateProcessor(detectedAppInfo = CommonRpc(name = "Chess"))

        assertEquals("Playing Chess", processor.process("Playing ${TemplateKeys.APP_NAME}"))
        // Media tokens are deliberately not mapped to app fields; they are stripped so the
        // caller falls back to the app's own details/state instead of showing raw tokens.
        assertEquals("Playing ", processor.process("Playing ${TemplateKeys.MEDIA_TITLE}"))
    }

    @Test
    fun `battery and playback tokens resolve`() {
        val processor = TemplateProcessor(
            batteryLevel = 42,
            playbackState = PlaybackState.STATE_PLAYING,
        )
        assertEquals("42% ▶", processor.process("${TemplateKeys.BATTERY} ${TemplateKeys.PLAYBACK}"))
    }

    @Test
    fun `missing battery strips its token`() {
        val processor = TemplateProcessor(batteryLevel = null)
        assertEquals("Level: ", processor.process("Level: ${TemplateKeys.BATTERY}"))
    }

    @Test
    fun `unknown or malformed tokens are stripped`() {
        val processor = TemplateProcessor()
        assertEquals("hello ", processor.process("hello {{unknown_token}}"))
        assertEquals("hello {{oops", processor.process("hello {{oops"))
    }

    @Test
    fun `lyrics token resolves only when Show Lyrics supplies a line`() {
        // Manual RPC only passes lyricLine while the Show Lyrics switch is on; without it
        // the token must be stripped rather than leaking "{{lyrics}}" into Discord.
        val withLyrics = TemplateProcessor(lyricLine = "first line\n second line")
        assertEquals(
            "Track · first line · second line",
            withLyrics.process("Track · ${TemplateKeys.LYRICS}"),
        )
        val withoutLyrics = TemplateProcessor()
        assertEquals("Track · ", withoutLyrics.process("Track · ${TemplateKeys.LYRICS}"))
    }

    @Test
    fun `media tokens resolve from metadata even without package name or app name`() {
        val metadata = io.mockk.mockk<android.media.MediaMetadata>(relaxed = true)
        io.mockk.every { metadata.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) } returns "Harusaruhi"
        io.mockk.every { metadata.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST) } returns "Artist"
        val processor = TemplateProcessor(mediaMetadata = metadata)
        assertEquals("Harusaruhi", processor.process("${TemplateKeys.MEDIA_TITLE}"))
        assertEquals("Artist", processor.process("${TemplateKeys.MEDIA_ARTIST}"))
    }

    @Test
    fun `separator-only template result falls back`() {
        assertEquals("fallback", " – ".resolvedPresenceTextOr("fallback"))
        assertEquals("fallback", " • | ".resolvedPresenceTextOr("fallback"))
        assertEquals("fallback", "{{media_title}}".resolvedPresenceTextOr("fallback"))
        assertEquals("fallback", null.resolvedPresenceTextOr("fallback"))
        assertEquals("Real text", "  Real text  ".resolvedPresenceTextOr("fallback"))
    }
}
