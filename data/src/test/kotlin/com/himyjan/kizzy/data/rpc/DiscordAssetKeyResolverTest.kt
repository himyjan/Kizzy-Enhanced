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
            val result = resolver.resolve("https://example.com/cover.jpg")
            assertEquals("mp:attachments/100/200/cover.jpg", result)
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

            assertEquals("mp:attachments/100/200/cover.jpg", res1)
            assertEquals("mp:attachments/100/200/cover.jpg", res2)
            assertEquals(1, uploadCount.get())
        }
    }

    @Test
    fun resolveUsesFallbackExternalKeyWhenUploadFails() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = { null },
                resolveExternalKey = { "mp:external/https/example.com/image.png" }
            )
            val result = resolver.resolve("https://example.com/image.png")
            assertEquals("mp:external/https/example.com/image.png", result)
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

            val first = resolver.resolve("https://example.com/art.png")
            assertEquals("mp:attachments/100/200/art1.png", first)

            // Cached call returns same value without incrementing callCount
            val cached = resolver.resolve("https://example.com/art.png")
            assertEquals("mp:attachments/100/200/art1.png", cached)

            // Clear cache and resolve again
            resolver.clearCache()
            val fresh = resolver.resolve("https://example.com/art.png")
            assertEquals("mp:attachments/100/200/art2.png", fresh)
        }
    }
}
