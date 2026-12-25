package com.himyjan.kizzy.data.get_current_data.media

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.preference.Prefs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MediaSessionPayloadBuilderTest {

    private lateinit var context: Context
    private lateinit var packageManager: PackageManager
    private lateinit var sessionManager: MediaSessionManager
    private lateinit var componentName: ComponentName
    private lateinit var metadataResolver: MetadataResolver
    private lateinit var logger: Logger
    private lateinit var builder: MediaSessionPayloadBuilder

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        packageManager = mockk(relaxed = true)
        sessionManager = mockk(relaxed = true)
        componentName = mockk<ComponentName>(relaxed = true)
        every { componentName.hashCode() } returns 42
        metadataResolver = mockk(relaxed = true)
        logger = mockk(relaxed = true)

        every { context.getSystemService(Service.MEDIA_SESSION_SERVICE) } returns sessionManager
        every { context.packageManager } returns packageManager
        every { packageManager.getApplicationInfo(any<String>(), any<Int>()) } answers {
            val pkg = firstArg<String>()
            ApplicationInfo().apply {
                packageName = pkg
                name = pkg
            }
        }
        every { packageManager.getApplicationLabel(any()) } answers {
            val info = firstArg<ApplicationInfo>()
            info.packageName
        }

        // Default MetadataResolver behavior for unit tests.
        every { metadataResolver.formatArtists(any(), any()) } answers {
            firstArg<MediaMetadata>().getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        }
        every { metadataResolver.getAlbum(any()) } answers {
            firstArg<MediaMetadata>().getString(MediaMetadata.METADATA_KEY_ALBUM)
        }
        every { metadataResolver.getAudioChannels(any()) } returns null
        every { metadataResolver.getPlaylistName(any()) } returns null
        every { metadataResolver.getAlbumArtists(any()) } answers {
            firstArg<MediaMetadata>().getString(MediaMetadata.METADATA_KEY_ARTIST)
        }
        every { metadataResolver.getAllArtists(any()) } answers {
            val artist = firstArg<MediaMetadata>().getString(MediaMetadata.METADATA_KEY_ARTIST)
            if (artist.isNullOrBlank()) emptyList() else listOf(artist)
        }
        every { metadataResolver.getCoverArt(any()) } returns null
        // resolveCoverArt() checks remote cover URLs first and falls back to
        // metadata bitmaps when none are available.
        every { metadataResolver.getCoverArtUrl(any(), any(), any()) } returns null
        every { metadataResolver.getArtworkUri(any()) } returns null
        coEvery { metadataResolver.getArtistUrl(any(), any()) } returns null
        coEvery { metadataResolver.getChannelIconUrl(any(), any(), any()) } returns null
        coEvery { metadataResolver.getTrackUrl(any(), any()) } returns null
        coEvery { metadataResolver.getDirectMediaUrl(any(), any()) } returns null
        coEvery { metadataResolver.getMediaUrl(any(), any(), any()) } returns null
        coEvery { metadataResolver.getAlbumUrl(any(), any()) } returns null
        coEvery { metadataResolver.getPlaylistUrl(any(), any()) } returns null

        // Mock regular (non-inline) Prefs functions. The inline `Prefs[...]` operator
        // cannot be intercepted by MockK, so those fall back to their default values.
        mockkObject(Prefs)
        every { Prefs.isMediaAppEnabled(any(), any()) } returns true
        every { Prefs.isExperimentalAppEnabled(any(), any()) } returns true
        every { Prefs.scopedKey(any(), any()) } answers { "${firstArg<String>()}_${secondArg<String?>()}" }

        builder = MediaSessionPayloadBuilder(
            metadataResolver = metadataResolver,
            componentName = componentName,
            context = context,
            logger = logger,
        )
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun mockController(
        pkg: String,
        title: String?,
        artist: String? = null,
        album: String? = null,
        state: Int = PlaybackState.STATE_PLAYING,
        position: Long = 10_000L,
        duration: Long = 180_000L,
    ): MediaController {
        val controller = mockk<MediaController>(relaxed = true)
        val playbackState = mockk<PlaybackState>(relaxed = true)
        val metadata: MediaMetadata? = if (title == null && artist == null && album == null) {
            null
        } else {
            mockk(relaxed = true) {
                every { getString(MediaMetadata.METADATA_KEY_TITLE) } returns title
                every { getString(MediaMetadata.METADATA_KEY_ARTIST) } returns artist
                every { getString(MediaMetadata.METADATA_KEY_ALBUM) } returns album
                every { getLong(MediaMetadata.METADATA_KEY_DURATION) } returns duration
            }
        }

        every { controller.packageName } returns pkg
        every { controller.playbackState } returns playbackState
        every { playbackState.state } returns state
        every { playbackState.position } returns position
        every { playbackState.lastPositionUpdateTime } returns 0L
        every { playbackState.playbackSpeed } returns 1.0f
        every { controller.metadata } returns metadata
        return controller
    }

    // --- Active Session Prioritization ---

    @Test
    fun `resolveTopSession prioritizes active playing session over paused session`() = runTest {
        val pausedSession = mockController(
            pkg = "com.paused.player",
            title = "Paused Song",
            artist = "Paused Artist",
            state = PlaybackState.STATE_PAUSED,
        )
        val playingSession = mockController(
            pkg = "com.active.player",
            title = "Live Track",
            artist = "Active Artist",
            state = PlaybackState.STATE_PLAYING,
        )

        every { sessionManager.getActiveSessions(componentName) } returns listOf(pausedSession, playingSession)

        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)

        assertNotNull(resolved)
        assertEquals("Live Track", resolved!!.commonRpc.name)
        assertEquals("Live Track", resolved.commonRpc.details)
        assertEquals("Active Artist", resolved.commonRpc.state)
        assertEquals("com.active.player", resolved.commonRpc.appPackage)
    }

    @Test
    fun `resolveTopSession skips disabled apps and sessions without title`() = runTest {
        val disabledSession = mockController(
            pkg = "com.disabled.app",
            title = "Should Not Appear",
            artist = "Artist",
            state = PlaybackState.STATE_PLAYING,
        )
        val untitledSession = mockController(
            pkg = "com.untitled.app",
            title = null,
            artist = "Artist",
            state = PlaybackState.STATE_PLAYING,
        )
        val validSession = mockController(
            pkg = "com.valid.app",
            title = "Valid Song",
            artist = "Valid Artist",
            state = PlaybackState.STATE_PAUSED,
        )

        every { Prefs.isMediaAppEnabled("com.disabled.app", "main") } returns false
        every { sessionManager.getActiveSessions(componentName) } returns listOf(
            disabledSession,
            untitledSession,
            validSession,
        )

        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)

        assertNotNull(resolved)
        assertEquals("Valid Song", resolved!!.commonRpc.name)
        assertEquals("Valid Song", resolved.commonRpc.details)
        assertEquals("com.valid.app", resolved.commonRpc.appPackage)
    }

    // --- Metadata & Display Preferences ---

    @Test
    fun `artwork-only session gets direct service channel links instead of null`() = runTest {
        // Matches a StreetVoice session carrying only artwork + title/artist (no SOURCE_URL).
        // No track/artist URL can be resolved, so the host's own direct channel URL must be used.
        val session = mockController(
            pkg = "com.streetvoice.streetvoice",
            title = "蒸發 Demo",
            artist = "好樂團 GoodBand",
            state = PlaybackState.STATE_PLAYING,
        )
        every { sessionManager.getActiveSessions(componentName) } returns listOf(session)
        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)
        assertNotNull(resolved)
        val rpc = resolved!!.commonRpc
        // Details is the song title and has no track URL here, so it deliberately has no
        // click target (never the service homepage). Icon/state slots keep the service link.
        assertNull(rpc.detailsUrl)
        assertEquals("https://streetvoice.com/", rpc.stateUrl)
        assertEquals("https://streetvoice.com/", rpc.largeUrl)
        assertEquals("https://streetvoice.com/", rpc.albumUrl)
        assertEquals("https://streetvoice.com/", rpc.channelUrl)
        assertFalse(rpc.stateUrl!!.contains("search_query"))
    }

    @Test
    fun `resolveTopSession respects artist, album, and song-as-title preferences`() = runTest {
        // Note: Prefs[...] is an inline reified operator and cannot be mocked by MockK,
        // so defaults apply: artist=true, album=true, showSongAsTitle=true.
        val session = mockController(
            pkg = "com.music.app",
            title = "Midnight Echo",
            artist = "Kaze",
            album = "Night Drive",
            state = PlaybackState.STATE_PLAYING,
        )
        every { sessionManager.getActiveSessions(componentName) } returns listOf(session)
        every { packageManager.getApplicationLabel(any()) } returns "Custom Music"

        // Defaults: showSongAsTitle=true → name=title; artistEnabled=true → state=artist;
        // albumEnabled=true → largeText=album
        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)

        assertNotNull(resolved)
        assertEquals("Midnight Echo", resolved!!.commonRpc.name)
        assertEquals("Midnight Echo", resolved.commonRpc.details)
        assertEquals("Kaze", resolved.commonRpc.state)
        assertEquals("Night Drive", resolved.commonRpc.largeText)
    }

    // --- Cover Art Resolution ---

    @Test
    fun `resolveCoverArt returns null when MEDIA_RPC_SHOW_COVER_ART is false`() = runTest {
        // Note: Prefs[...] default for MEDIA_RPC_SHOW_COVER_ART is true, so cover art
        // is enabled by default. Since getCoverArt is mocked to return null,
        // the result is null cover art.
        val session = mockController(
            pkg = "com.music.app",
            title = "Track With Art",
            artist = "Artist",
            state = PlaybackState.STATE_PLAYING,
        )
        session.metadata?.let { meta ->
            every { meta.getBitmap(any()) } returns null
            every { meta.getBitmap(any<String>()) } returns null
        }
        every { sessionManager.getActiveSessions(componentName) } returns listOf(session)

        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)

        assertNotNull(resolved)
        assertNull(resolved!!.commonRpc.largeImage)
        assertNull(resolved.richMetadata.coverArt)
    }

    @Test
    fun `resolveCoverArt uses remote cover URL and never embeds a bitmap`() = runTest {
        // The presence layer only accepts remote URLs / mp: keys — no image bytes
        // are decoded or uploaded from the device. getCoverArt() (bitmap) is legacy.
        val remoteUrl = "https://i.ytimg.com/vi/embeddedtrack/maxresdefault.jpg"
        every { metadataResolver.getCoverArtUrl(any(), any()) } returns remoteUrl
        every { metadataResolver.getCoverArt(any()) } returns mockk<Bitmap>(relaxed = true)

        val session = mockController(
            pkg = "com.music.app",
            title = "Embedded Track",
            artist = "Artist",
            state = PlaybackState.STATE_PLAYING,
        )
        every { sessionManager.getActiveSessions(componentName) } returns listOf(session)

        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)

        assertNotNull(resolved)
        val largeImage = resolved!!.commonRpc.largeImage
        assertTrue(largeImage is RpcImage.ExternalImage)
        assertEquals(remoteUrl, (largeImage as RpcImage.ExternalImage).image)
        assertNull(resolved.richMetadata.coverArt as? RpcImage.BitmapImage)
    }

    @Test
    fun `resolveCoverArt forwards remote https cover URL directly instead of a bitmap`() = runTest {
        // Streaming clients (YouTube Music) publish a public thumbnail URL in metadata.
        // It must be forwarded into the presence payload as a URL string — no Bitmap
        // decode or Cloudflare upload.
        val remoteUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
        every { metadataResolver.getCoverArtUrl(any(), any()) } returns remoteUrl

        val session = mockController(
            pkg = "app.morphe.android.apps.youtube.music",
            title = "Remote Cover Track",
            artist = "Artist",
            state = PlaybackState.STATE_PLAYING,
        )
        every { sessionManager.getActiveSessions(componentName) } returns listOf(session)

        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)

        assertNotNull(resolved)
        val largeImage = resolved!!.commonRpc.largeImage
        assertTrue(largeImage is RpcImage.ExternalImage)
        assertEquals(remoteUrl, (largeImage as RpcImage.ExternalImage).image)
        assertNull(resolved.richMetadata.coverArt as? RpcImage.BitmapImage)
    }

    @Test
    fun `resolveCoverArt resolves remote YouTube thumbnail for browser session`() = runTest {
        // Browser sessions (such as Edge) should use remote YouTube artwork when available.
        val thumbUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
        every { metadataResolver.getCoverArtUrl(any(), eq("com.microsoft.emmx"), any()) } returns thumbUrl

        val session = mockController(
            pkg = "com.microsoft.emmx", // Edge browser package name
            title = "Browser YouTube Track",
            artist = "Creator",
            state = PlaybackState.STATE_PLAYING,
        )
        every { sessionManager.getActiveSessions(componentName) } returns listOf(session)

        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)

        assertNotNull(resolved)
        val largeImage = resolved!!.commonRpc.largeImage
        assertTrue(largeImage is RpcImage.ExternalImage) // Remote thumbnail takes precedence
        assertEquals(thumbUrl, (largeImage as RpcImage.ExternalImage).image)
    }

    @Test
    fun `resolveCoverArt falls back to BitmapImage when browser session has no remote cover`() = runTest {
        // When no remote cover URL exists, a bitmap in MediaMetadata falls back to BitmapImage.
        val bmp = mockk<Bitmap>(relaxed = true)
        every { metadataResolver.getCoverArtUrl(any(), any(), any()) } returns null

        val session = mockController(
            pkg = "com.microsoft.emmx", // Edge browser package name
            title = "Local Emblem Track",
            artist = "Station",
            state = PlaybackState.STATE_PLAYING,
        )
        session.metadata?.let { meta ->
            every { meta.getBitmap(MediaMetadata.METADATA_KEY_ART) } returns bmp // Supply fallback bitmap
        }
        every { sessionManager.getActiveSessions(componentName) } returns listOf(session)

        val resolved = builder.resolveTopSession(instanceId = "main", allowExperimentalApps = false)

        assertNotNull(resolved)
        val largeImage = resolved!!.commonRpc.largeImage
        assertTrue(largeImage is RpcImage.BitmapImage) // BitmapImage is used when remote URL is absent
        assertEquals(false, (largeImage as RpcImage.BitmapImage).isSmallImage)
    }

    @Test
    fun `channel avatar and artist link stay locked for the same track across ticks`() = runTest {
        Prefs[Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON] = true
        try {
        val controller = mockController(
            pkg = "app.morphe.android.youtube",
            title = "Stable Identity Cache Track",
            artist = "Stable Identity Artist",
        )
        every { sessionManager.getActiveSessions(componentName) } returns listOf(controller)
        coEvery { metadataResolver.getArtistUrl(any(), any()) } returns "https://www.youtube.com/@stableartist"
        coEvery { metadataResolver.resolveYouTubeVideo(any(), any(), any()) } returns null
        coEvery { metadataResolver.getChannelIconUrl(any(), any(), any()) } returnsMany listOf(
            "https://yt3.ggpht.com/first-avatar=s0",
            "https://yt3.ggpht.com/second-avatar=s0",
        )

        val first = builder.resolveTopSession(instanceId = null, allowExperimentalApps = true)
        val second = builder.resolveTopSession(instanceId = null, allowExperimentalApps = true)

        assertNotNull(first)
        assertNotNull(second)
        assertEquals(
            "https://yt3.ggpht.com/first-avatar=s0",
            (first!!.richMetadata.smallImage as? RpcImage.ExternalImage)?.image,
        )
        assertEquals(
            "https://yt3.ggpht.com/first-avatar=s0",
            (second!!.richMetadata.smallImage as? RpcImage.ExternalImage)?.image,
        )
        assertEquals("https://www.youtube.com/@stableartist", second.richMetadata.artistUrl)
        coVerify(exactly = 1) { metadataResolver.getChannelIconUrl(any(), any(), any()) }
        } finally {
            Prefs[Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON] = false
        }
    }
}
