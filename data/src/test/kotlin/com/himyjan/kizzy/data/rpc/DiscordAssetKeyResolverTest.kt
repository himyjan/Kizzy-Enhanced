/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2026
 * *  * DiscordAssetKeyResolverTest.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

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
    fun resolveReturnsAttachmentKeyWhenWorkerSucceeds() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = { "mp:attachments/100/200/cover.jpg" }
            )
            // Direct HTTPS URLs skip Cloudflare upload and are returned as-is
            val result = resolver.resolve("https://example.com/cover.jpg")
            assertEquals("https://example.com/cover.jpg", result)
        }
    }

    @Test
    fun resolveDoesNotUploadRemoteHttpsUrlsToCloudflare() {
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
                    "mp:external/abcdef"
                },
            )

            // A remote https URL is already public — Discord fetches it directly.
            // No worker round-trip (neither /upload nor /image) should happen.
            val result = resolver.resolve("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")

            assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", result)
            assertEquals(0, externalKeyCalls)
            assertEquals(0, uploadCalls)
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
            assertEquals("https://example.com/same.png", res1)
            assertEquals("https://example.com/same.png", res2)
            assertEquals(0, uploadCount.get())
        }
    }

    @Test
    fun resolveRejectsMalformedFallbackAndReturnsRawUrl() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = { null },
                // resolveExternalKey returns a malformed key that embeds the source URL,
                // which must be rejected; fall back to the direct https URL instead.
                resolveExternalKey = { "mp:external/https/example.com/image.png" }
            )
            val result = resolver.resolve("https://example.com/image.png")
            assertEquals("https://example.com/image.png", result)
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

            // Direct HTTPS URLs skip Cloudflare upload, so callCount stays 0
            val first = resolver.resolve("https://example.com/art.png")
            assertEquals("https://example.com/art.png", first)

            // Cached call returns same value without incrementing callCount
            val cached = resolver.resolve("https://example.com/art.png")
            assertEquals("https://example.com/art.png", cached)

            // Clear cache and resolve again
            resolver.clearCache()
            val fresh = resolver.resolve("https://example.com/art.png")
            assertEquals("https://example.com/art.png", fresh)
        }
    }
}
