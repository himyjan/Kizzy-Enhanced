package com.himyjan.kizzy.data.get_current_data.media // Package for media metadata resolution unit tests

import android.content.ComponentCallbacks2 // Memory trim constants for Trimable verification
import android.graphics.Bitmap // Bitmap type for cover art metadata tests
import android.media.MediaMetadata // Android MediaMetadata container under test
import com.himyjan.kizzy.data.rpc.YouTubeChannelAvatarResolver // Collaborator resolving YouTube channel avatars
import com.himyjan.kizzy.data.rpc.YouTubeResolver // YouTube URL and metadata helper object
import com.himyjan.kizzy.domain.interfaces.Logger // Domain logger interface
import io.ktor.client.HttpClient // Ktor HTTP client injected into MetadataResolver
import io.ktor.client.engine.mock.MockEngine // Deterministic offline Ktor mock engine
import io.ktor.client.engine.mock.respond // Response builder for MockEngine handlers
import io.ktor.http.HttpHeaders // Standard HTTP header constants
import io.ktor.http.HttpStatusCode // HTTP status code constants
import io.ktor.http.headersOf // Header map builder for mock responses
import io.mockk.coEvery // Coroutine stubbing helper for MockK
import io.mockk.every // Non-suspending stubbing helper for MockK
import io.mockk.mockk // Mock instance factory for MockK
import io.mockk.mockkObject // Object mock helper for MockK
import io.mockk.unmockkAll // Global mock cleanup helper for MockK
import java.io.IOException // Simulated network failure exception
import java.util.concurrent.atomic.AtomicInteger // Thread-safe counter for concurrency and cache tests
import kotlinx.coroutines.CancellationException // Structured coroutine cancellation exception
import kotlinx.coroutines.async // Concurrent coroutine launcher for single-flight tests
import kotlinx.coroutines.awaitAll // Awaits all concurrent async results
import kotlinx.coroutines.delay // Artificial suspend delay to force overlapping lookups
import kotlinx.coroutines.runBlocking // Blocking bridge to assert suspending CancellationException cleanly
import kotlinx.coroutines.test.runTest // Coroutine test runner for suspending test bodies
import org.junit.After // JUnit teardown hook
import org.junit.Assert.assertEquals // JUnit equality assertion
import org.junit.Assert.assertFalse // JUnit false assertion
import org.junit.Assert.assertNotNull // JUnit non-null assertion
import org.junit.Assert.assertNull // JUnit null assertion
import org.junit.Assert.assertThrows // JUnit exception assertion
import org.junit.Assert.assertTrue // JUnit boolean truth assertion
import org.junit.Before // JUnit setup hook
import org.junit.Test // JUnit test annotation

class MetadataResolverTest { // Unit tests for MetadataResolver URL canonicalization, metadata helpers, caching, and error handling

    private lateinit var logger: Logger // Mocked logger instance initialized before each test
    private lateinit var defaultEngine: MockEngine // Default offline MockEngine returning HTTP 200
    private lateinit var httpClient: HttpClient // Ktor HttpClient backed by defaultEngine
    private lateinit var resolver: MetadataResolver // System under test instance
    private val extraClients = mutableListOf<HttpClient>() // Tracks per-test HttpClients for deterministic cleanup

    @Before
    fun setUp() { // Initialize clean mocks, default offline HTTP client, and resolver before each test
        logger = mockk(relaxed = true) // Relaxed logger avoids manual stubbing for debug and verbose logs
        defaultEngine = MockEngine { // Default 200 empty response keeps offline tests deterministic
            respond(
                content = "", // Empty HTML body for default offline responses
                status = HttpStatusCode.OK, // Standard HTTP 200 status
                headers = headersOf(HttpHeaders.ContentType, "text/html"), // HTML content type header
            )
        }
        httpClient = HttpClient(defaultEngine) // Create primary test HttpClient
        resolver = MetadataResolver(logger = logger, client = httpClient) // Instantiate MetadataResolver under test
    }

    @After
    fun tearDown() { // Release mocks, unregister resolver instance, and close all HTTP clients after each test
        unmockkAll() // Clear all MockK object and instance mocks so state never leaks between tests
        MetadataResolver.unregister(resolver) // Unregister test instance from companion trimAll tracking
        httpClient.close() // Close primary HttpClient and its underlying engine
        extraClients.forEach { it.close() } // Close every per-test HttpClient to avoid leaked engine threads
        extraClients.clear() // Clear tracked client list for next test
    }

    private fun trackClient(client: HttpClient): HttpClient = client.also { extraClients.add(it) } // Register custom HttpClient for tearDown closure

    private fun mockMetadata(
        entries: Map<String, String>, // Explicit string metadata key-value pairs
        numericKeys: Set<String> = emptySet(), // Numeric-like keys that should return null strings
        bitmaps: Map<String, Bitmap?> = emptyMap(), // Bitmap metadata entries keyed by MediaMetadata key
    ): MediaMetadata { // Build a deterministic MediaMetadata mock with null defaults for unset string keys
        val meta = mockk<MediaMetadata>(relaxed = true) // Relaxed MediaMetadata for safe default calls
        every { meta.getString(any()) } returns null // Ensure unset keys return null instead of dummy strings
        every { meta.keySet() } returns (entries.keys + numericKeys) // Expose only explicitly configured keys
        for ((key, value) in entries) {
            every { meta.getString(key) } returns value // Return configured string for known key
        }
        for (numKey in numericKeys) {
            every { meta.getString(numKey) } returns null // Simulate non-string/numeric keys returning null strings
        }
        for ((key, bmp) in bitmaps) {
            every { meta.getBitmap(key) } returns bmp // Return configured bitmap for key
        }
        return meta // Return configured mock MediaMetadata
    }

    @Test
    fun `getTrackUrl resolves all 40 MEDIA_HOSTS entries`() { // Verify every registered host in MEDIA_HOSTS resolves a non-null track URL
        val hostUrls = mapOf( // Sample URLs covering all 40 entries in MetadataResolver.MEDIA_HOSTS
            "music.apple.com" to "https://music.apple.com/us/album/a/123?i=456", // Apple Music album/track URL with item ID
            "itunes.apple.com" to "https://itunes.apple.com/us/album/a/123?i=456", // iTunes storefront track URL
            "open.spotify.com" to "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT", // Spotify web player track URL
            "play.spotify.com" to "https://play.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT", // Legacy Spotify play subdomain track URL
            "youtube.com" to "https://www.youtube.com/watch?v=dQw4w9WgXcQ", // Standard YouTube watch URL
            "youtu.be" to "https://youtu.be/dQw4w9WgXcQ", // Short YouTube share link
            "ymusicapp.com" to "https://ymusicapp.com/watch?v=dQw4w9WgXcQ", // YMusic wrapper URL
            "music.youtube.com" to "https://music.youtube.com/watch?v=dQw4w9WgXcQ", // YouTube Music watch URL
            "deezer.com" to "https://www.deezer.com/track/987654321", // Deezer track URL
            "soundcloud.com" to "https://soundcloud.com/creator/track-slug", // SoundCloud creator track URL
            "on.soundcloud.com" to "https://on.soundcloud.com/AbCdEf123", // SoundCloud short redirect URL
            "music.amazon.com" to "https://music.amazon.com/track/B09ABC1234", // Amazon Music US track URL
            "music.amazon.co.jp" to "https://music.amazon.co.jp/track/B09ABC1234", // Amazon Music JP track URL
            "amazon.com" to "https://amazon.com/dp/B09ABC1234", // Amazon product/media URL
            "tidal.com" to "https://tidal.com/track/555444333", // Tidal track URL
            "bandcamp.com" to "https://artist.bandcamp.com/track/song-slug", // Bandcamp artist subdomain track URL
            "qobuz.com" to "https://www.qobuz.com/us-en/album/title/12345", // Qobuz localized media URL
            "play.qobuz.com" to "https://play.qobuz.com/track/12345", // Qobuz web player track URL
            "nicovideo.jp" to "https://www.nicovideo.jp/watch/sm9", // Niconico watch page URL
            "sp.nicovideo.jp" to "https://sp.nicovideo.jp/watch/sm9", // Niconico mobile watch page URL
            "bilibili.com" to "https://www.bilibili.com/video/BV1xx411c7mD", // Bilibili desktop video URL
            "m.bilibili.com" to "https://m.bilibili.com/video/BV1xx411c7mD", // Bilibili mobile video URL
            "twitch.tv" to "https://www.twitch.tv/videos/123456789", // Twitch VOD URL
            "netflix.com" to "https://www.netflix.com/title/80057281", // Netflix title URL with non-reserved path segment
            "disneyplus.com" to "https://www.disneyplus.com/movies/sample-movie/123456789012", // Disney+ media URL avoiding NON_PROFILE_SECTION_SLUGS
            "music.163.com" to "https://music.163.com/song?id=123456", // NetEase Cloud Music song URL
            "y.qq.com" to "https://y.qq.com/n/ryqq/songDetail/001", // QQ Music song detail URL
            "streetvoice.com" to "https://streetvoice.com/creator/songs/123456/", // StreetVoice creator song URL
            "kkbox.com" to "https://www.kkbox.com/tw/tc/song/123456", // KKBOX song URL
            "music.line.me" to "https://music.line.me/launch?target=track&item=123", // LINE Music launch URL
            "music-tw.line.me" to "https://music-tw.line.me/launch?target=track&item=123", // LINE Music TW launch URL
            "joox.com" to "https://www.joox.com/hk/single/123456", // JOOX single URL
            "bugs.co.kr" to "https://music.bugs.co.kr/track/123456", // Bugs! track URL
            "melon.com" to "https://www.melon.com/song/detail.htm?songId=123456", // Melon song detail URL
            "genie.co.kr" to "https://www.genie.co.kr/detail/songInfo?xgnm=123456", // Genie song info URL
            "flo-music.co.kr" to "https://www.flo-music.co.kr/detail/track/123456", // FLO track detail URL
            "vibe.naver.com" to "https://vibe.naver.com/track/123456", // Naver VIBE track URL
            "archive.org" to "https://archive.org/details/sample_item", // Internet Archive item details URL
            "chzzk.naver.com" to "https://chzzk.naver.com/live/123456", // CHZZK live channel URL
            "sooplive.co.kr" to "https://play.sooplive.co.kr/bj_id/123456", // SOOP live stream URL
        )
        assertEquals(40, hostUrls.size) // Guard against accidentally dropping or duplicating any MEDIA_HOSTS entry
        for ((host, url) in hostUrls) { // Iterate all 40 host-to-URL mappings
            val resolved = resolver.getTrackUrl(mockMetadata(mapOf(MediaMetadata.METADATA_KEY_MEDIA_URI to url)), null) // Resolve track/media URL for host
            assertNotNull("Expected non-null track URL for $host", resolved) // Ensure every registered MEDIA_HOSTS entry resolves
        }
    }

    @Test
    fun `safe metadata reader ignores numeric keys without throwing`() { // Verify numeric keys do not throw or pollute text metadata
        val meta = mockMetadata(
            entries = mapOf(MediaMetadata.METADATA_KEY_TITLE to "Safe Track"), // Valid string title metadata entry
            numericKeys = setOf("100", "200"), // Numeric-like keys that should not cause string-cast failures
        )
        assertEquals("Safe Track", meta.getString(MediaMetadata.METADATA_KEY_TITLE)) // Confirm title entry remains intact
        assertNull(resolver.getPlaylistName(meta)) // Confirm numeric keys do not produce a playlist name
    }

    @Test
    fun `getCoverArt prefers album art over art and handles missing bitmaps`() { // Verify bitmap priority and null fallback behavior
        val albumBmp = mockk<Bitmap>() // Distinct mock bitmap for album art priority check
        val artBmp = mockk<Bitmap>() // Distinct mock bitmap for fallback art check
        val both = mockMetadata(
            entries = emptyMap(), // No string metadata needed for bitmap priority check
            bitmaps = mapOf(
                MediaMetadata.METADATA_KEY_ALBUM_ART to albumBmp, // Primary album art bitmap
                MediaMetadata.METADATA_KEY_ART to artBmp, // Secondary art bitmap
            ),
        )
        val fallbackOnly = mockMetadata(
            entries = emptyMap(), // No string metadata needed for fallback bitmap check
            bitmaps = mapOf(
                MediaMetadata.METADATA_KEY_ALBUM_ART to null, // Missing album art forces art fallback
                MediaMetadata.METADATA_KEY_ART to artBmp, // Secondary art bitmap used as fallback
            ),
        )
        assertEquals(albumBmp, resolver.getCoverArt(both)) // Album art takes precedence when present
        assertEquals(artBmp, resolver.getCoverArt(fallbackOnly)) // Falls back to art bitmap when album art is absent
    }

    @Test
    fun `getArtworkUri checks album art uri, art uri, and display icon uri in priority order`() { // Verify artwork URI key fallback order
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_ART_URI to "https://example.com/art.jpg", // Higher-priority art URI
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI to "https://example.com/icon.jpg", // Lower-priority icon URI
            ),
        )
        assertEquals("https://example.com/art.jpg", resolver.getArtworkUri(meta)) // Selects ART_URI over DISPLAY_ICON_URI
    }

    @Test
    fun `getCoverArtUrl resolves direct artwork uri, metadata url, and YouTube maxres thumbnail`() { // Verify direct cover URL and YouTube thumbnail resolution
        val directMeta = mockMetadata(
            entries = mapOf(MediaMetadata.METADATA_KEY_ALBUM_ART_URI to "https://i.scdn.co/image/ab67616d0000b273123456"), // Direct HTTPS cover URI
        )
        assertEquals(
            "https://i.scdn.co/image/ab67616d0000b273123456",
            resolver.getCoverArtUrl(directMeta, "com.spotify.music"), // Returns direct cover URI as-is
        )

        val ytMeta = mockMetadata(
            entries = mapOf(MediaMetadata.METADATA_KEY_MEDIA_ID to "dQw4w9WgXcQ"), // Valid 11-char YouTube video ID
        )
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
            resolver.getCoverArtUrl(ytMeta, "com.google.android.youtube"), // Synthesizes YouTube maxres thumbnail URL
        )
    }

    @Test
    fun `artist helpers split separators, deduplicate, format names, and read album artists`() { // Verify artist parsing, deduplication, formatting, and album artist fallback
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Artist A ft. Artist B & Artist A / Artist C", // Multi-artist string with duplicate
                MediaMetadata.METADATA_KEY_ALBUM_ARTIST to "Various Artists", // Explicit album artist credit
            ),
        )
        assertEquals(listOf("Artist A", "Artist B", "Artist C"), resolver.getAllArtists(meta)) // Splits separators and deduplicates
        assertEquals("Artist A", resolver.getPrimaryArtist(meta)) // First artist is primary artist
        assertEquals("Artist A, Artist B, Artist C", resolver.formatArtists(meta)) // Joins artists with comma-space
        assertEquals("Artist A, Ar", resolver.formatArtists(meta, maxLength = 12)) // Enforces maxLength=12 truncation ("Artist A, Artist B, Artist C".take(12))
        assertEquals("Various Artists", resolver.getAlbumArtists(meta)) // Prefers explicit album artist when present

        val fallbackAlbumArtist = mockMetadata(
            entries = mapOf(MediaMetadata.METADATA_KEY_AUTHOR to "Solo Creator"), // Author fallback when album artist is absent
        )
        assertEquals("Solo Creator", resolver.getAlbumArtists(fallbackAlbumArtist)) // Falls back to artist/author credit
    }

    @Test
    fun `getPlaylistName reads custom playlist keys and ignores http URLs`() { // Verify playlist name extraction and URL filtering
        val customKeyMeta = mockMetadata(entries = mapOf("playlist_title" to "Late Night Synth")) // Custom playlist title metadata
        assertEquals("Late Night Synth", resolver.getPlaylistName(customKeyMeta)) // Extracts custom playlist name

        val urlOnlyMeta = mockMetadata(entries = mapOf("playlist_name" to "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M")) // URL mistakenly placed in playlist_name
        assertNull(resolver.getPlaylistName(urlOnlyMeta)) // Rejects URLs in playlist name field
    }

    @Test
    fun `getAudioChannels normalizes explicit channel tags and falls back to album tag`() { // Verify channel normalization and album keyword extraction
        assertEquals("5.1 Surround", resolver.getAudioChannels(mockMetadata(mapOf("audio_channels" to "5.1ch")))) // Normalizes 5.1ch
        assertEquals("Dolby Atmos", resolver.getAudioChannels(mockMetadata(mapOf("audio_format" to "atmos")))) // Normalizes atmos
        assertEquals("Stereo", resolver.getAudioChannels(mockMetadata(mapOf(MediaMetadata.METADATA_KEY_ALBUM to "Remaster [Stereo]")))) // Parses channel token from album
    }

    @Test
    fun `getMediaUrl canonicalizes Spotify, Apple Music, Deezer, Tidal, Bilibili, and NicoNico URLs`() { // Verify URL canonicalization across major music/video platforms
        assertEquals(
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            resolver.getMediaUrl(
                mockMetadata(mapOf("android.media.metadata.MEDIA_URI" to "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=xyz")), // Spotify track URL with query params
                "com.spotify.music",
            ),
        )
        assertEquals(
            "https://open.spotify.com/track/3n3Ppam7vgaVa1iaRUc9Lp",
            resolver.getMediaUrl(
                mockMetadata(mapOf("android.media.metadata.MEDIA_ID" to "spotify:track:3n3Ppam7vgaVa1iaRUc9Lp")), // Spotify track URI scheme
                "com.spotify.music",
            ),
        )
        assertEquals(
            "https://music.apple.com/tw/album/song-name/123456?i=789012",
            resolver.getMediaUrl(
                mockMetadata(mapOf("android.media.metadata.SOURCE_URL" to "https://music.apple.com/tw/album/song-name/123456?i=789012")), // Apple Music track with ?i= parameter
                "com.apple.android.music",
            ),
        )
        assertEquals(
            "https://www.deezer.com/track/987654321",
            resolver.getMediaUrl(
                mockMetadata(mapOf("android.media.metadata.SOURCE_URL" to "https://www.deezer.com/track/987654321")), // Deezer track URL
                "deezer.android.app",
            ),
        )
        assertEquals(
            "https://tidal.com/track/555444333",
            resolver.getMediaUrl(
                mockMetadata(mapOf("android.media.metadata.SOURCE_URL" to "https://listen.tidal.com/track/555444333")), // Tidal listen URL
                "com.aspiro.tidal",
            ),
        )
        assertEquals(
            "https://www.bilibili.com/video/BV1xx411c7mD",
            resolver.getMediaUrl(
                mockMetadata(mapOf("android.media.metadata.SOURCE_URL" to "https://m.bilibili.com/video/BV1xx411c7mD")), // Mobile Bilibili video URL
                "tv.danmaku.bili",
            ),
        )
        assertEquals(
            "https://www.nicovideo.jp/watch/sm9",
            resolver.getMediaUrl(
                mockMetadata(mapOf("android.media.metadata.SOURCE_URL" to "https://sp.nicovideo.jp/watch/sm9")), // Mobile Niconico watch URL
                "jp.nicovideo.niconico",
            ),
        )
    }

    @Test
    fun `getAlbumUrl and getPlaylistUrl extract canonical URLs and raw IDs`() { // Verify album and playlist URL resolution from URLs and raw IDs
        assertEquals(
            "https://open.spotify.com/album/1A2B3C4D5E6F",
            resolver.getAlbumUrl(mockMetadata(mapOf("spotify_album_url" to "https://open.spotify.com/album/1A2B3C4D5E6F?si=1")), "com.spotify.music"), // Strips query params from Spotify album URL
        )
        assertEquals(
            "https://music.youtube.com/browse/MPREb_testAlbum1",
            resolver.getAlbumUrl(mockMetadata(mapOf("android.media.metadata.MEDIA_ID" to "MPREb_testAlbum1")), "com.google.android.apps.youtube.music"), // Converts raw MPREb browse ID to YTM browse URL
        )
        assertEquals(
            "https://music.youtube.com/playlist?list=PL1234567890ABCD",
            resolver.getPlaylistUrl(mockMetadata(mapOf("android.media.metadata.MEDIA_ID" to "VLPL1234567890ABCD")), "com.google.android.apps.youtube.music"), // Converts raw VLPL ID to playlist URL
        )
        assertEquals(
            "https://soundcloud.com/artist-name/sets/my-set",
            resolver.getPlaylistUrl(
                mockMetadata(mapOf("android.media.metadata.SOURCE_URL" to "https://soundcloud.com/artist-name/track-title?in=artist-name/sets/my-set")), // Extracts set URL from ?in= query parameter
                "com.soundcloud.android",
            ),
        )
    }

    @Test
    fun `getArtistUrl extracts creator and artist URLs across services`() = runTest { // Verify artist profile URL extraction across services
        assertEquals(
            "https://soundcloud.com/creator-slug",
            resolver.getArtistUrl(
                mockMetadata(
                    mapOf(
                        MediaMetadata.METADATA_KEY_ARTIST to "Creator Name", // Artist name required for getArtistUrl
                        "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/creator-slug/track-slug", // SoundCloud track URL
                    ),
                ),
                "com.soundcloud.android",
            ),
        )
        assertEquals(
            "https://streetvoice.com/sv_artist",
            resolver.getArtistUrl(
                mockMetadata(
                    mapOf(
                        MediaMetadata.METADATA_KEY_ARTIST to "SV Artist", // Artist name required for getArtistUrl
                        "android.media.metadata.SOURCE_URL" to "https://streetvoice.com/sv_artist/songs/12345/", // StreetVoice song URL
                    ),
                ),
                "com.streetvoice",
            ),
        )
    }

    @Test
    fun `concurrent SoundCloud track lookups coalesce into a single HTTP request`() = runTest { // Verify single-flight deduplication for concurrent lookups
        val requestCount = AtomicInteger(0) // Count underlying search requests to verify single-flight coalescing
        val engine = MockEngine {
            requestCount.incrementAndGet() // Increment on every real HTTP request executed
            delay(50) // Hold coroutine open briefly so concurrent callers join in-flight lookup
            respond(
                content = """<a href="https://soundcloud.com/solo-artist/unique-track">Track</a>""", // HTML response containing canonical track link
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/html"),
            )
        }
        val customResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(engine))) // Resolver backed by tracked mock client
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Unique Track", // Track title for search query
                MediaMetadata.METADATA_KEY_ARTIST to "Solo Artist", // Artist name for search query
            ),
        )

        val results = (1..4).map {
            async { customResolver.getDirectMediaUrl(meta, "com.soundcloud.android") } // Launch 4 concurrent lookups for same metadata
        }.awaitAll()

        assertTrue(results.all { it == "https://soundcloud.com/solo-artist/unique-track" }) // Every caller receives resolved URL
        assertEquals(1, requestCount.get()) // Only one HTTP request went over the wire
    }

    @Test
    fun `onTrimMemory preserves fresh entries on moderate trim and clears all on UI hidden`() = runTest { // Verify cache retention vs full wipe across trim levels
        val fetchCount = AtomicInteger(0) // Count avatar HTML requests across trim levels
        val engine = MockEngine {
            fetchCount.incrementAndGet() // Increment per network fetch
            respond(
                content = """<img src="https://akstatic.streetvoice.com/profile_images/avatar_1.jpg" />""", // Sample StreetVoice avatar HTML
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/html"),
            )
        }
        val customResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(engine))) // Resolver with tracked mock client
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "SV Creator", // Artist metadata
                "android.media.metadata.SOURCE_URL" to "https://streetvoice.com/sv_creator/songs/99/", // StreetVoice song URL
            ),
        )

        val first = customResolver.getStreetVoiceChannelAvatarUrl(meta, "com.streetvoice") // Initial fetch populates cache
        assertEquals("https://akstatic.streetvoice.com/profile_images/avatar_1.jpg", first) // Confirm initial avatar URL
        assertEquals(1, fetchCount.get()) // One fetch occurred

        @Suppress("DEPRECATION")
        customResolver.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) // Moderate level keeps non-expired cache entries
        val cached = customResolver.getStreetVoiceChannelAvatarUrl(meta, "com.streetvoice") // Re-read from cache
        assertEquals("https://akstatic.streetvoice.com/profile_images/avatar_1.jpg", cached) // Confirm cached value returned
        assertEquals(1, fetchCount.get()) // No extra network call needed

        @Suppress("DEPRECATION")
        customResolver.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) // UI hidden clears all caches unconditionally
        val afterClear = customResolver.getStreetVoiceChannelAvatarUrl(meta, "com.streetvoice") // Re-fetch after cache wipe
        assertEquals("https://akstatic.streetvoice.com/profile_images/avatar_1.jpg", afterClear) // Confirm re-fetched avatar URL
        assertEquals(2, fetchCount.get()) // Second fetch confirms cache was cleared
    }

    @Test
    fun `getChannelAvatarUrl delegates to YouTubeChannelAvatarResolver without leaking mocks`() = runTest { // Verify YouTube avatar delegation and exact constructor fields
        mockkObject(YouTubeResolver) // Mock YouTubeResolver object for deterministic test; cleaned up in tearDown
        every { YouTubeResolver.isValidVideoId("abc123XYZ00") } returns true // Stub valid video ID check
        every { YouTubeResolver.extractVideoId("https://youtu.be/abc123XYZ00") } returns "abc123XYZ00" // Stub video ID extraction
        coEvery { YouTubeResolver.lookup("https://youtu.be/abc123XYZ00") } returns YouTubeResolver.Video(
            watchUrl = "https://youtu.be/abc123XYZ00", // Stubbed watch URL
            channelUrl = "https://www.youtube.com/channel/UC1234567890123456789012", // Stubbed channel URL
            title = "Test Video", // Stubbed video title
            thumbnailUrl = "https://i.ytimg.com/vi/abc123XYZ00/maxresdefault.jpg", // Required thumbnail URL
        )

        val avatarResolver = mockk<YouTubeChannelAvatarResolver>() // Mocked avatar resolver dependency
        coEvery {
            avatarResolver.resolveAvatarUrl(
                videoId = "abc123XYZ00", // Expected video ID passed to resolver
                fallbackChannelUrl = "https://www.youtube.com/channel/UC1234567890123456789012", // Expected fallback channel URL
            )
        } returns "https://yt3.ggpht.com/avatar_resolved=s176" // Stubbed resolved avatar URL

        val meta = mockMetadata(entries = mapOf(MediaMetadata.METADATA_KEY_MEDIA_ID to "abc123XYZ00")) // Metadata containing video ID
        val url = resolver.getChannelAvatarUrl(meta, "com.google.android.youtube", avatarResolver = avatarResolver) // Resolve YouTube avatar
        assertEquals("https://yt3.ggpht.com/avatar_resolved=s176", url) // Confirm resolved avatar URL matches stub
    }

    @Test
    fun `network errors degrade safely and CancellationException is rethrown`() = runTest { // Verify IOException fallback and CancellationException propagation
        val failingEngine = MockEngine { throw IOException("Simulated network failure") } // Simulate network I/O failure
        val failingResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(failingEngine))) // Resolver using failing client
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Offline Song", // Title for fallback URL synthesis
                MediaMetadata.METADATA_KEY_ARTIST to "Offline Artist", // Artist for fallback URL synthesis
            ),
        )
        assertEquals(
            "https://soundcloud.com/offline-artist/offline-song",
            failingResolver.getDirectMediaUrl(meta, "com.soundcloud.android"), // Falls back cleanly when search fails with IOException
        )

        val cancellingEngine = MockEngine { throw CancellationException("Coroutine cancelled") } // Simulate structured cancellation
        val cancellingResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(cancellingEngine))) // Resolver using cancelling client
        assertThrows(CancellationException::class.java) {
            runBlocking { // Run suspending lookup outside nested runTest scope so CancellationException propagates directly
                cancellingResolver.getStreetVoiceChannelAvatarUrl(
                    mockMetadata(
                        mapOf(
                            MediaMetadata.METADATA_KEY_ARTIST to "Cancel Artist", // Artist metadata
                            "android.media.metadata.SOURCE_URL" to "https://streetvoice.com/cancel_artist/songs/1/", // StreetVoice song URL
                        ),
                    ),
                    "com.streetvoice",
                )
            }
        }
    }

    @Test
    fun `lookupSoundCloudArtworkUrl extracts artwork from HTML og image fallback`() = runTest { // Verify og:image fallback extraction for SoundCloud artwork
        val engine = MockEngine {
            respond(
                content = """<meta property="og:image" content="https://i1.sndcdn.com/artworks-000123456-t500x500.jpg" />""", // HTML containing og:image artwork
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/html"),
            )
        }
        val scResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(engine))) // Resolver with mock SoundCloud HTML response
        val meta = mockMetadata(
            entries = mapOf(
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/artist-x/song-y", // SoundCloud track URL
            ),
        )
        val artwork = scResolver.lookupSoundCloudArtworkUrl(meta, "com.soundcloud.android") // Resolve artwork URL
        assertNotNull(artwork) // Confirm non-null artwork URL
        assertEquals("https://i1.sndcdn.com/artworks-000123456-t500x500.jpg", artwork) // Confirm exact artwork URL extracted
    }

    @Test
    fun `getCoverArtUrl synthesizes YouTube maxres thumbnail for browser session with video ID`() { // Verify Edge/browser sessions resolve YouTube thumbnail from video ID
        val browserYtMeta = mockMetadata(
            entries = mapOf(MediaMetadata.METADATA_KEY_MEDIA_ID to "dQw4w9WgXcQ"), // Valid 11-char YouTube video ID in browser metadata
        )
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
            resolver.getCoverArtUrl(browserYtMeta, "com.microsoft.emmx"), // Synthesize maxres thumbnail URL for Edge
        )
    }

    @Test
    fun `browser session resolves direct media URL and 40-host query parameters`() {
        val edgeWatchMeta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "aLIEz",
                MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION to "Watching on https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s",
            ),
        )
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            resolver.getMediaUrl(edgeWatchMeta, "com.microsoft.emmx"),
        )

        val queryHostMeta = mockMetadata(
            entries = mapOf(
                "android.media.metadata.SOURCE_URL" to "https://www.twitch.tv/videos/123456789?filter=archives",
            ),
        )
        assertEquals(
            "https://twitch.tv/videos/123456789?filter=archives",
            resolver.getMediaUrl(queryHostMeta, "com.microsoft.emmx"),
        )
    }

    @Test
    fun `getChannelIconUrl delegates browser SoundCloud URL to channel avatar lookup`() = runTest {
        val engine = MockEngine { request ->
            val url = request.url.toString()
            when {
                url.contains("soundcloud.com/test-creator", ignoreCase = true) -> respond(
                    content = """<img class="profile-avatar" src="https://i1.sndcdn.com/avatars-000999888-t500x500.jpg" />""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/html"),
                )
                else -> respond(content = "", status = HttpStatusCode.NotFound)
            }
        }
        val browserResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(engine)))
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Test Creator",
            ),
        )
        val iconUrl = browserResolver.getChannelIconUrl(
            metadata = meta,
            packageName = "com.microsoft.emmx",
            extraValues = listOf("https://soundcloud.com/test-creator/sample-track"),
        )
        assertEquals("https://i1.sndcdn.com/avatars-000999888-t500x500.jpg", iconUrl)
    }

    @Test
    fun `getArtistUrl prefers artist channel direct link over video uploader`() = runTest { // YT Music uploads by topic channels must not hijack the artist link
        mockkObject(YouTubeResolver) // Stub the artist-channel lookup; cleaned up in tearDown
        coEvery { YouTubeResolver.lookupArtistChannel("陳嫺靜", any()) } returns YouTubeResolver.ArtistChannel(
            channelUrl = "https://www.youtube.com/channel/UCGs1i0pUKljEuh6tPwILpgw", // Canonical artist channel direct link
            avatarUrl = "https://yt3.ggpht.com/ytc/AIdro_nEckrooowAVE0IPtHv0FOvs1xy19HS_1PeN-2CVs82Ww=s176-c-k-c0x00ffffff-no-rj",
            name = "陳嫺靜",
        )
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "陳嫺靜", // Credited artist differs from the uploader
                "android.media.metadata.SOURCE_URL" to "https://music.youtube.com/watch?v=ciqJRi2qTKU",
            ),
        )
        assertEquals(
            "https://www.youtube.com/channel/UCGs1i0pUKljEuh6tPwILpgw",
            resolver.getArtistUrl(meta, "app.morphe.android.apps.youtube.music"), // Must be the artist channel, not @music9453songyinyue
        )
    }

    @Test
    fun `getChannelAvatarUrl uses artist channel avatar instead of uploader avatar`() = runTest { // Small channel icon must represent the artist
        mockkObject(YouTubeResolver)
        coEvery { YouTubeResolver.lookupArtistChannel("陳嫺靜", any()) } returns YouTubeResolver.ArtistChannel(
            channelUrl = "https://www.youtube.com/channel/UCGs1i0pUKljEuh6tPwILpgw",
            avatarUrl = "https://yt3.ggpht.com/ytc/AIdro_nEckrooowAVE0IPtHv0FOvs1xy19HS_1PeN-2CVs82Ww=s176-c-k-c0x00ffffff-no-rj",
            name = "陳嫺靜",
        )
        val avatarResolver = mockk<YouTubeChannelAvatarResolver>(relaxed = true) // Must not be used for the uploader avatar
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "陳嫺靜",
                MediaMetadata.METADATA_KEY_MEDIA_ID to "ciqJRi2qTKU",
            ),
        )
        assertEquals(
            "https://yt3.ggpht.com/ytc/AIdro_nEckrooowAVE0IPtHv0FOvs1xy19HS_1PeN-2CVs82Ww=s176-c-k-c0x00ffffff-no-rj",
            resolver.getChannelAvatarUrl(
                meta,
                "app.morphe.android.apps.youtube.music",
                avatarResolver = avatarResolver,
            ),
        )
    }

    @Test
    fun `getChannelAvatarUrl retries cleaned artist name for decorated credits`() = runTest {
        // Regression: a decorated credit like "-sumica-澄花" (leading dash) must still resolve the
        // artist's own channel through a cleaned candidate ("澄花") instead of falling through to
        // a generic host-wide icon. The exact credit is tried first, then progressively cleaner.
        mockkObject(YouTubeResolver)
        coEvery { YouTubeResolver.lookupArtistChannel(any(), any()) } returns null
        val avatar = "https://yt3.ggpht.com/ytc/sumica-avatar=s176"
        coEvery { YouTubeResolver.lookupArtistChannel("澄花", any()) } returns YouTubeResolver.ArtistChannel(
            channelUrl = "https://www.youtube.com/channel/UCsumica123456789012345",
            avatarUrl = avatar,
            name = "澄花",
        )
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "-sumica-澄花",
                MediaMetadata.METADATA_KEY_MEDIA_ID to "ciqJRi2qTKU",
            ),
        )
        assertEquals(
            avatar,
            resolver.getChannelAvatarUrl(
                meta,
                "app.morphe.android.apps.youtube.music",
                avatarResolver = mockk(relaxed = true),
            ),
        )
    }

    @Test
    fun `channel avatar resolves from metadata video id when video lookup fails`() = runTest {
        // Regression: a transient oEmbed/non-2xx failure in YouTubeResolver.lookupById is
        // negative-cached for 2 minutes. getChannelAvatarUrl must not depend on that Video
        // lookup: when MediaMetadata already carries a valid video ID, the channel avatar
        // lookup can proceed directly, so the small image slot is not empty for the whole
        // cache window (which is what made Morphe's channel icon appear only minutes later).
        mockkObject(YouTubeResolver)
        coEvery { YouTubeResolver.lookupArtistChannel(any(), any()) } returns null
        coEvery { YouTubeResolver.lookup(any()) } returns null // oEmbed video lookup failed
        coEvery { YouTubeResolver.lookupByTitle(any(), any(), any()) } returns null
        every { YouTubeResolver.isValidVideoId("jSZRKgRmF1A") } returns true

        val avatar = "https://yt3.ggpht.com/billboardca-avatar=s0"
        val avatarResolver = mockk<YouTubeChannelAvatarResolver>(relaxed = true)
        coEvery { avatarResolver.resolveAvatarUrl("jSZRKgRmF1A", null) } returns avatar

        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Faouzia Performs “UNETHICAL” Live at Billboard Canada Women in Music 2026",
                MediaMetadata.METADATA_KEY_ARTIST to "Billboard Canada",
                MediaMetadata.METADATA_KEY_MEDIA_ID to "jSZRKgRmF1A",
            ),
        )

        assertEquals(
            avatar,
            resolver.getChannelAvatarUrl(
                meta,
                "app.morphe.android.youtube",
                avatarResolver = avatarResolver,
            ),
        )
    }

    @Test
    fun `YouTube channel icon never uses generic Music preview artwork`() = runTest {
        // Regression: a failed channel lookup on Morphe/YouTube used to fall back to the YouTube
        // Music homepage og:image (youtube_music_preview.png) and stamp the service root as
        // small_url. Generic product artwork is not a channel avatar and must never be returned.
        mockkObject(YouTubeResolver)
        coEvery { YouTubeResolver.lookupArtistChannel(any(), any()) } returns null
        coEvery { YouTubeResolver.lookup(any()) } returns null
        coEvery { YouTubeResolver.lookupByTitle(any(), any(), any()) } returns null
        coEvery { YouTubeResolver.lookupChannelAvatarByChannelUrl(any()) } returns null

        val preview = "https://music.youtube.com/img/youtube_music_preview.png"
        val engine = MockEngine {
            respond(
                content = """<meta property="og:image" content="$preview" />""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/html"),
            )
        }
        val client = HttpClient(engine)
        val testResolver = MetadataResolver(logger = logger, client = client)
        MetadataResolver.register(testResolver)

        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "【#歌枠】昼下りの弾き語り",
                MediaMetadata.METADATA_KEY_ARTIST to "-sumica-澄花",
                "android.media.metadata.MEDIA_URI" to "https://music.youtube.com/watch?v=ciqJRi2qTKU",
            ),
        )
        val icon = testResolver.getChannelIconUrl(meta, "app.morphe.android.apps.youtube.music")
        // Best practice: omit the small image rather than force generic product artwork or a
        // service favicon (which would also stamp https://music.youtube.com/ as small_url).
        assertNull("Generic YouTube Music preview must not be used as a channel icon: $icon", icon)

        MetadataResolver.unregister(testResolver)
        client.close()
    }

    @Test
    fun `CancellationException from artist channel lookup is rethrown`() { // Structured cancellation must never be swallowed
        mockkObject(YouTubeResolver)
        coEvery { YouTubeResolver.lookupArtistChannel("Cancel Artist", any()) } throws CancellationException("cancelled")
        val meta = mockMetadata(entries = mapOf(MediaMetadata.METADATA_KEY_ARTIST to "Cancel Artist"))
        assertThrows(CancellationException::class.java) {
            runBlocking { // Run suspending lookup outside nested runTest so CancellationException propagates directly
                resolver.getArtistUrl(meta, "app.morphe.android.apps.youtube.music")
            }
        }
    }

    @Test
    fun `all 40 media hosts resolve populated direct click links`() = runTest { // Every host must set details/state/large/small/album links
        val hostUrls = listOf(
            "https://music.apple.com/us/album/a/123?i=456",
            "https://itunes.apple.com/us/album/a/123?i=456",
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://play.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://ymusicapp.com/watch?v=dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.deezer.com/track/987654321",
            "https://soundcloud.com/creator/track-slug",
            "https://on.soundcloud.com/AbCdEf123",
            "https://music.amazon.com/track/B09ABC1234",
            "https://music.amazon.co.jp/track/B09ABC1234",
            "https://amazon.com/dp/B09ABC1234",
            "https://tidal.com/browse/track/987654",
            "https://artist.bandcamp.com/track/song-slug",
            "https://qobuz.com/us-en/track/sample-track/12345",
            "https://play.qobuz.com/us-en/track/sample-track/12345",
            "https://www.nicovideo.jp/watch/sm9",
            "https://sp.nicovideo.jp/watch/sm9",
            "https://www.bilibili.com/video/BV1xx411c7mD",
            "https://m.bilibili.com/video/BV1xx411c7mD",
            "https://www.twitch.tv/videos/123456789",
            "https://www.netflix.com/title/80057281",
            "https://www.disneyplus.com/movies/sample-movie/123456789012",
            "https://music.163.com/song?id=123456",
            "https://y.qq.com/n/ryqq/songDetail/001",
            "https://streetvoice.com/creator/songs/123456/",
            "https://www.kkbox.com/tw/tc/song/123456",
            "https://music.line.me/launch?target=track&item=123",
            "https://music-tw.line.me/launch?target=track&item=123",
            "https://www.joox.com/hk/single/123456",
            "https://music.bugs.co.kr/track/123456",
            "https://www.melon.com/song/detail.htm?songId=123456",
            "https://www.genie.co.kr/detail/songInfo?xgnm=123456",
            "https://www.flo-music.co.kr/detail/track/123456",
            "https://vibe.naver.com/track/123456",
            "https://archive.org/details/sample_item",
            "https://chzzk.naver.com/live/123456",
            "https://play.sooplive.co.kr/bj_id/123456",
        )
        assertEquals(40, hostUrls.size) // Guard against dropping/duplicating a host
        for (url in hostUrls) {
            val meta = mockMetadata(
                entries = mapOf(
                    MediaMetadata.METADATA_KEY_MEDIA_URI to url,
                    MediaMetadata.METADATA_KEY_ARTIST to "Test Artist",
                ),
            )
            // Avoid the YouTube artist-channel lookup hitting the network: hosts without a
            // dedicated artist URL are exactly the case the track-URL fallback covers.
            val artistUrl = if (url.contains("youtu", ignoreCase = true)) {
                null
            } else {
                resolver.getArtistUrl(meta, null)
            }
            val links = MediaClickLinks.resolve(
                mediaUrl = resolver.getTrackUrl(meta, null),
                artistUrl = artistUrl,
                albumUrl = resolver.getAlbumUrl(meta, null),
                playlistUrl = resolver.getPlaylistUrl(meta, null),
                channelAvatarUrl = "https://yt3.ggpht.com/channel-avatar=s176",
                showPlaybackIcon = false,
            )
            for ((slot, value) in listOf(
                "details" to links.detailsUrl,
                "state" to links.stateUrl,
                "large" to links.largeUrl,
                "small" to links.smallUrl,
                "album" to links.albumUrl,
            )) {
                assertNotNull("Expected $slot click link for $url", value)
                assertTrue("Expected $slot click link to be direct for $url, got $value", MediaClickLinks.isDirectLink(value))
                assertFalse("Expected no search link for $slot on $url, got $value", value!!.lowercase().contains("search_query="))
            }
        }
    }

    @Test
    fun `click link resolver rejects search URLs and falls back to direct media URL`() {
        val searchUrl = "https://www.youtube.com/results?search_query=test"
        assertFalse(MediaClickLinks.isDirectLink(searchUrl))
        val links = MediaClickLinks.resolve(
            mediaUrl = "https://open.spotify.com/track/abc",
            artistUrl = searchUrl,
            albumUrl = searchUrl,
            playlistUrl = null,
            channelAvatarUrl = "https://yt3.ggpht.com/channel-avatar=s176",
        )
        assertEquals("https://open.spotify.com/track/abc", links.stateUrl)
        assertEquals("https://open.spotify.com/track/abc", links.albumUrl)
        assertEquals("https://open.spotify.com/track/abc", links.largeUrl)
        assertEquals("https://open.spotify.com/track/abc", links.smallUrl)
    }

    @Test
    fun `click link resolver uses direct service URL when track and artist are unresolved`() {
        // Artwork-only session: no track/artist URL, so the host's own channel URL is the
        // click target. Never a search URL.
        val links = MediaClickLinks.resolve(
            mediaUrl = null,
            artistUrl = null,
            albumUrl = null,
            playlistUrl = null,
            channelAvatarUrl = "https://akstatic.streetvoice.com/profile_images/goodband/avatar.jpg",
            serviceUrl = "https://streetvoice.com/",
        )
        // Details is the song-title line: it must open the track itself, so it stays null
        // when no track URL exists instead of opening the service homepage.
        assertNull(links.detailsUrl)
        assertEquals("https://streetvoice.com/", links.stateUrl)
        assertEquals("https://streetvoice.com/", links.largeUrl)
        assertEquals("https://streetvoice.com/", links.albumUrl)
        assertEquals("https://streetvoice.com/", links.smallUrl)
        for (value in listOf(links.stateUrl, links.largeUrl, links.albumUrl, links.smallUrl)) {
            assertTrue(MediaClickLinks.isDirectLink(value))
            assertFalse(value!!.lowercase().contains("search"))
        }
    }

    @Test
    fun `all 40 media hosts resolve a non-null direct channel icon`() = runTest { // Channel icon must never be empty for supported hosts
        mockkObject(YouTubeResolver) // Prevent YouTube network calls; unstubbed helpers delegate to originals
        coEvery { YouTubeResolver.lookupArtistChannel(any(), any()) } returns null
        coEvery { YouTubeResolver.lookup(any()) } returns null
        coEvery { YouTubeResolver.lookupByTitle(any(), any(), any()) } returns null
        coEvery { YouTubeResolver.lookupChannelAvatarByChannelUrl(any()) } returns null

        val hostUrls = listOf(
            "https://music.apple.com/us/album/a/123?i=456",
            "https://itunes.apple.com/us/album/a/123?i=456",
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://play.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://ymusicapp.com/watch?v=dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.deezer.com/track/987654321",
            "https://soundcloud.com/creator/track-slug",
            "https://on.soundcloud.com/AbCdEf123",
            "https://music.amazon.com/track/B09ABC1234",
            "https://music.amazon.co.jp/track/B09ABC1234",
            "https://amazon.com/dp/B09ABC1234",
            "https://tidal.com/browse/track/987654",
            "https://artist.bandcamp.com/track/song-slug",
            "https://qobuz.com/us-en/track/sample-track/12345",
            "https://play.qobuz.com/us-en/track/sample-track/12345",
            "https://www.nicovideo.jp/watch/sm9",
            "https://sp.nicovideo.jp/watch/sm9",
            "https://www.bilibili.com/video/BV1xx411c7mD",
            "https://m.bilibili.com/video/BV1xx411c7mD",
            "https://www.twitch.tv/videos/123456789",
            "https://www.netflix.com/title/80057281",
            "https://www.disneyplus.com/movies/sample-movie/123456789012",
            "https://music.163.com/song?id=123456",
            "https://y.qq.com/n/ryqq/songDetail/001",
            "https://streetvoice.com/creator/songs/123456/",
            "https://www.kkbox.com/tw/tc/song/123456",
            "https://music.line.me/launch?target=track&item=123",
            "https://music-tw.line.me/launch?target=track&item=123",
            "https://www.joox.com/hk/single/123456",
            "https://music.bugs.co.kr/track/123456",
            "https://www.melon.com/song/detail.htm?songId=123456",
            "https://www.genie.co.kr/detail/songInfo?xgnm=123456",
            "https://www.flo-music.co.kr/detail/track/123456",
            "https://vibe.naver.com/track/123456",
            "https://archive.org/details/sample_item",
            "https://chzzk.naver.com/live/123456",
            "https://play.sooplive.co.kr/bj_id/123456",
        )
        assertEquals(40, hostUrls.size)
        for (url in hostUrls) {
            val meta = mockMetadata(
                entries = mapOf(
                    MediaMetadata.METADATA_KEY_TITLE to "Test Track",
                    MediaMetadata.METADATA_KEY_ARTIST to "Test Artist",
                    MediaMetadata.METADATA_KEY_MEDIA_URI to url,
                ),
            )
            val icon = resolver.getChannelIconUrl(meta, packageName = null)
            assertNotNull("Expected a channel icon for $url", icon)
            assertTrue("Expected an https channel icon for $url, got $icon", icon!!.startsWith("https://"))
            assertFalse(
                "Expected a non-search channel icon for $url, got $icon",
                icon.lowercase().contains("search_query="),
            )
        }
    }

    @Test
    fun `all 40 media hosts use the track URL for the details click link`() {
        val hostTrackUrls = listOf(
            "https://music.apple.com/us/album/a/123?i=456",
            "https://itunes.apple.com/us/album/a/123?i=456",
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://play.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://www.deezer.com/track/987654321",
            "https://soundcloud.com/creator/track-slug",
            "https://on.soundcloud.com/AbCdEf123",
            "https://music.amazon.com/track/B09ABC1234",
            "https://music.amazon.co.jp/track/B09ABC1234",
            "https://music.amazon.com/track/B09ABC1234",
            "https://tidal.com/browse/track/987654",
            "https://artist.bandcamp.com/track/song-slug",
            "https://qobuz.com/us-en/track/sample-track/12345",
            "https://play.qobuz.com/us-en/track/sample-track/12345",
            "https://www.nicovideo.jp/watch/sm9",
            "https://www.nicovideo.jp/watch/sm9",
            "https://www.bilibili.com/video/BV1xx411c7mD",
            "https://www.bilibili.com/video/BV1xx411c7mD",
            "https://www.twitch.tv/videos/123456789",
            "https://www.netflix.com/title/80057281",
            "https://www.disneyplus.com/movies/sample-movie/123456789012",
            "https://music.163.com/song?id=123456",
            "https://y.qq.com/n/ryqq/songDetail/001",
            "https://streetvoice.com/creator/songs/123456/",
            "https://www.kkbox.com/tw/tc/song/123456",
            "https://music.line.me/launch?target=track&item=123",
            "https://music-tw.line.me/launch?target=track&item=123",
            "https://www.joox.com/hk/single/123456",
            "https://music.bugs.co.kr/track/123456",
            "https://www.melon.com/song/detail.htm?songId=123456",
            "https://www.genie.co.kr/detail/songInfo?xgnm=123456",
            "https://www.flo-music.co.kr/detail/track/123456",
            "https://vibe.naver.com/track/123456",
            "https://archive.org/details/sample_item",
            "https://chzzk.naver.com/live/123456",
            "https://play.sooplive.co.kr/bj_id/123456",
        )
        assertEquals(40, hostTrackUrls.size)
        for (url in hostTrackUrls) {
            val meta = mockMetadata(
                entries = mapOf(
                    MediaMetadata.METADATA_KEY_TITLE to "Test Track",
                    MediaMetadata.METADATA_KEY_ARTIST to "Test Artist",
                    MediaMetadata.METADATA_KEY_MEDIA_URI to url,
                ),
            )
            val trackUrl = resolver.getTrackUrl(meta, packageName = null)
            assertNotNull("Expected a track URL for $url", trackUrl)
            val links = MediaClickLinks.resolve(
                mediaUrl = trackUrl,
                artistUrl = null,
                albumUrl = null,
                playlistUrl = null,
                serviceUrl = "https://example.com/",
            )
            assertEquals("Details link must be the track URL for $url", trackUrl, links.detailsUrl)
            assertFalse(
                "Details link must not be a search URL for $url: ${links.detailsUrl}",
                links.detailsUrl!!.lowercase().contains("search"),
            )
        }
    }

    @Test
    fun `non-YouTube host uses artist channel avatar when host pages expose no icon`() = runTest {
        val artist = "Universal Artist Test"
        val expectedAvatar = "https://yt3.ggpht.com/ytc/artist-avatar=s176-c-k-c0x00ffffff-no-rj"
        val card = """{"officialCardViewModel":{"header":{"pageHeaderViewModel":{"title":{"dynamicTextViewModel":{"text":{"content":"$artist"}}}}}},"browseEndpoint":{"browseId":"UCabcdefghijklmnopqrstuv"},"image":{"contentPreviewImageViewModel":{"image":{"sources":[{"url":"$expectedAvatar"}]}}}}}"""
        val engine = MockEngine { request ->
            val url = request.url.toString()
            when {
                url.contains("youtube.com/results") -> respond(
                    content = card,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/html"),
                )
                else -> respond(
                    content = "",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/html"),
                )
            }
        }
        val customResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(engine)))
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Some Track",
                MediaMetadata.METADATA_KEY_ARTIST to artist,
                "android.media.metadata.SOURCE_URL" to "https://open.spotify.com/track/abc123",
            ),
        )
        val channelUrl = "https://www.youtube.com/channel/UCabcdefghijklmnopqrstuv"
        // The channel direct link and the channel icon must come from the same artist channel.
        assertEquals(channelUrl, customResolver.getArtistUrl(meta, "com.spotify.music"))
        assertEquals(expectedAvatar, customResolver.getChannelIconUrl(meta, "com.spotify.music"))
        val links = MediaClickLinks.resolve(
            mediaUrl = customResolver.getTrackUrl(meta, "com.spotify.music"),
            artistUrl = channelUrl,
            albumUrl = null,
            playlistUrl = null,
            channelAvatarUrl = expectedAvatar,
        )
        assertEquals(channelUrl, links.smallUrl)
    }

    @Test
    fun `StreetVoice search rejects a title-only match from a different artist`() = runTest {
        // Regression: "wonderland demo" by Kenny used to resolve to a different
        // uploader's "Wonderland" song because a single shared title token scored
        // high enough. A weak match must not produce a wrong song/artist link.
        val wrong = "/annechang1204/songs/8851/"
        val html = """<a href="$wrong">Wonderland</a>"""
        val engine = MockEngine {
            respond(
                content = html,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/html"),
            )
        }
        val testResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(engine)))
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "wonderland demo",
                MediaMetadata.METADATA_KEY_ARTIST to "Kenny",
            ),
        )
        assertNull(
            "A title-only token match from another artist must not be used: ${
                testResolver.getDirectMediaUrl(meta, "com.streetvoice.streetvoice")
            }",
            testResolver.getDirectMediaUrl(meta, "com.streetvoice.streetvoice"),
        )
    }

    @Test
    fun `StreetVoice search prefers the exact title and matching artist channel`() = runTest {
        val wrong = "/annechang1204/songs/8851/"
        val right = "/Ken_ny_lin/songs/892584/"
        val html = """
            <a href="$wrong">Wonderland</a>
            <a href="$right">wonderland demo</a>
        """.trimIndent()
        val engine = MockEngine {
            respond(
                content = html,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/html"),
            )
        }
        val testResolver = MetadataResolver(logger = logger, client = trackClient(HttpClient(engine)))
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "wonderland demo",
                MediaMetadata.METADATA_KEY_ARTIST to "Kenny",
            ),
        )
        assertEquals(
            "https://streetvoice.com/Ken_ny_lin/songs/892584",
            testResolver.getDirectMediaUrl(meta, "com.streetvoice.streetvoice"),
        )
    }

    @Test
    fun `YouTube thumbnail URL in metadata identifies the exact playing video`() = runTest {
        val meta = mockMetadata(
            entries = mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Mountain ( yama versus the night 3.0 )",
                MediaMetadata.METADATA_KEY_ARTIST to "yama",
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI to "https://i.ytimg.com/vi/1QnkSkQJrxE/maxresdefault.jpg",
            ),
        )
        assertEquals(
            "https://youtu.be/1QnkSkQJrxE",
            resolver.getDirectMediaUrl(meta, "app.morphe.android.youtube"),
        )
    }

    @Test
    fun `YouTube topic channel names are identified as label uploaders`() {
        assertTrue(YouTubeResolver.isTopicChannelName("The Hit House - Topic"))
        assertTrue(YouTubeResolver.isTopicChannelName("yama - Topics"))
        assertFalse(YouTubeResolver.isTopicChannelName("yama"))
    }
}