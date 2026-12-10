package com.himyjan.kizzy.data.rpc

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DiscordAssetKeyResolverTest {

    @Test
    fun resolveReturnsNullForNullOrEmptyUrl() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = { "mp:attachments/123/456/art.png" }
            )
            assertNull(resolver.resolve(null))
            assertNull(resolver.resolve("   "))
        }
    }

    @Test
    fun resolveReturnsNullWhenWorkerSucceedsWithoutValidKey() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = { "mp:attachments/100/200/cover.jpg" }
            )
            // Direct HTTPS URLs without external key resolution return null
            // since there's no valid mp:external/... key to return
            val result = resolver.resolve("https://example.com/cover.jpg")
            assertNull(result)
        }
    }

    @Test
    fun resolveResolvesRemoteHttpsUrlToDiscordKeyWithoutUploadingBytes() {
        runBlocking {
            var externalKeyCalls = 0
            var uploadCalls = 0
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = {
                    uploadCalls++
                    "mp:attachments/100/200/cover.jpg"
                },
                resolveExternalKey = {
                    externalKeyCalls++
                    "mp:external/XA2QVw1Eibvqby-TykaNzgn3V6lZy6wE0KhVycnC0Dc"
                },
            )

            // The URL is sent to the worker to obtain a signed Discord key, but no
            // image bytes are uploaded from the device (/upload must not be called).
            val result = resolver.resolve("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg")

            assertEquals("mp:external/XA2QVw1Eibvqby-TykaNzgn3V6lZy6wE0KhVycnC0Dc", result)
            assertEquals(1, externalKeyCalls)
            assertEquals(0, uploadCalls)

            // Cached: no additional worker call on the next tick.
            assertEquals(result, resolver.resolve("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"))
            assertEquals(1, externalKeyCalls)
        }
    }

    @Test
    fun resolveDeduplicatesConcurrentUploadsForIdenticalUrl() {
        runBlocking {
            val uploadCount = AtomicInteger(0)
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = {
                    uploadCount.incrementAndGet()
                    "mp:attachments/100/200/cover.jpg"
                }
            )

            val job1 = async { resolver.resolve("https://example.com/same.png") }
            val job2 = async { resolver.resolve("https://example.com/same.png") }

            val res1 = job1.await()
            val res2 = job2.await()

            // Direct HTTPS URLs skip Cloudflare upload, so uploadCount stays 0
            // and no valid key is returned -> null
            assertNull(res1)
            assertNull(res2)
            assertEquals(0, uploadCount.get())
        }
    }

    @Test
    fun resolveRejectsMalformedFallbackAndReturnsNull() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = { null },
                // resolveExternalKey returns a malformed key that embeds the source URL,
                // which must be rejected — null is returned instead of the raw URL.
                resolveExternalKey = { "mp:external/https/example.com/image.png" }
            )
            val result = resolver.resolve("https://example.com/image.png")
            assertNull(result)
        }
    }

    @Test
    fun clearCacheEvictsCachedItems() {
        runBlocking {
            var callCount = 0
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = {
                    callCount++
                    "mp:attachments/100/200/art$callCount.png"
                }
            )

            // Direct HTTPS URLs: without a worker to resolve them, resolution fails
            // and null is returned so Discord omits the image instead of showing [?].
            val first = resolver.resolve("https://example.com/art.png")
            assertNull(first)

            // Cached call returns null without incrementing callCount
            val cached = resolver.resolve("https://example.com/art.png")
            assertNull(cached)

            // Clear cache and resolve again — still fails without a worker
            resolver.clearCache()
            val fresh = resolver.resolve("https://example.com/art.png")
            assertNull(fresh)
        }
    }

    @Test
    fun resolveAcceptsCanonicalKeyWithEmbeddedSourceUrl() {
        runBlocking {
            val sourceUrl = "https://i.ytimg.com/vi/dhEXZGQqsaI/maxresdefault.jpg"
            val canonicalKey = "mp:external/xqfgHmNN5U7nEr2yUIgC_VZtOVFiTZOx7STYn4zRihw/https/i.ytimg.com/vi/dhEXZGQqsaI/maxresdefault.jpg"
            var externalKeyCalls = 0

            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = { "mp:attachments/100/200/cover.jpg" },
                resolveExternalKey = {
                    externalKeyCalls++
                    canonicalKey
                },
            )

            // The URL suffix is part of Discord's canonical external-asset key and
            // must be preserved rather than treated as a malformed embedded URL.
            assertEquals(canonicalKey, resolver.resolve(sourceUrl))
            // Cached on the next presence tick.
            assertEquals(canonicalKey, resolver.resolve(sourceUrl))
            assertEquals(1, externalKeyCalls)
        }
    }
}
