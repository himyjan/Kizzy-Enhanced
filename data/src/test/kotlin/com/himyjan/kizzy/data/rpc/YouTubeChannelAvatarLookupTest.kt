package com.himyjan.kizzy.data.rpc

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [YouTubeResolver.lookupChannelAvatar] across InnerTube primary resolution,
 * watch/channel HTML fallback, missing/invalid video IDs, and coroutine cancellation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class YouTubeChannelAvatarLookupTest {

    private val validVideoId = "dQw4w9WgXcQ"
    private val channelId = "UCuAXFkgsw1L7xaCfnd5JJOw"
    private val expectedAvatar = "https://yt3.ggpht.com/a/avatar_example=s176-c-k-c0x00ffffff-no-rj"

    private fun createClient(
        handler: suspend (url: String) -> Pair<HttpStatusCode, String>,
    ): HttpClient = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                val (status, body) = handler(request.url.toString())
                respond(
                    content = body,
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, "text/html; charset=utf-8"),
                )
            }
        }
    }

    @Test
    fun `lookupChannelAvatar resolves via InnerTube player response first`() = runTest {
        val requests = mutableListOf<String>()
        val client = createClient { url ->
            requests.add(url)
            HttpStatusCode.OK to """
                {
                  "microformat": {
                    "playerMicroformatRenderer": {
                      "thumbnail": {
                        "thumbnails": [
                          { "url": "$expectedAvatar", "width": 176, "height": 176 }
                        ]
                      }
                    }
                  }
                }
            """.trimIndent()
        }

        YouTubeResolver.attachClient(client)
        val result = YouTubeResolver.lookupChannelAvatar(validVideoId)

        assertEquals(expectedAvatar, result)
        assertEquals(listOf("https://www.youtube.com/youtubei/v1/player"), requests)
        client.close()
    }

    @Test
    fun `lookupChannelAvatar falls back to watch and channel HTML when InnerTube fails`() = runTest {
        val client = createClient { url ->
            when {
                url.contains("/youtubei/v1/player") ->
                    HttpStatusCode.InternalServerError to """{"error":"unavailable"}"""

                url.contains("/watch?v=$validVideoId") ->
                    HttpStatusCode.OK to """
                        <html><script>
                          var ytInitialPlayerResponse = {"videoDetails":{"channelId":"$channelId"}};
                        </script></html>
                    """.trimIndent()

                url.endsWith("/channel/$channelId") ->
                    HttpStatusCode.OK to """
                        <html><head>
                          <meta property="og:image" content="$expectedAvatar">
                        </head></html>
                    """.trimIndent()

                else ->
                    HttpStatusCode.NotFound to ""
            }
        }

        YouTubeResolver.attachClient(client)
        val result = YouTubeResolver.lookupChannelAvatar(validVideoId)

        assertEquals(expectedAvatar, result)
        client.close()
    }

    @Test
    fun `lookupChannelAvatar returns null for invalid videoId without network calls`() = runTest {
        val callCount = AtomicInteger(0)
        val client = createClient { _ ->
            callCount.incrementAndGet()
            HttpStatusCode.OK to "{}"
        }

        YouTubeResolver.attachClient(client)
        assertNull(YouTubeResolver.lookupChannelAvatar("bad-id"))
        assertEquals(0, callCount.get())
        client.close()
    }

    @Test
    fun `lookupChannelAvatar rethrows CancellationException`() = runTest {
        val client = createClient { _ ->
            throw CancellationException("Lookup cancelled")
        }

        YouTubeResolver.attachClient(client)
        var threw = false
        try {
            YouTubeResolver.lookupChannelAvatar(validVideoId)
        } catch (e: CancellationException) {
            threw = true
        }
        assertTrue("Expected CancellationException to propagate", threw)
        client.close()
    }
}
