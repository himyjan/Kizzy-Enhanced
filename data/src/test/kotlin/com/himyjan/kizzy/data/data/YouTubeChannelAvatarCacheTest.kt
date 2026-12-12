package com.himyjan.kizzy.data

import com.himyjan.kizzy.data.rpc.YouTubeResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for the channel-avatar cache: a failed lookup must be cached so an
 * unchanged song/channel does not re-download the same page on every presence tick.
 */
class YouTubeChannelAvatarCacheTest {

    private fun MockRequestHandleScope.htmlResponse(content: String) = respond(
        content = content,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "text/html"),
    )

    @Test
    fun `failed channel avatar lookup is cached and not refetched on every call`() = runBlocking {
        val requestCount = AtomicInteger(0)
        // Unique URL so the singleton's existing caches cannot short-circuit this test.
        val url = "https://www.youtube.com/@no-avatar-channel-${System.nanoTime()}"
        val mock = HttpClient(MockEngine { request ->
            if (request.url.toString() == url) requestCount.incrementAndGet()
            // A page with no yt3 avatar pattern — the "no pattern matched" case from the log.
            // For any other URL, return a minimal valid page so other tests are not broken.
            htmlResponse("<html><body>No channel avatar here</body></html>")
        })
        YouTubeResolver.attachClient(mock)

        // Do not close the mock: attachClient replaces the singleton's client, and closing it
        // would leave other tests with a cancelled client. The test JVM will discard it.
        assertNull(YouTubeResolver.lookupChannelAvatarByChannelUrl(url))
        assertNull(YouTubeResolver.lookupChannelAvatarByChannelUrl(url))
        assertNull(YouTubeResolver.lookupChannelAvatarByChannelUrl(url))

        // The negative result must be consumed from cache: exactly one HTTP request.
        assertEquals(
            "Failed avatar lookup should be cached (one request), got ${requestCount.get()}",
            1,
            requestCount.get(),
        )
    }
}
