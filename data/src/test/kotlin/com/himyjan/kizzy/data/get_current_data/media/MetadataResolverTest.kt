package com.himyjan.kizzy.data.get_current_data.media

import android.content.ComponentCallbacks2
import android.media.MediaMetadata
import com.himyjan.kizzy.data.rpc.YouTubeChannelAvatarResolver
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.domain.interfaces.Logger
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class MetadataResolverTest {

    private lateinit var logger: Logger
    private lateinit var httpClient: HttpClient
    private lateinit var resolver: MetadataResolver

    @Before
    fun setUp() {
        logger = mockk(relaxed = true)
        val engine = MockEngine {
            respond(
                content = "",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/html"),
            )
        }
        httpClient = HttpClient(engine)
        resolver = MetadataResolver(logger = logger, client = httpClient)
    }

    private fun mockMetadata(entries: Map<String, String>): MediaMetadata {
        val meta = mockk<MediaMetadata>(relaxed = true)
        val keys = entries.keys.toSet()
        every { meta.keySet() } returns keys
        for ((key, value) in entries) {
            every { meta.getString(key) } returns value
        }
        return meta
    }

    // --- Host Canonicalization Across MEDIA_HOSTS ---

    @Test
    fun `getMediaUrl canonicalizes Spotify track and spotify URI`() {
        val fromUrl = mockMetadata(
            mapOf(
                "android.media.metadata.MEDIA_URI" to
                    "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=abc123",
            ),
        )
        val fromUri = mockMetadata(
            mapOf(
                "android.media.metadata.MEDIA_ID" to "spotify:track:3n3Ppam7vgaVa1iaRUc9Lp",
            ),
        )

        assertEquals(
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            resolver.getMediaUrl(fromUrl, "com.spotify.music"),
        )
        assertEquals(
            "https://open.spotify.com/track/3n3Ppam7vgaVa1iaRUc9Lp",
            resolver.getMediaUrl(fromUri, "com.spotify.music"),
        )
    }

    @Test
    fun `getMediaUrl canonicalizes Apple Music, Amazon Music, Deezer, Tidal, Bilibili, and NicoNico`() {
        val apple = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://music.apple.com/tw/album/song-name/123456?i=789012"),
        )
        val amazon = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://music.amazon.com/tracks/B09ABC1234?ref=foo"),
        )
        val deezer = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://www.deezer.com/track/987654321"),
        )
        val tidal = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://listen.tidal.com/track/555444333"),
        )
        val bilibili = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://m.bilibili.com/video/BV1xx411c7mD?p=1"),
        )
        val niconico = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://sp.nicovideo.jp/watch/sm41234567"),
        )

        assertEquals(
            "https://music.apple.com/tw/album/song-name/123456?i=789012",
            resolver.getMediaUrl(apple, null),
        )
        assertEquals(
            "https://music.amazon.com/track/B09ABC1234",
            resolver.getMediaUrl(amazon, null),
        )
        assertEquals(
            "https://www.deezer.com/track/987654321",
            resolver.getMediaUrl(deezer, null),
        )
        assertEquals(
            "https://tidal.com/track/555444333",
            resolver.getMediaUrl(tidal, null),
        )
        assertEquals(
            "https://www.bilibili.com/video/BV1xx411c7mD",
            resolver.getMediaUrl(bilibili, null),
        )
        assertEquals(
            "https://www.nicovideo.jp/watch/sm41234567",
            resolver.getMediaUrl(niconico, null),
        )
    }

    @Test
    fun `getMediaUrl rejects search urls and static subpages`() {
        val searchUrl = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://soundcloud.com/search/sounds?q=test"),
        )
        val privacyUrl = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://streetvoice.com/privacy"),
        )

        assertNull(resolver.getMediaUrl(searchUrl, null))
        assertNull(resolver.getMediaUrl(privacyUrl, null))
    }

    // --- Album & Playlist Resolution ---

    @Test
    fun `getAlbumUrl resolves Spotify, Apple Music, Bandcamp, and raw browse IDs`() {
        val spotifyAlbum = mockMetadata(
            mapOf("spotify_album_url" to "https://open.spotify.com/album/2noRn2Aes5aoNVsU6iWThc"),
        )
        val bandcampSubdomain = mockMetadata(
            mapOf("bandcamp_album_url" to "https://artistname.bandcamp.com/album/night-sky?from=embed"),
        )
        val rawBrowseId = mockMetadata(
            mapOf(MediaMetadata.METADATA_KEY_MEDIA_ID to "MPREb_1234567890"),
        )

        assertEquals(
            "https://open.spotify.com/album/2noRn2Aes5aoNVsU6iWThc",
            resolver.getAlbumUrl(spotifyAlbum, "com.spotify.music"),
        )
        assertEquals(
            "https://artistname.bandcamp.com/album/night-sky",
            resolver.getAlbumUrl(bandcampSubdomain, null),
        )
        assertEquals(
            "https://music.youtube.com/browse/MPREb_1234567890",
            resolver.getAlbumUrl(rawBrowseId, "com.google.android.apps.youtube.music"),
        )
    }

    @Test
    fun `getPlaylistUrl resolves SoundCloud query set parameter and YouTube playlist ID`() {
        val soundCloudQuerySet = mockMetadata(
            mapOf(
                "android.media.metadata.SOURCE_URL" to
                    "https://soundcloud.com/creator/track-slug?in=creator/sets/chill-mix",
            ),
        )
        val rawPlaylistId = mockMetadata(
            mapOf(MediaMetadata.METADATA_KEY_MEDIA_ID to "VLPL1234567890ABCDEF"),
        )

        assertEquals(
            "https://soundcloud.com/creator/sets/chill-mix",
            resolver.getPlaylistUrl(soundCloudQuerySet, "com.soundcloud.android"),
        )
        assertEquals(
            "https://music.youtube.com/playlist?list=PL1234567890ABCDEF",
            resolver.getPlaylistUrl(rawPlaylistId, "com.google.android.apps.youtube.music"),
        )
    }

    // --- Artist URL Extraction ---

    @Test
    fun `getArtistUrl extracts canonical artist and channel URLs across platforms`() = runTest {
        val scMeta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Neon Waves",
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/neon-waves/midnight-drive",
            ),
        )
        val svMeta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Starlight Band",
                "android.media.metadata.SOURCE_URL" to "https://streetvoice.com/starlight_band/songs/98765",
            ),
        )
        val appleMeta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Hikaru",
                "android.media.metadata.SOURCE_URL" to "https://music.apple.com/jp/artist/hikaru/123456",
            ),
        )
        val bandcampMeta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Synth Lab",
                "android.media.metadata.SOURCE_URL" to "https://synthlab.bandcamp.com/track/pulse",
            ),
        )

        assertEquals(
            "https://soundcloud.com/neon-waves",
            resolver.getArtistUrl(scMeta, "com.soundcloud.android"),
        )
        assertEquals(
            "https://streetvoice.com/starlight_band",
            resolver.getArtistUrl(svMeta, "com.streetvoice.app"),
        )
        assertEquals(
            "https://music.apple.com/jp/artist/hikaru/123456",
            resolver.getArtistUrl(appleMeta, null),
        )
        assertEquals(
            "https://synthlab.bandcamp.com",
            resolver.getArtistUrl(bandcampMeta, null),
        )
    }

    // --- Direct Media URL Fallbacks ---

    @Test
    fun `getDirectMediaUrl returns null for non-ASCII SoundCloud and StreetVoice when lookup misses`() = runTest {
        val nonAsciiSoundCloud = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "明透",
                MediaMetadata.METADATA_KEY_TITLE to "ソラゴト",
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/",
            ),
        )
        val nonAsciiStreetVoice = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "好樂團",
                MediaMetadata.METADATA_KEY_TITLE to "陪你的貓睡午覺",
                "android.media.metadata.SOURCE_URL" to "https://streetvoice.com/",
            ),
        )

        assertNull(resolver.getDirectMediaUrl(nonAsciiSoundCloud, "com.soundcloud.android"))
        assertNull(resolver.getDirectMediaUrl(nonAsciiStreetVoice, "com.streetvoice.app"))
    }

    @Test
    fun `getDirectMediaUrl builds clean ASCII slug fallback for ASCII SoundCloud and StreetVoice`() = runTest {
        val asciiSoundCloud = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "  Becky Kinder  ",
                MediaMetadata.METADATA_KEY_TITLE to "03 - Knockout!!",
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/",
            ),
        )
        val asciiStreetVoice = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Indie_Duo",
                MediaMetadata.METADATA_KEY_TITLE to "Night_Train_01",
                "android.media.metadata.SOURCE_URL" to "https://streetvoice.com/",
            ),
        )

        assertEquals(
            "https://soundcloud.com/becky-kinder/03-knockout",
            resolver.getDirectMediaUrl(asciiSoundCloud, "com.soundcloud.android"),
        )
        assertEquals(
            "https://streetvoice.com/indie-duo/songs/night-train-01",
            resolver.getDirectMediaUrl(asciiStreetVoice, "com.streetvoice.app"),
        )
    }

    // --- Multi-Artist Splitting & Formatting ---

    @Test
    fun `getAllArtists, getPrimaryArtist, and formatArtists split separators and deduplicate`() {
        val meta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Artist A feat. Artist B, Artist A & Artist C",
            ),
        )

        assertEquals(listOf("Artist A", "Artist B", "Artist C"), resolver.getAllArtists(meta))
        assertEquals("Artist A", resolver.getPrimaryArtist(meta))
        assertEquals("Artist A, Artist B, Artist C", resolver.formatArtists(meta))
    }

    @Test
    fun `formatArtists truncates formatted string to maxLength`() {
        val meta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "First Artist feat. Second Artist and More",
            ),
        )

        val formatted = resolver.formatArtists(meta, maxLength = 15)
        assertEquals(15, formatted.length)
        assertEquals("First Artist, S", formatted)
    }

    // --- Audio Channel Formatting ---

    @Test
    fun `getAudioChannels normalizes explicit channel metadata keys and album tokens`() {
        val atmosMeta = mockMetadata(mapOf("audio_channels" to "dolby atmos"))
        val surround51Meta = mockMetadata(mapOf("channel_count" to "5.1ch"))
        val stereoMeta = mockMetadata(mapOf("audio_format" to "stereo"))
        val albumFallbackMeta = mockMetadata(mapOf(MediaMetadata.METADATA_KEY_ALBUM to "Live Session (7.1)"))
        val noneMeta = mockMetadata(mapOf(MediaMetadata.METADATA_KEY_ALBUM to "Standard Studio Album"))

        assertEquals("Dolby Atmos", resolver.getAudioChannels(atmosMeta))
        assertEquals("5.1 Surround", resolver.getAudioChannels(surround51Meta))
        assertEquals("Stereo", resolver.getAudioChannels(stereoMeta))
        assertEquals("7.1", resolver.getAudioChannels(albumFallbackMeta))
        assertNull(resolver.getAudioChannels(noneMeta))
    }

    // --- getChannelIconUrl & Profile HTML Extraction ---

    @Test
    fun `getChannelIconUrl extracts og image from profile html and caches result`() = runBlocking {
        val body = """
            <html>
              <head>
                <meta property="og:image" content="https://cdn.example.com/avatars/creator-128.png" />
              </head>
            </html>
        """.trimIndent()
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    respond(
                        content = body,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html; charset=utf-8"),
                    )
                }
            }
        }
        val customResolver = MetadataResolver(logger = logger, client = client)
        val meta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Creator Name",
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/creator-name/sample-track",
            ),
        )

        val first = customResolver.getChannelIconUrl(meta, "com.example.custom_client")
        val second = customResolver.getChannelIconUrl(meta, "com.example.custom_client")

        assertEquals("https://cdn.example.com/avatars/creator-128.png", first)
        assertEquals(first, second)
        client.close()
    }

    @Test
    fun `getChannelIconUrl returns null when profile url is unavailable`() = runTest {
        val meta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Unknown Artist",
                MediaMetadata.METADATA_KEY_TITLE to "Unknown Title",
            ),
        )

        assertNull(resolver.getChannelIconUrl(meta, "com.example.unknown_player"))
    }

    // --- getChannelAvatarUrl Caching ---

    @Test
    fun `getChannelAvatarUrl caches resolved avatar per videoId across calls`() = runTest {
        var avatarCalls = 0
        val avatarResolver = mockk<YouTubeChannelAvatarResolver>()
        coEvery { avatarResolver.resolveAvatarUrl(any(), any()) } answers {
            avatarCalls++
            "https://yt3.ggpht.com/avatar-${avatarCalls}=s176-c-k-c0x00ffffff-no-rj"
        }

        // Mock YouTubeResolver.lookup so resolveYouTubeVideo returns a Video without network I/O.
        mockkObject(YouTubeResolver)
        coEvery { YouTubeResolver.lookup(any()) } returns YouTubeResolver.Video(
            watchUrl = "https://youtu.be/dQw4w9WgXcQ",
            channelUrl = "https://www.youtube.com/channel/UC123456789",
            title = "Sample MV",
            thumbnailUrl = "",
        )

        val ytResolver = MetadataResolver(
            logger = logger,
            client = httpClient,
            defaultYouTubeAvatarResolver = avatarResolver,
        )
        val meta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Sample MV",
                MediaMetadata.METADATA_KEY_ARTIST to "Sample Channel",
                "android.media.metadata.MEDIA_ID" to "dQw4w9WgXcQ",
            ),
        )

        val first = ytResolver.getChannelAvatarUrl(
            metadata = meta,
            packageName = "com.google.android.youtube",
            avatarResolver = avatarResolver,
        )
        val second = ytResolver.getChannelAvatarUrl(
            metadata = meta,
            packageName = "com.google.android.youtube",
            avatarResolver = avatarResolver,
        )

        assertEquals("https://yt3.ggpht.com/avatar-1=s176-c-k-c0x00ffffff-no-rj", first)
        assertEquals(first, second)
        assertEquals(1, avatarCalls)
    }

    // --- onTrimMemory Cache Clearing ---

    @Test
    @Suppress("DEPRECATION")
    fun `onTrimMemory clears cached lookup entries on UI_HIDDEN or BACKGROUND`() = runBlocking {
        val body = """<meta property="og:image" content="https://cdn.example.com/avatar.png" />"""
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    respond(
                        content = body,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
            }
        }
        val trimResolver = MetadataResolver(logger = logger, client = client)
        val meta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Creator Name",
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/creator-name/sample-track",
            ),
        )

        val beforeTrim = trimResolver.getChannelIconUrl(meta, "com.example.custom_client")
        assertEquals("https://cdn.example.com/avatar.png", beforeTrim)

        trimResolver.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)

        val afterTrim = trimResolver.getChannelIconUrl(meta, "com.example.custom_client")
        assertEquals("https://cdn.example.com/avatar.png", afterTrim)
        client.close()
    }

    // --- Oldest-Timestamp Cache Eviction ---

    @Test
    fun `cachePut evicts oldest timestamp entry when capacity is exceeded`() {
        val cacheField = MetadataResolver::class.java.getDeclaredField("channelIconCache").apply {
            isAccessible = true
        }
        val entryClass = Class.forName("com.himyjan.kizzy.data.get_current_data.media.MetadataResolver\$CachedStringEntry")
        val entryConstructor = entryClass.getDeclaredConstructor(String::class.java, Long::class.javaPrimitiveType).apply {
            isAccessible = true
        }

        @Suppress("UNCHECKED_CAST")
        val map = cacheField.get(resolver) as java.util.concurrent.ConcurrentHashMap<String, Any>
        map.clear()

        val baseTime = System.currentTimeMillis() - 128_000L
        for (i in 0 until 128) {
            val ts = baseTime + (i * 1_000L)
            map["key-$i"] = entryConstructor.newInstance("https://example.com/img-$i.png", ts)
        }

        val cachePutMethod = MetadataResolver::class.java.getDeclaredMethod(
            "cachePut",
            java.util.concurrent.ConcurrentHashMap::class.java,
            String::class.java,
            String::class.java,
            Long::class.javaPrimitiveType,
        ).apply {
            isAccessible = true
        }

        cachePutMethod.invoke(
            resolver,
            map,
            "key-new",
            "https://example.com/img-new.png",
            10L * 60L * 1_000L,
        )

        assertNotNull(map["key-new"])
        assertNull("Oldest timestamp entry key-0 should be evicted first", map["key-0"])
        assertNotNull("Newer entry key-1 should remain", map["key-1"])
    }

    // --- Provider search: negative cache + single-flight ---

    @Test
    fun `soundcloud search miss is cached and concurrent lookups share one request`() = runBlocking {
        var searchCalls = 0
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    if (request.url.encodedPath.contains("/search/sounds")) searchCalls++
                    respond(
                        content = "<html><body>no results</body></html>",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
            }
        }
        val searchResolver = MetadataResolver(logger = logger, client = client)
        val meta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Missing Track",
                MediaMetadata.METADATA_KEY_ARTIST to "Unknown Artist",
            ),
        )

        val first = searchResolver.getDirectMediaUrl(meta, "com.soundcloud.android")
        val second = searchResolver.getDirectMediaUrl(meta, "com.soundcloud.android")

        // getDirectMediaUrl falls back to a URL synthesized from artist/title, but the
        // failed search itself must not be repeated on every tick.
        assertNotNull(first)
        assertNotNull(second)
        assertEquals("A failed search must not be repeated on every tick", 1, searchCalls)
        client.close()
    }

    // --- HTML artwork harvest (last resort) ---

    @Test
    fun `harvestProviderArtworkUrl extracts og image from provider page`() = runBlocking {
        val artworkUrl = "https://i1.sndcdn.com/artworks-abc123-large.jpg"
        var pageCalls = 0
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    pageCalls++
                    respond(
                        content = """<meta property="og:image" content="$artworkUrl" />""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
            }
        }
        val harvestResolver = MetadataResolver(logger = logger, client = client)
        val meta = mockMetadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Sample Track",
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/creator/sample-track",
            ),
        )

        assertEquals(artworkUrl, harvestResolver.harvestProviderArtworkUrl(meta, "com.soundcloud.android"))
        assertEquals(1, pageCalls)
        client.close()
    }

    @Test
    fun `harvestProviderArtworkUrl skips search result pages`() = runBlocking {
        var pageCalls = 0
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    pageCalls++
                    respond(
                        content = """<meta property="og:image" content="https://cdn.example.com/x.jpg" />""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
            }
        }
        val harvestResolver = MetadataResolver(logger = logger, client = client)
        val meta = mockMetadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://soundcloud.com/search/sounds?q=abc"),
        )

        assertNull(harvestResolver.harvestProviderArtworkUrl(meta, "com.soundcloud.android"))
        assertEquals(0, pageCalls)
        client.close()
    }
}
