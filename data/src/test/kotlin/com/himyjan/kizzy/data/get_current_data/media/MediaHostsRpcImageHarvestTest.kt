package com.himyjan.kizzy.data.get_current_data.media

import android.media.MediaMetadata
import com.himyjan.kizzy.domain.interfaces.Logger
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Verifies large (cover) and small (channel/profile icon) RPC artwork URLs can be
 * obtained for every host in MetadataResolver.MEDIA_HOSTS — either directly from
 * MediaMetadata or harvested from page HTML og:image.
 */
@RunWith(Parameterized::class)
class MediaHostsRpcImageHarvestTest(
    private val hostEntry: String,
) {

    companion object {
        /** Mirrors MEDIA_HOSTS in MetadataResolver.kt. */
        private val ALL_MEDIA_HOSTS = listOf(
            "music.apple.com", "itunes.apple.com", "open.spotify.com", "play.spotify.com",
            "youtube.com", "youtu.be", "ymusicapp.com",
            "music.youtube.com", "deezer.com", "soundcloud.com", "on.soundcloud.com",
            "music.amazon.com", "music.amazon.co.jp", "amazon.com/music",
            "tidal.com", "bandcamp.com", "qobuz.com", "play.qobuz.com",
            "nicovideo.jp", "sp.nicovideo.jp", "bilibili.com", "m.bilibili.com",
            "twitch.tv", "netflix.com", "disneyplus.com",
            "music.163.com", "y.qq.com", "streetvoice.com",
            "kkbox.com", "music.line.me", "music-tw.line.me", "joox.com",
            "bugs.co.kr", "melon.com", "genie.co.kr", "flo-music.co.kr",
            "vibe.naver.com", "archive.org", "chzzk.naver.com", "sooplive.co.kr",
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun data(): List<Array<Any>> = ALL_MEDIA_HOSTS.map { arrayOf(it) }

        private fun sampleUrl(host: String): String = when (host) {
            "youtu.be" -> "https://youtu.be/dQw4w9WgXcQ"
            "youtube.com", "music.youtube.com", "ymusicapp.com" ->
                "https://$host/channel/UCabcdefghijk"
            "amazon.com/music" -> "https://www.amazon.com/music/track/B0012345"
            "on.soundcloud.com" -> "https://on.soundcloud.com/abc123xyz"
            "nicovideo.jp", "sp.nicovideo.jp" -> "https://$host/watch/sm9"
            "bilibili.com", "m.bilibili.com" -> "https://$host/video/BV1xx411c7mD"
            else -> "https://$host/demo_artist/demo-track"
        }

        private fun profileUrl(host: String): String = when (host) {
            "soundcloud.com", "on.soundcloud.com" -> "https://soundcloud.com/demo_artist"
            "streetvoice.com" -> "https://streetvoice.com/demo_artist/"
            else -> "https://$host/demo_artist"
        }
    }

    private val logger: Logger = mockk(relaxed = true)
    private val createdResolvers = mutableListOf<MetadataResolver>()

    @After
    fun tearDown() {
        createdResolvers.forEach(MetadataResolver::unregister)
        createdResolvers.clear()
    }

    private fun metadata(entries: Map<String, String>): MediaMetadata {
        val meta = mockk<MediaMetadata>(relaxed = true)
        every { meta.keySet() } returns entries.keys.toSet()
        entries.forEach { (key, value) -> every { meta.getString(key) } returns value }
        return meta
    }

    private fun resolverReturning(ogImageUrl: String): MetadataResolver {
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    respond(
                        content = """<meta property="og:image" content="$ogImageUrl" />""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
            }
        }
        return MetadataResolver(logger = logger, client = client)
            .also { createdResolvers.add(it) }
    }

    @Test
    fun `large rpc image url from metadata or page og_image for host`() = runBlocking {
        val safeHost = hostEntry.replace('/', '_')
        val metadataCover = "https://cdn.example.test/$safeHost/large-meta.jpg"
        val htmlCover = "https://cdn.example.test/$safeHost/large-og.jpg"
        val resolver = resolverReturning(htmlCover)

        val withArtworkUri = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI to metadataCover,
                "android.media.metadata.SOURCE_URL" to sampleUrl(hostEntry),
            ),
        )
        assertEquals(metadataCover, resolver.getCoverArtUrl(withArtworkUri, packageName = null))

        val withoutArtworkUri = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Sample Track",
                "android.media.metadata.SOURCE_URL" to sampleUrl(hostEntry),
            ),
        )
        val harvested = resolver.harvestProviderArtworkUrl(withoutArtworkUri, packageName = null)
        assertNotNull("Expected harvested large artwork for $hostEntry", harvested)
        assertEquals(htmlCover, harvested)
    }

    @Test
    fun `small rpc image url from page og_image for host`() = runBlocking {
        val safeHost = hostEntry.replace('/', '_')
        val smallOg = "https://cdn.example.test/$safeHost/small-og.jpg"
        val resolver = resolverReturning(smallOg)

        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Sample Track",
                MediaMetadata.METADATA_KEY_ARTIST to "Sample Artist",
                "android.media.metadata.SOURCE_URL" to sampleUrl(hostEntry),
            ),
        )
        val icon = resolver.getChannelIconUrl(
            metadata = meta,
            packageName = null,
            extraValues = listOf(profileUrl(hostEntry)),
        )
        assertNotNull("Expected small icon/og:image for $hostEntry", icon)
        assertEquals(smallOg, icon)
    }
}
