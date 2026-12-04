package com.himyjan.kizzy.feature_rpc_base.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.LinkedHashMap

/**
 * Caches resolved small-image and channel/artist URLs per active media track/session.
 *
 * Entries are keyed by a normalized `(packageName, title, artist, album)` session key,
 * expire after [ttlMs], are evicted LRU-style once [maxEntries] is reached, and
 * concurrent lookups for the same key share a single in-flight [loader] (single-flight
 * deduplication) so repeated `updatePresenceLocked` ticks for the same track do not
 * re-run network/image resolution every 1–2 seconds.
 */
class MediaSessionImageCache(
    private val maxEntries: Int = 64,
    private val ttlMs: Long = 10L * 60L * 1_000L,
) {

    data class CachedMediaVisuals(
        val smallImageKey: String?,
        val smallImageChannelUrl: String?,
        val resolvedAtMs: Long,
    )

    /** Normalized key built from the active media session fields. */
    data class SessionKey(
        val packageName: String,
        val title: String,
        val artist: String,
        val album: String,
    )

    private val lock = Any()

    /** Tracks active in-flight lookups per key so concurrent callers share one job. */
    private val inFlight = HashMap<SessionKey, Deferred<CachedMediaVisuals>>()

    /** Access-ordered LRU cache bounded to [maxEntries]. */
    private val cache = object : LinkedHashMap<SessionKey, CachedMediaVisuals>(
        maxEntries,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<SessionKey, CachedMediaVisuals>?,
        ): Boolean = size > maxEntries
    }

    /**
     * Builds a normalized [SessionKey] from the active media session fields.
     * Returns the same instance for the same `(packageName, title, artist, album)` so
     * cache lookups/insertions line up across track ticks.
     */
    fun keyFor(
        packageName: String?,
        title: String?,
        artist: String?,
        album: String?,
    ): SessionKey = SessionKey(
        packageName = packageName?.trim()?.lowercase().orEmpty(),
        title = title?.trim().orEmpty(),
        artist = artist?.trim().orEmpty(),
        album = album?.trim().orEmpty(),
    )

    /** Returns non-expired cached visuals for [key], or `null` on miss/expiration. */
    fun get(key: SessionKey, nowMs: Long = System.currentTimeMillis()): CachedMediaVisuals? {
        synchronized(lock) {
            val entry = cache[key] ?: return null
            if (nowMs - entry.resolvedAtMs > ttlMs) {
                cache.remove(key)
                return null
            }
            return entry
        }
    }

    /** Stores resolved visuals for [key], evicting expired or oldest entries as needed. */
    fun put(
        key: SessionKey,
        smallImageKey: String?,
        smallImageChannelUrl: String?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            cache[key] = CachedMediaVisuals(
                smallImageKey = smallImageKey,
                smallImageChannelUrl = smallImageChannelUrl,
                resolvedAtMs = nowMs,
            )
        }
    }

    /** Clears cached entries and cancels any active single-flight lookups. */
    fun clear() {
        synchronized(lock) {
            cache.clear()
            inFlight.values.forEach { it.cancel() }
            inFlight.clear()
        }
    }

    /**
     * Returns cached visuals when available; if another caller is already resolving [key],
     * awaits that shared in-flight job instead of running [loader] twice.
     *
     * [CancellationException] propagates to callers and never pollutes the cache. Other
     * [Throwable] failures are completed exceptionally on the shared deferred so awaiters
     * observe them, then the in-flight entry is removed so a later retry can run [loader].
     */
    suspend fun getOrResolve(
        key: SessionKey,
        nowMs: Long = System.currentTimeMillis(),
        loader: suspend () -> Pair<String?, String?>,
    ): CachedMediaVisuals {
        get(key, nowMs)?.let { return it }

        val sharedJob: Deferred<CachedMediaVisuals>
        val isOwner: Boolean

        synchronized(lock) {
            // Re-check cache inside the lock in case another coroutine just populated it.
            val existingCached = cache[key]
            if (existingCached != null && nowMs - existingCached.resolvedAtMs <= ttlMs) {
                return existingCached
            }

            val existingFlight = inFlight[key]
            if (existingFlight != null && existingFlight.isActive) {
                sharedJob = existingFlight
                isOwner = false
            } else {
                val created = CompletableDeferred<CachedMediaVisuals>()
                inFlight[key] = created
                sharedJob = created
                isOwner = true
            }
        }

        if (!isOwner) {
            // Await the owner's in-flight resolution. If this caller is cancelled,
            // await() throws CancellationException without touching the cache.
            return sharedJob.await()
        }

        val ownerDeferred = sharedJob as CompletableDeferred<CachedMediaVisuals>
        return try {
            val (resolvedImage, resolvedChannelUrl) = withContext(Dispatchers.IO) {
                loader()
            }
            val completedAt = System.currentTimeMillis()
            val entry = CachedMediaVisuals(
                smallImageKey = resolvedImage,
                smallImageChannelUrl = resolvedChannelUrl,
                resolvedAtMs = completedAt,
            )
            put(key, entry.smallImageKey, entry.smallImageChannelUrl, completedAt)
            ownerDeferred.complete(entry)
            entry
        } catch (e: CancellationException) {
            ownerDeferred.cancel(e)
            throw e
        } catch (t: Throwable) {
            ownerDeferred.completeExceptionally(t)
            throw t
        } finally {
            synchronized(lock) {
                // Only remove the in-flight entry if it is still ours; a newer lookup
                // may have superseded this key while we were resolving.
                if (inFlight[key] === ownerDeferred) {
                    inFlight.remove(key)
                }
            }
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (nowMs - item.value.resolvedAtMs > ttlMs) {
                iterator.remove()
            }
        }
    }
}
