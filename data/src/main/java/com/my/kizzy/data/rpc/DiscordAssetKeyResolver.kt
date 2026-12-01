/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2026
 * *  * DiscordAssetKeyResolver.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.data.rpc

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Bounded JVM-safe LRU cache utilizing [LinkedHashMap] with access-order eviction.
 */
private class BoundedLruCache<K, V>(private val maxSize: Int) {
    private val map = object : LinkedHashMap<K, V>(maxSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
            return size > maxSize
        }
    }

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V): V? = map.put(key, value)

    @Synchronized
    fun remove(key: K): V? = map.remove(key)

    @Synchronized
    fun evictAll() {
        map.clear()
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
     * Resolves [sourceUrl] to a validated `mp:attachments/...` key, falling back to
     * `mp:external/...` (if available) or `null` on timeout/failure.
     */
    suspend fun resolve(sourceUrl: String?): String? {
        val normalizedUrl = sourceUrl?.trim().orEmpty()
        if (normalizedUrl.isEmpty()) return null

        // 1. Fast path: return cached attachment key if already resolved.
        cache.get(normalizedUrl)?.let { cached ->
            normalizeAttachmentKey(cached, normalizedUrl)?.let { return it }
            cache.remove(normalizedUrl)
        }

        // 2. Deduplicate concurrent uploads for the exact same normalized source URL.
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

        // 3. Fallback path: use mp:external/... if provided and valid, otherwise null.
        val fallback = resolveExternalKey?.invoke(normalizedUrl)
        return normalizeExternalKey(fallback, normalizedUrl)
    }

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
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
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
        // Reject malformed keys that have the raw source URL appended or lack mp:attachments/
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
