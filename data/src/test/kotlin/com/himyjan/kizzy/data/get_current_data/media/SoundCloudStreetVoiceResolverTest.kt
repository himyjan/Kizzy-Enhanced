package com.himyjan.kizzy.data.get_current_data.media

import android.media.MediaMetadata
import com.himyjan.kizzy.domain.interfaces.Logger
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** SoundCloud/StreetVoice HTML extraction, static-page rejection and search dedup. */
class SoundCloudStreetVoiceResolverTest {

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

    private fun resolver(engine: MockEngine): MetadataResolver {
        val client = HttpClient(engine)
        return MetadataResolver(logger = logger, client = client).also { createdResolvers.add(it) }
    }

    private fun MockRequestHandleScope.htmlResponse(content: String) = respond(
        content = content,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "text/html"),
    )

    @Test
    fun `extracts SoundCloud avatar from escaped sndcdn html`() = runBlocking {
        val urls = mutableListOf<String>()
        val res = resolver(MockEngine { request ->
            urls.add(request.url.toString())
            htmlResponse(
                """<script>window.__sc = {"avatar_url":"https:\/\/i1.sndcdn.com\/avatars-000999111222-abcd12-t500x500.jpg?x=1",};</script>""",
            )
        })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_ARTIST to "Test Creator",
                "android.media.metadata.SOURCE_URL" to "https://soundcloud.com/test_creator/some-track",
            ),
        )

        assertEquals(
            "https://i1.sndcdn.com/avatars-000999111222-abcd12-t500x500.jpg",
            res.getSoundCloudChannelAvatarUrl(meta, "com.soundcloud.android"),
        )
        assertEquals(listOf("https://soundcloud.com/test_creator"), urls)
    }

    @Test
    fun `extracts StreetVoice avatar from akstatic and relative profile_images paths`() = runBlocking {
        val res = resolver(MockEngine { request ->
            val html = if (request.url.toString().contains("artist_a")) {
                """<img src="https://akstatic.streetvoice.com/profile_images/artist_a/avatar.jpg" />"""
            } else {
                """<script>const p = "/profile_images/artist_b/pic.png";</script>"""
            }
            htmlResponse(html)
        })

        val metaA = metadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://streetvoice.com/artist_a/songs/song_1/"),
        )
        assertEquals(
            "https://akstatic.streetvoice.com/profile_images/artist_a/avatar.jpg",
            res.getStreetVoiceChannelAvatarUrl(metaA, "com.streetvoice.app"),
        )

        val metaB = metadata(
            mapOf("android.media.metadata.SOURCE_URL" to "https://streetvoice.com/artist_b/songs/song_2/"),
        )
        assertEquals(
            "https://streetvoice.com/profile_images/artist_b/pic.png",
            res.getStreetVoiceChannelAvatarUrl(metaB, "com.streetvoice.app"),
        )
    }

    @Test
    fun `harvests StreetVoice avatar from search results page when no song link exists`() = runBlocking {
        // Real streetvoice.com/search/?q=... output: only artist cards with avatar
        // <img> tags and zero /songs/ links. The best-matching artist must win.
        val searchHtml = """
            <li class="work-item">
              <a href="/younglee337/" class="mr-3">
                <img src="https://akstatic.streetvoice.com/profile_images/Yo/un/YoungLee337/other.jpg?x-oss-process=image/resize,h_80" alt="YoungLee 337" />
              </a>
            </li>
            <li class="work-item">
              <a href="/knowtisownthis/" class="mr-3">
                <img src="https://akstatic.streetvoice.com/profile_images/kn/ow/knowtisownthis/Tefd6fNw2JppToz67ghahA.jpeg?x-oss-process=image/resize,h_80" alt="KNOWTIS" />
              </a>
              <h4><a href="/knowtisownthis/">KNOWTIS</a></h4>
            </li>
            <li class="work-item">
              <a href="/younglance/" class="mr-3">
                <img src="https://akstatic.streetvoice.com/profile_images/yo/un/younglance/other.png" alt="YoungLance" />
              </a>
            </li>
        """.trimIndent()
        val urls = mutableListOf<String>()
        val res = resolver(MockEngine { request ->
            urls.add(request.url.toString())
            htmlResponse(searchHtml)
        })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "03. Baggy Pants Ft. YoungLee",
                MediaMetadata.METADATA_KEY_ARTIST to "KNOWTIS",
            ),
        )

        assertEquals(
            "https://akstatic.streetvoice.com/profile_images/kn/ow/knowtisownthis/Tefd6fNw2JppToz67ghahA.jpeg?x-oss-process=image/resize,h_80",
            res.getStreetVoiceChannelAvatarUrl(meta, "com.streetvoice.streetvoice"),
        )
        // The avatar result is cached: a second presence tick makes no further search
        // request (the first call only performs one track-URL + one avatar lookup).
        val callsAfterFirst = urls.size
        assertEquals(
            "https://akstatic.streetvoice.com/profile_images/kn/ow/knowtisownthis/Tefd6fNw2JppToz67ghahA.jpeg?x-oss-process=image/resize,h_80",
            res.getStreetVoiceChannelAvatarUrl(meta, "com.streetvoice.streetvoice"),
        )
        assertEquals(callsAfterFirst, urls.size)
    }

    @Test
    fun `resolves StreetVoice track direct URL from relative song links in search HTML`() = runBlocking {
        // Real streetvoice.com/search output uses relative /<artist>/songs/<id>/ links.
        val searchHtml = """
            <div class="work-item">
              <a href="/goodband/songs/377696/">
                <img src="https://akstatic.streetvoice.com/song_covers/go/od/goodband/abc.jpg" alt="蒸發 Demo" />
              </a>
              <a href="/goodband/">好樂團 GoodBand</a>
            </div>
        """.trimIndent()
        val res = resolver(MockEngine { htmlResponse(searchHtml) })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "蒸發 Demo",
                MediaMetadata.METADATA_KEY_ARTIST to "好樂團 GoodBand",
                "android.media.metadata.SOURCE_URL" to "https://streetvoice.com/search/?q=test",
            ),
        )
        // getDirectMediaUrl consults the StreetVoice metadata lookup for this search session.
        assertEquals(
            "https://streetvoice.com/goodband/songs/377696",
            res.getDirectMediaUrl(meta, "com.streetvoice.streetvoice"),
        )
    }

    @Test
    fun `rejects search discovery and legal slugs without network calls`() = runBlocking {
        val httpCalls = AtomicInteger(0)
        val res = resolver(MockEngine {
            httpCalls.incrementAndGet()
            htmlResponse("")
        })
        val blocked = listOf(
            "https://soundcloud.com/search/sounds?q=test" to "com.soundcloud.android",
            "https://soundcloud.com/discover" to "com.soundcloud.android",
            "https://soundcloud.com/privacy" to "com.soundcloud.android",
            "https://streetvoice.com/search/?q=test" to "com.streetvoice.app",
            "https://streetvoice.com/ranking/" to "com.streetvoice.app",
            "https://streetvoice.com/terms/" to "com.streetvoice.app",
        )
        for ((url, pkg) in blocked) {
            val meta = metadata(mapOf("android.media.metadata.SOURCE_URL" to url))
            assertNull("Expected null media URL for $url", res.getMediaUrl(meta, pkg))
            assertNull("Expected null artist URL for $url", res.getArtistUrl(meta, pkg))
        }
        assertEquals(0, httpCalls.get())
    }

    @Test
    fun `StreetVoice HTML harvest picks the similar track and rejects unrelated ones`() = runBlocking {
        // Search HTML with several tracks; only one matches the playing metadata.
        // The old code returned the FIRST track (a completely different song).
        val searchHtml = """
            <li><a href="https://streetvoice.com/unrelated_user/songs/111">Totally Different Song</a></li>
            <li><a href="https://streetvoice.com/GeorginaGasol/songs/869467/">LITS (demo)</a></li>
            <li><a href="https://streetvoice.com/another_user/songs/222">Another Track</a></li>
        """.trimIndent()
        val urls = mutableListOf<String>()
        val res = resolver(MockEngine { request ->
            urls.add(request.url.toString())
            htmlResponse(searchHtml)
        })
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "LITS (demo)",
                MediaMetadata.METADATA_KEY_ARTIST to "9Gna",
            ),
        )

        // Correct song picked: case preserved (GeorginaGasol) and numeric id kept.
        assertEquals(
            "https://streetvoice.com/GeorginaGasol/songs/869467",
            res.getDirectMediaUrl(meta, "com.streetvoice.streetvoice"),
        )
    }

    @Test
    fun `StreetVoice HTML harvest rejects completely unrelated tracks`() = runBlocking {
        // No candidate matches the playing metadata -> the search result must be
        // rejected (falls through to the slugified/constructed URL, never a wrong song).
        val searchHtml = """
            <li><a href="https://streetvoice.com/unrelated_user/songs/111">Totally Different Song</a></li>
        """.trimIndent()
        val res = resolver(MockEngine { htmlResponse(searchHtml) })
        // Distinct metadata (different query) so this test does not hit the shared
        // in-memory search cache populated by the previous test.
        val meta = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Ocean Drive",
                MediaMetadata.METADATA_KEY_ARTIST to "Wave Rider",
            ),
        )

        // Unmatched search results must not fabricate a guessed slug URL or accept a wrong track.
        assertNull(res.getDirectMediaUrl(meta, "com.streetvoice.streetvoice"))
    }

    @Test
    fun `coalesces concurrent searches and caches positive and negative results`() = runBlocking {
        val searchCalls = AtomicInteger(0)
        val res = resolver(MockEngine { request ->
            val q = request.url.parameters["q"].orEmpty()
            if (request.url.encodedPath.contains("/search/sounds")) {
                searchCalls.incrementAndGet()
                delay(50L)
                val body = if (q.contains("Found Song", ignoreCase = true)) {
                    """<a href="https://soundcloud.com/real_user/found-song">Found Song</a>"""
                } else {
                    "<html><body>No results</body></html>"
                }
                htmlResponse(body)
            } else {
                htmlResponse("""<img src="https://i1.sndcdn.com/avatars-000123456789-xyz-large.jpg" />""")
            }
        })

        val found = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Found Song",
                MediaMetadata.METADATA_KEY_ARTIST to "Real Artist",
            ),
        )
        val concurrent = (1..4).map {
            async { res.getDirectMediaUrl(found, "com.soundcloud.android") }
        }.awaitAll()
        concurrent.forEach { assertEquals("https://soundcloud.com/real_user/found-song", it) }
        assertEquals(1, searchCalls.get())
        assertEquals(
            "https://soundcloud.com/real_user/found-song",
            res.getDirectMediaUrl(found, "com.soundcloud.android"),
        )
        assertEquals(1, searchCalls.get())

        val missing = metadata(
            mapOf(
                MediaMetadata.METADATA_KEY_TITLE to "Unlisted Track",
                MediaMetadata.METADATA_KEY_ARTIST to "Unknown",
            ),
        )
        // getDirectMediaUrl falls back to a synthesized URL, but the search miss is cached.
        res.getDirectMediaUrl(missing, "com.soundcloud.android")
        assertEquals(2, searchCalls.get())
        res.getDirectMediaUrl(missing, "com.soundcloud.android")
        assertEquals(2, searchCalls.get())
    }
}
