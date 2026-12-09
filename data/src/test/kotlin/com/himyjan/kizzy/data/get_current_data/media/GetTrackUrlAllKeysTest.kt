package com.himyjan.kizzy.data.get_current_data.media

import android.media.MediaMetadata
import com.himyjan.kizzy.domain.interfaces.Logger
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Every candidate key in MetadataResolver.getTrackUrl() must resolve a URL, not
 * just the standard Android keys. This guards all provider-specific metadata keys
 * (youtube_url, spotify_url, apple_music_url, kkbox_url, joox_url, ...).
 */
class GetTrackUrlAllKeysTest {

    private val logger: Logger = mockk(relaxed = true)
    private val resolver = MetadataResolver(logger, mockk(relaxed = true))

    private fun metadata(key: String, value: String): MediaMetadata {
        val meta = mockk<MediaMetadata>(relaxed = true)
        every { meta.keySet() } returns setOf(key)
        every { meta.getString(key) } returns value
        return meta
    }

    @Test
    fun `all getTrackUrl candidate keys resolve to canonical media URLs`() {
        val spotify = "https://open.spotify.com/track/track123"
        val youtube = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        val apple = "https://music.apple.com/us/album/alb123/trk456"
        val deezer = "https://www.deezer.com/track/456"
        val soundcloud = "https://soundcloud.com/artist/track"
        val amazon = "https://music.amazon.com/track/789"
        val tidal = "https://tidal.com/browse/track/111"
        val kkbox = "https://www.kkbox.com/tw/tc/song/222"
        val line = "https://music.line.me/track/333"
        val joox = "https://www.joox.com/my/song/444"
        val bilibili = "https://www.bilibili.com/video/BV1xx411c7mD"
        val nico = "https://www.nicovideo.jp/watch/sm555"
        val streetvoice = "https://streetvoice.com/artist/songs/song"

        val cases: List<Triple<String, String, String>> = listOf(
            Triple("android.media.metadata.SOURCE_URL", spotify, spotify),
            Triple("android.media.metadata.MEDIA_URI", spotify, spotify),
            Triple(MediaMetadata.METADATA_KEY_MEDIA_ID, spotify, spotify),
            Triple("youtube_url", youtube, "https://youtu.be/dQw4w9WgXcQ"),
            Triple("video_url", youtube, "https://youtu.be/dQw4w9WgXcQ"),
            Triple("source_url", spotify, spotify),
            Triple("media_url", spotify, spotify),
            Triple("content_url", spotify, spotify),
            Triple("spotify_url", spotify, spotify),
            Triple("spotify_track_url", spotify, spotify),
            Triple("apple_music_url", apple, apple),
            Triple("apple_track_url", apple, apple),
            Triple("deezer_url", deezer, deezer),
            Triple("deezer_track_url", deezer, deezer),
            Triple("soundcloud_url", soundcloud, soundcloud),
            Triple("amazon_url", amazon, amazon),
            Triple("amazon_track_url", amazon, amazon),
            Triple("tidal_url", tidal, "https://tidal.com/track/111"),
            Triple("tidal_track_url", tidal, "https://tidal.com/track/111"),
            Triple("kkbox_url", kkbox, "https://kkbox.com/tw/tc/song/222"),
            Triple("kkbox_track_url", kkbox, "https://kkbox.com/tw/tc/song/222"),
            Triple("linemusic_url", line, line),
            Triple("linemusic_track_url", line, line),
            Triple("joox_url", joox, "https://joox.com/my/song/444"),
            Triple("joox_track_url", joox, "https://joox.com/my/song/444"),
            Triple("bilibili_url", bilibili, bilibili),
            Triple("nicovideo_url", nico, nico),
            Triple("streetvoice_url", streetvoice, streetvoice),
        )

        cases.forEach { (key, input, expected) ->
            val actual = resolver.getTrackUrl(metadata(key, input), packageName = null)
            assertEquals("getTrackUrl failed for key '$key'", expected, actual)
        }

        MetadataResolver.unregister(resolver)
    }
}
