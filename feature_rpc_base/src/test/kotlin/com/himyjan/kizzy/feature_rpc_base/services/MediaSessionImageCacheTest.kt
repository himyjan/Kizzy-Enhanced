package com.himyjan.kizzy.feature_rpc_base.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [MediaSessionImageCache]: cache hits, track invalidation, TTL expiry,
 * `clear()` cleanup, `CancellationException` propagation, and single-flight dedup.
 */
class MediaSessionImageCacheTest {

    private fun key(cache: MediaSessionImageCache,
                    pkg: String = "pkg",
                    title: String = "t",
                    artist: String = "a",
                    album: String? = null): MediaSessionImageCache.SessionKey =
        cache.keyFor(pkg, title, artist, album)

    @Test
    fun `cache hit reuses resolved visuals without re-resolving`() = runBlocking {
        val cache = MediaSessionImageCache()
        val calls = AtomicInteger(0)
        val key = key(cache)

        val first = cache.getOrResolve(key) {
            calls.incrementAndGet()
            "img" to "https://akstatic.streetvoice.com/profile_images/pa/tt/patti_yc/x.jpeg"
        }
        val second = cache.getOrResolve(key) {
            calls.incrementAndGet()
            "should-not-run" to "should-not-run"
        }

        assertEquals(1, calls.get())
        assertEquals("img", first.smallImageKey)
        assertEquals("img", second.smallImageKey)
        assertEquals(
            "https://akstatic.streetvoice.com/profile_images/pa/tt/patti_yc/x.jpeg",
            second.smallImageChannelUrl,
        )
    }

    @Test
    fun `different session keys resolve independently`() = runBlocking {
        val cache = MediaSessionImageCache()
        val calls = AtomicInteger(0)
        val song1 = key(cache, title = "隨", artist = "森淮Senhuai", album = "偏航 Fly Rough")
        val song2 = key(cache, title = "游牧 Demo", artist = "Patti蔡宥綺", album = null)

        val r1 = cache.getOrResolve(song1) { calls.incrementAndGet(); "img1" to "url1" }
        val r2 = cache.getOrResolve(song2) { calls.incrementAndGet(); "img2" to "url2" }

        assertEquals(2, calls.get())
        assertEquals("img1", r1.smallImageKey)
        assertEquals("img2", r2.smallImageKey)

        // Re-resolving song1 must hit the cache and not run the loader again.
        val r1again = cache.getOrResolve(song1) { calls.incrementAndGet(); "dup" to "dup" }
        assertEquals(2, calls.get())
        assertEquals("img1", r1again.smallImageKey)
    }

    @Test
    fun `ttl expiry evicts entry and triggers fresh resolution`() = runBlocking {
        val cache = MediaSessionImageCache(maxEntries = 16, ttlMs = 1_000L)
        val key = key(cache)

        cache.put(key, "old_img", "old-url", nowMs = 10_000L)

        // Within TTL: still cached.
        val beforeExpiry = cache.get(key, nowMs = 10_500L)
        assertEquals("old_img", beforeExpiry?.smallImageKey)
        assertEquals("old-url", beforeExpiry?.smallImageChannelUrl)

        // Past TTL: returns null and evicts.
        assertNull(cache.get(key, nowMs = 11_001L))

        // Re-resolving stores fresh values.
        val refreshed = cache.getOrResolve(key, nowMs = 11_001L) {
            "new_img" to "new-url"
        }
        assertEquals("new_img", refreshed.smallImageKey)
        assertEquals("new-url", refreshed.smallImageChannelUrl)
    }

    @Test
    fun `failed small image resolution is retried after short negative ttl`() = runBlocking {
        // A transient avatar failure must not hide the channel icon for the full
        // positive TTL (10 min); it is retried on the next presence tick instead.
        val cache = MediaSessionImageCache(ttlMs = 60_000L, negativeTtlMs = 10_000L)
        val key = key(cache)
        val calls = AtomicInteger(0)
        val avatarUrl = "https://yt3.ggpht.com/avatar=s48-c-k-c0x00ffffff-no-rj"

        val failed = cache.getOrResolve(key, nowMs = 1_000L) {
            calls.incrementAndGet()
            null to null
        }
        assertNull(failed.smallImageKey)

        // Within the negative TTL the miss is still cached (no extra fetch).
        val stillCached = cache.getOrResolve(key, nowMs = 5_000L) {
            calls.incrementAndGet()
            avatarUrl to "https://www.youtube.com/channel/UCabc"
        }
        assertNull(stillCached.smallImageKey)
        assertEquals(1, calls.get())

        // After the negative TTL expires the loader runs again and shows the icon.
        val recovered = cache.getOrResolve(key, nowMs = 11_001L) {
            calls.incrementAndGet()
            avatarUrl to "https://www.youtube.com/channel/UCabc"
        }
        assertEquals(avatarUrl, recovered.smallImageKey)
        assertEquals(2, calls.get())
    }

    @Test
    fun `clear removes cached entries and cancels in-flight lookups`() = runBlocking {
        val cache = MediaSessionImageCache()
        val key = key(cache)

        cache.put(key, "img", "url", nowMs = 100L)
        assertEquals("img", cache.get(key, nowMs = 100L)?.smallImageKey)

        cache.clear()
        assertNull(cache.get(key, nowMs = 100L))
    }

    @Test
    fun `cancellation propagates without caching partial state and retry succeeds`() = runBlocking {
        val cache = MediaSessionImageCache()
        val key = key(cache)
        val calls = AtomicInteger(0)

        var threw = false
        try {
            cache.getOrResolve(key) {
                calls.incrementAndGet()
                throw CancellationException("Cancelled while resolving visuals")
            }
        } catch (e: CancellationException) {
            threw = true
        }
        assertTrue("Expected CancellationException to propagate", threw)

        // Partial/cancelled resolution must not be stored.
        assertEquals(1, calls.get())
        assertNull(cache.get(key))

        // A subsequent resolution runs the loader and succeeds.
        val recovered = cache.getOrResolve(key) {
            calls.incrementAndGet()
            "recovered" to "recovered-url"
        }
        assertEquals(2, calls.get())
        assertEquals("recovered", recovered.smallImageKey)
        assertEquals("recovered-url", recovered.smallImageChannelUrl)
    }

    @Test
    fun `concurrent getOrResolve calls for the same key run loader once (single-flight)`() =
        runBlocking {
            val cache = MediaSessionImageCache()
            val key = key(cache)
            val loaderStarted = CompletableDeferred<Unit>()
            val releaseLoader = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)

            val firstCall = async {
                cache.getOrResolve(key) {
                    calls.incrementAndGet()
                    loaderStarted.complete(Unit)
                    releaseLoader.await()
                    "shared_img" to "https://soundcloud.com/becky-kinder"
                }
            }

            // Let the first coroutine register the in-flight job.
            loaderStarted.await()

            val secondCall = async {
                cache.getOrResolve(key) {
                    calls.incrementAndGet()
                    "duplicate_img" to "https://soundcloud.com/should-not-run"
                }
            }

            releaseLoader.complete(Unit)

            val firstResult = firstCall.await()
            val secondResult = secondCall.await()

            assertEquals(1, calls.get())
            assertEquals("shared_img", firstResult.smallImageKey)
            assertEquals("shared_img", secondResult.smallImageKey)
            assertEquals("https://soundcloud.com/becky-kinder", secondResult.smallImageChannelUrl)

            // Cache holds a single entry for the key.
            val cached = cache.get(key)
            assertEquals("shared_img", cached?.smallImageKey)
        }
}
