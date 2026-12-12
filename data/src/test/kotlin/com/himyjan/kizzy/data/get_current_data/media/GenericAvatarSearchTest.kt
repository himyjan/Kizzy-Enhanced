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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the generic avatar-search fallback works when provider-specific lookups
 * produce no channel ID / profile URL — the case that left small images null for
 * YouTube, SoundCloud, and every other media host.
 */
class GenericAvatarSearchTest {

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

    private fun resolver(engine: MockEngine): MetadataResolver =
        MetadataResolver(logger = logger, client = HttpClient(engine))
            .also { createdResolvers.add(it) }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.htmlResponse(content: String) = respond(
        content = content,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "text/html"),
    )

    @Test
    fun `youtube avatar harvested from search when no video id or profile url exists`() = runBlocking {
        val avatar = "https://yt3.ggpht.com/a/channel-avatar=s176-c-k-c0x00ffffff-no-rj"
        val requested = mutableListOf<String>()
        val res = resolver(MockEngine { request ->
            requested.add(request.url.toString())
            // YouTube initial-data JSON embeds avatar URLs rather than <img> tags.
            htmlResponse("""{"avatarThumbnails":[{"url":"$avatar"}]}""")
        })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Deep down",
                MediaMetadata.METADATA_KEY_ARTIST to "Aimer",
            ),
        )

        assertEquals(avatar, res.getChannelIconUrl(meta, "com.google.android.youtube"))
        assertTrue("Expected a search request, got $requested", requested.isNotEmpty())
        // Cached: no repeated search on the next presence tick.
        val callsAfterFirst = requested.size
        assertEquals(avatar, res.getChannelIconUrl(meta, "com.google.android.youtube"))
        assertEquals(callsAfterFirst, requested.size)
    }

    @Test
    fun `soundcloud avatar harvested from provider search when no track or profile url exists`() = runBlocking {
        val avatar = "https://i1.sndcdn.com/avatars-000999111222-abcd12-t500x500.jpg"
        val requested = mutableListOf<String>()
        val res = resolver(MockEngine { request ->
            val url = request.url.toString()
            requested.add(url)
            when {
                url.contains("soundcloud.com/search/sounds") ->
                    // Track lookup finds nothing -> no username -> no profile page.
                    htmlResponse("<html></html>")
                url.contains("soundcloud.com/search") ->
                    htmlResponse("""<a href="/artist"><img src="$avatar" alt="Test Artist" /></a>""")
                else -> htmlResponse("<html></html>")
            }
        })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Some Track",
                MediaMetadata.METADATA_KEY_ARTIST to "Test Artist",
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/search/sounds?q=Test+Artist",
            ),
        )

        assertEquals(avatar, res.getChannelIconUrl(meta, "com.soundcloud.android"))
        assertTrue(
            "Expected provider search page to be used, got $requested",
            requested.any { it.contains("soundcloud.com/search") && !it.contains("/sounds") },
        )
    }

    @Test
    fun `host detection works for every provider-specific metadata key`() = runBlocking {
        // Each of these custom keys must identify its host so the avatar fallback
        // uses the provider's own search page rather than a generic web search.
        val hostKeys = mapOf(
            "spotify_url" to "https://open.spotify.com/track/abc" to "open.spotify.com",
            "apple_music_url" to "https://music.apple.com/us/album/123" to "music.apple.com",
            "deezer_url" to "https://www.deezer.com/track/456" to "deezer.com",
            "soundcloud_url" to "https://soundcloud.com/artist/track" to "soundcloud.com",
            "amazon_url" to "https://music.amazon.com/albums/789" to "music.amazon.com",
            "tidal_url" to "https://tidal.com/browse/track/111" to "tidal.com",
            "kkbox_url" to "https://www.kkbox.com/tw/tc/song/222" to "kkbox.com",
            "linemusic_url" to "https://music.line.me/track/333" to "music.line.me",
            "joox_url" to "https://www.joox.com/my/song/444" to "joox.com",
            "bilibili_url" to "https://www.bilibili.com/video/BV1xx" to "bilibili.com",
            "nicovideo_url" to "https://www.nicovideo.jp/watch/sm555" to "nicovideo.jp",
            "streetvoice_url" to "https://streetvoice.com/artist/songs/song" to "streetvoice.com",
        )
        val avatar = "https://cdn.example.com/avatar.jpg"

        for ((entry, expectedHost) in hostKeys) {
            val (key, url) = entry
            val requested = mutableListOf<String>()
            val res = resolver(MockEngine { request ->
                requested.add(request.url.toString())
                htmlResponse("""<a href="/artist"><img src="$avatar" alt="Artist" /></a>""")
            })
            val meta = metadata(
                mapOf(
                    MediaMetadata.METADATA_KEY_TITLE to "Track",
                    MediaMetadata.METADATA_KEY_ARTIST to "Artist",
                    key to url,
                ),
            )

            assertEquals("Host detection failed for $key", expectedHost, res.detectHostHint(meta, emptyList()))
            assertEquals("Icon resolution failed for $key", avatar, res.getChannelIconUrl(meta, "com.example.player"))
            assertTrue("No lookup performed for $key", requested.isNotEmpty())
        }
    }

    @Test
    fun `generic web search fallback works for any media host`() = runBlocking {
        val avatar = "https://cdn.example.com/artist-avatar.jpg"
        val requested = mutableListOf<String>()
        val res = resolver(MockEngine { request ->
            requested.add(request.url.toString())
            htmlResponse("""<a href="/artist"><img src="$avatar" alt="Unknown Artist" /></a>""")
        })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Unknown Track",
                MediaMetadata.METADATA_KEY_ARTIST to "Unknown Artist",
                "android.media.metadata.SOURCE_URL" to "https://kkbox.com/demo/track",
            ),
        )

        assertEquals(avatar, res.getChannelIconUrl(meta, "com.example.unknown_player"))
        assertTrue("Expected a search request, got $requested", requested.isNotEmpty())
    }

    @Test
    fun `spotify channel icon harvested from artist profile page`() = runBlocking {
        val avatar = "https://i.scdn.co/image/ab6761610000e5eb1234567890abcdef"
        val requested = mutableListOf<String>()
        val res = resolver(MockEngine { request ->
            requested.add(request.url.toString())
            // Spotify artist pages embed the artist image as an og:image meta tag.
            htmlResponse("""<meta property="og:image" content="$avatar" />""")
        })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Some Song",
                MediaMetadata.METADATA_KEY_ARTIST to "Test Artist",
                "android.media.metadata.SOURCE_URL" to "https://open.spotify.com/artist/1abcXYZ",
            ),
        )

        assertEquals(avatar, res.getChannelIconUrl(meta, "com.spotify.music"))
        assertTrue(
            "Expected a spotify artist profile request, got $requested",
            requested.any { it.contains("open.spotify.com/artist") },
        )
    }

    @Test
    fun `spotify channel icon falls back to duckduckgo html harvest`() = runBlocking {
        val avatar = "https://i.scdn.co/image/ab6761610000e5ebfedcba9876543210"
        val requested = mutableListOf<String>()
        val res = resolver(MockEngine { request ->
            requested.add(request.url.toString())
            when {
                // Artist profile page has no usable og:image -> fallback to generic search.
                request.url.toString().contains("open.spotify.com/artist") ->
                    htmlResponse("<html><body>No image here</body></html>")
                // DuckDuckGo HTML result embeds the Spotify CDN image.
                else ->
                    htmlResponse(
                        """<a href="https://open.spotify.com/artist/abc"><img src="$avatar" alt="Test Artist" /></a>""",
                    )
            }
        })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Some Song",
                MediaMetadata.METADATA_KEY_ARTIST to "Test Artist",
                "android.media.metadata.SOURCE_URL" to "https://open.spotify.com/track/1abcXYZ",
            ),
        )

        assertEquals(avatar, res.getChannelIconUrl(meta, "com.spotify.music"))
        assertTrue(
            "Expected a DuckDuckGo search request, got $requested",
            requested.any { it.contains("duckduckgo.com/html") },
        )
    }
}
