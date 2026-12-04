/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * SecurePrefs.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A pure-Kotlin/JVM bounded LRU cache.
 *
 * Uses an access-ordered [LinkedHashMap] for eviction and synchronized blocks for
 * thread safety, so it can be used in plain JVM unit tests without Robolectric
 * or Android framework stubs.
 */
private class BoundedLruCache<K, V>(private val maxSize: Int) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)

    fun get(key: K): V? = synchronized(map) { map[key] }

    fun put(key: K, value: V) = synchronized(map) {
        map[key] = value
        evictIfNeeded()
    }

    fun remove(key: K) = synchronized(map) { map.remove(key) }

    fun evictAll() = synchronized(map) { map.clear() }

    private fun evictIfNeeded() {
        if (maxSize <= 0) {
            map.clear()
            return
        }
        while (map.size > maxSize) {
            val eldestKey = map.entries.first().key
            map.remove(eldestKey)
        }
    }
}

/**
 * Resolves source image URLs into Discord asset keys.
 *
 * Uses a bounded LRU cache, single-flight deduplication, a hard upload timeout,
 * strict key validation, and a graceful fallback so a slow/failing worker never
 * blocks a presence send.
 */
class DiscordAssetKeyResolver(
    maxCacheEntries: Int = 128,
    private val uploadTimeoutMs: Long = 5_000L,
    private val uploadToWorker: suspend (sourceUrl: String) -> String?,
    private val resolveExternalKey: (suspend (sourceUrl: String) -> String?)? = null,
) {
    private val cache = BoundedLruCache<String, String>(maxCacheEntries)
    private val mutex = Mutex()
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

    /**
     * Resolves [sourceUrl] to a Discord-usable asset reference.
     *
     * Direct HTTP(S) image URLs are passed through (or resolved via external key) without
     * mandatory Cloudflare upload — Discord accepts direct https:// image URLs in activity
     * assets. Cloudflare upload is only used for non-HTTP sources or when the backend
     * needs to proxy/fetch the image.
     *
     * Falls back to `mp:external/...` (if available) or `null` on timeout/failure.
     */
    suspend fun resolve(sourceUrl: String?): String? {
        val normalizedUrl = sourceUrl?.trim().orEmpty()
        if (normalizedUrl.isEmpty()) return null

        // 1. Fast path: return cached attachment key if already resolved.
        cache.get(normalizedUrl)?.let { cached ->
            normalizeAttachmentKey(cached, normalizedUrl)?.let { return it }
            cache.remove(normalizedUrl)
        }

        // 2. Direct HTTP(S) URLs: skip Cloudflare upload, try external key resolution,
        //    fall back to returning the URL as-is (Discord accepts direct https:// URLs).
        if (normalizedUrl.startsWith("http://", ignoreCase = true) ||
            normalizedUrl.startsWith("https://", ignoreCase = true)
        ) {
            val fallback = resolveExternalKey?.invoke(normalizedUrl)
            val externalResult = normalizeExternalKey(fallback, normalizedUrl)
            val result = externalResult ?: normalizedUrl
            cache.put(normalizedUrl, result)
            return result
        }

        // 3. Deduplicate concurrent uploads for non-HTTP sources via Cloudflare worker.
        val deferred = coroutineScope {
            var createdHere = false
            val job = mutex.withLock {
                inFlight[normalizedUrl] ?: async {
                    createdHere = true
                    uploadWithTimeout(normalizedUrl)
                }.also { inFlight[normalizedUrl] = it }
            }

            try {
                job.await()
            } finally {
                if (createdHere) {
                    mutex.withLock {
                        if (inFlight[normalizedUrl] === job) {
                            inFlight.remove(normalizedUrl)
                        }
                    }
                }
            }
        }

        if (deferred != null) {
            cache.put(normalizedUrl, deferred)
            return deferred
        }

        // 4. Fallback path: use mp:external/... if provided and valid, otherwise null.
        val fallback2 = resolveExternalKey?.invoke(normalizedUrl)
        return normalizeExternalKey(fallback2, normalizedUrl)
    }

    /** Clears both the resolved attachment cache and any in-flight upload futures. */
    suspend fun clearCache() {
        mutex.withLock {
            cache.evictAll()
            inFlight.clear()
        }
    }

    private suspend fun uploadWithTimeout(sourceUrl: String): String? {
        val rawKey = withTimeoutOrNull(uploadTimeoutMs) {
            try {
                uploadToWorker(sourceUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } ?: return null
        return normalizeAttachmentKey(rawKey, sourceUrl)
    }

    private fun normalizeAttachmentKey(raw: String?, sourceUrl: String): String? {
        // Keep the signed CDN query params: Discord needs them to resolve the
        // attachment. Earlier placeholder images were caused by stripping them.
        val key = raw?.trim().orEmpty()
        if (key.isEmpty()) return null
        // Reject malformed keys that have the raw source URL appended or lack mp:attachments/.
        if (key.contains("http://", ignoreCase = true) ||
            key.contains("https://", ignoreCase = true) ||
            key.contains(sourceUrl, ignoreCase = true)
        ) {
            return null
        }
        return if (key.startsWith("mp:attachments/")) key else null
    }

    private fun normalizeExternalKey(raw: String?, sourceUrl: String): String? {
        val key = raw?.trim()?.substringBefore('?').orEmpty()
        if (key.isEmpty()) return null
        if (key.contains("http://", ignoreCase = true) ||
            key.contains("https://", ignoreCase = true) ||
            key.contains(sourceUrl, ignoreCase = true)
        ) {
            return null
        }
        return if (key.startsWith("mp:external/")) key else null
    }
}