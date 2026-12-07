/*
 * ******************************************************************
 *  * PlayStoreIconResolverTest.kt is part of Kizzy
 *  *  and can not be copied and/or distributed without the express
 *  * permission of yzziK(Vaibhav)
 * ******************************************************************
 */
package com.himyjan.kizzy.data.rpc

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Covers the resolver guardrails: positive/negative caching, per-package
 * single-flight, and rejection of anything but a public https Play CDN URL.
 */
class PlayStoreIconResolverTest {

    private fun playStoreHtml(url: String): String = """
        <!doctype html><html><head>
        <meta property="og:title" content="Sample App">
        <meta property="og:image" content="$url">
        </head><body></body></html>
    """.trimIndent()

    @Test
    fun `positive cache hit returns url without fetching again`() = runTest {
        var now = 1_000L
        val fetchCalls = AtomicInteger()
        val resolver = PlayStoreIconResolver(
            fetchHtml = { fetchCalls.incrementAndGet(); playStoreHtml(PLAY_URL) },
            clockMs = { now },
            positiveTtlMs = 7_000L,
        )

        assertEquals(PLAY_URL, resolver.resolve("com.spotify.music"))
        assertEquals(1, fetchCalls.get())

        now += 5_000L
        assertEquals(PLAY_URL, resolver.resolve("com.spotify.music"))
        assertEquals(1, fetchCalls.get())
    }

    @Test
    fun `negative cache skips repeated fetches until ttl expires`() = runTest {
        var now = 100_000L
        val fetchCalls = AtomicInteger()
        val resolver = PlayStoreIconResolver(
            fetchHtml = { fetchCalls.incrementAndGet(); "<html><head><title>Not Found</title></head></html>" },
            clockMs = { now },
            negativeTtlMs = 10_000L,
        )

        assertNull(resolver.resolve("app.morphe.android.apps.youtube.music"))
        assertEquals(1, fetchCalls.get())

        now += 4_000L
        assertNull(resolver.resolve("app.morphe.android.apps.youtube.music"))
        assertEquals(1, fetchCalls.get())

        now += 7_000L
        assertNull(resolver.resolve("app.morphe.android.apps.youtube.music"))
        assertEquals(2, fetchCalls.get())
    }

    @Test
    fun `concurrent lookups for same package coalesce into one fetch`() = runTest {
        val fetchCalls = AtomicInteger()
        val resolver = PlayStoreIconResolver(
            fetchHtml = {
                fetchCalls.incrementAndGet()
                delay(250L)
                playStoreHtml(PLAY_URL)
            },
        )

        val results = (1..5).map { async { resolver.resolve("com.example.concurrent") } }
            .map { it.await() }

        assertEquals(List(5) { PLAY_URL }, results)
        assertEquals(1, fetchCalls.get())
    }

    @Test
    fun `invalid non-https og image is rejected`() = runTest {
        assertNull(PlayStoreIconResolver.extractValidHttpsOgImage(playStoreHtml("http://example.com/icon.png")))
        assertNull(PlayStoreIconResolver.extractValidHttpsOgImage(playStoreHtml("content://media/1")))
        assertNull(PlayStoreIconResolver.extractValidHttpsOgImage(playStoreHtml("/relative/icon.png")))
        assertNull(PlayStoreIconResolver.extractValidHttpsOgImage("<html></html>"))
        assertNull(PlayStoreIconResolver.extractValidHttpsOgImage(playStoreHtml("https://evil.example/icon.png")))
    }

    @Test
    fun `valid play cdn og image is extracted`() = runTest {
        assertEquals(PLAY_URL, PlayStoreIconResolver.extractValidHttpsOgImage(playStoreHtml(PLAY_URL)))
    }

    private companion object {
        const val PLAY_URL =
            "https://play-lh.googleusercontent.com/a7vbOHF4UZx0mAg4akh6zL95xdAuIfF_LAZgQCF1bdAuW1UHU52qqwE3x_cfca4p5SP160NsKGSq2jVZcOf3wg"
    }
}
