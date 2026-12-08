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

import android.content.ComponentCallbacks2
import com.himyjan.kizzy.data.utils.isValidAttachmentAssetKey
import com.himyjan.kizzy.resources.Trimable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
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

    /**
     * Trim this cache according to system memory level [level].
     *
     * On `TRIM_MEMORY_BACKGROUND`, `TRIM_MEMORY_UI_HIDDEN`, `TRIM_MEMORY_COMPLETE`,
     * or `TRIM_MEMORY_RUNNING_CRITICAL`, clear the entire cache so resolved Discord
     * asset keys are not retained while the process runs as a background foreground
     * service under a cgroup v2 memory limit (Android 18 / API 38).
     *
     * On `TRIM_MEMORY_RUNNING_LOW`, do nothing — resolved asset keys are small strings
     * and cheap to keep; evicting them would only force re-resolution on resume.
     */
    fun trimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            evictAll()
        }
    }
}

/**
 * Registry of all [DiscordAssetKeyResolver] instances so [App] can trim them all at once
 * via [ComponentCallbacks2.onTrimMemory].
 */
private val assetKeyResolverInstances = ConcurrentHashMap<DiscordAssetKeyResolver, AtomicReference<Boolean>>()

/** Register an instance so [trimAllAssetKeyResolvers] can reach it. */
fun registerAssetKeyResolver(instance: DiscordAssetKeyResolver) {
    assetKeyResolverInstances[instance] = AtomicReference(true)
}

/** Unregister when the instance is no longer needed. */
fun unregisterAssetKeyResolver(instance: DiscordAssetKeyResolver) {
    assetKeyResolverInstances.remove(instance)
}

/** Trim every registered [DiscordAssetKeyResolver] instance according to [level]. */
fun trimAllAssetKeyResolvers(level: Int) {
    assetKeyResolverInstances.keys.forEach { it.onTrimMemory(level) }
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
) : Trimable {
    private val cache = BoundedLruCache<String, String>(maxCacheEntries)
    private val mutex = Mutex()
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

    /**
     * Resolves [sourceUrl] to a Discord-usable asset reference.
     *
     * Public `http(s)://` URLs (YouTube thumbnails, Play Store icons, channel
     * avatars) are the *source* — the image is never decoded or uploaded from the
     * device. They are resolved once through the worker's `/image` endpoint to a
     * signed `mp:external/<id>/...` key, which is what Discord's media proxy needs
     * to actually render the asset. The result is cached, so the worker is called
     * at most once per URL instead of on every presence tick.
     *
     * Local bitmaps / `content://` / `file://` sources still use the Cloudflare
     * `/upload` endpoint because they have no public URL.
     */
    suspend fun resolve(sourceUrl: String?): String? {
        val normalizedUrl = sourceUrl?.trim().orEmpty()
        if (normalizedUrl.isEmpty()) return null

        val isRemoteUrl = normalizedUrl.startsWith("http://", ignoreCase = true) ||
            normalizedUrl.startsWith("https://", ignoreCase = true)

        // 1. Fast path: return cached key if already resolved.
        cache.get(normalizedUrl)?.let { cached ->
            if (isRemoteUrl) {
                if (normalizeCachedKey(cached, normalizedUrl) != null) return cached
                // Any cached value that isn't a valid mp:external/... key means a
                // previous resolution failed (raw URL was stored as fallback). Evict
                // it and re-resolve so Discord never receives a broken key.
                cache.remove(normalizedUrl)
            } else {
                normalizeCachedKey(cached, normalizedUrl)?.let { return it }
            }
        }

        // 2. Remote URLs: resolve to a signed Discord asset key via the worker.
        //    No image bytes leave the device — only the URL string is sent.
        if (isRemoteUrl) {
            val key = resolveExternalKey?.invoke(normalizedUrl)
                ?.let { normalizeExternalKey(it, normalizedUrl) }
            if (key != null) {
                cache.put(normalizedUrl, key)
                return key
            }
            // Discord + Cloudflare both failed: do not cache the raw URL as a key.
            // Returning null lets the caller omit the image instead of sending a broken
            // https:// string that Discord renders as [?].
            return null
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

    /**
     * Trim the asset key cache according to system memory level [level].
     *
     * On background/critical levels, clears the resolved asset key cache so entries
     * are not retained while the process runs as a background foreground service under
     * cgroup v2 memory limit (Android 18 / API 38).
     */
    override fun onTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            cache.evictAll()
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
        return normalizeCachedKey(rawKey, sourceUrl)
    }

    /**
     * Validates a resolved key read from the cache.
     *
     * Accepts both `mp:attachments/...` (Cloudflare uploads) and `mp:external/...`
     * (worker external-asset keys). Rejects malformed keys that embed the raw source
     * URL or lack a valid `mp:` prefix, so Discord never receives an invalid reference.
     */
    private fun normalizeCachedKey(raw: String?, sourceUrl: String): String? {
        // Keep the signed CDN query params: Discord needs them to resolve the
        // attachment. Earlier placeholder images were caused by stripping them.
        val key = raw?.trim().orEmpty()
        if (key.isEmpty()) return null
        // Reject malformed keys that embed the raw source URL (http://, https://,
        // or single-slash http:/, https:/ variants without a colon).
        if (key.contains("http:/", ignoreCase = true) ||
            key.contains("https:/", ignoreCase = true) ||
            key.contains("http/", ignoreCase = true) ||
            key.contains("https/", ignoreCase = true) ||
            key.contains(sourceUrl, ignoreCase = true)
        ) {
            return null
        }
        return if (key.startsWith("mp:attachments/") || key.startsWith("mp:external/")) key else null
    }

    private fun normalizeExternalKey(raw: String?, sourceUrl: String): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        // Attachment keys must keep their signed query string (`?ex=...&is=...&hm=...`);
        // Discord uses it to fetch the attachment. Only the path is inspected below.
        if (trimmed.startsWith("mp:attachments/", ignoreCase = true)) {
            if (trimmed.contains(sourceUrl, ignoreCase = true)) return null
            return trimmed.takeIf(::isValidAttachmentAssetKey)
        }

        val key = trimmed.substringBefore('?')
        // Reject malformed keys that embed the raw source URL (http://, https://,
        // or single-slash http:/, https:/ variants without a colon).
        if (key.contains("http:/", ignoreCase = true) ||
            key.contains("https:/", ignoreCase = true) ||
            key.contains("http/", ignoreCase = true) ||
            key.contains("https/", ignoreCase = true) ||
            key.contains(sourceUrl, ignoreCase = true)
        ) {
            return null
        }
        return if (key.startsWith("mp:external/")) key else null
    }
}