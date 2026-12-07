package com.himyjan.kizzy.feature_rpc_base.services

import android.content.ComponentCallbacks2
import com.himyjan.kizzy.resources.Trimable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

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
    /**
     * A failed small-image lookup (e.g. a transient avatar resolution error) must
     * not hide the channel icon for the full positive TTL. Misses expire quickly
     * so the next presence tick can retry and show the icon once it resolves.
     */
    private val negativeTtlMs: Long = 15L * 1_000L,
) : Trimable {

    companion object {
        /** Registry of all live cache instances so [App] can trim them all at once. */
        private val instances = ConcurrentHashMap<MediaSessionImageCache, AtomicReference<Boolean>>()

        /** Register an instance so [trimAll] can reach it. */
        fun register(instance: MediaSessionImageCache) {
            instances[instance] = AtomicReference(true)
        }

        /** Unregister when the instance is no longer needed (e.g. service destroyed). */
        fun unregister(instance: MediaSessionImageCache) {
            instances.remove(instance)
        }

        /** Trim every registered cache instance according to [level]. */
        fun trimAll(level: Int) {
            instances.keys.forEach { it.onTrimMemory(level) }
        }
    }

    /**
     * Trim this cache according to system memory level [level].
     *
     * Android 18 (API 38) calls [android.content.ComponentCallbacks2.onTrimMemory] when the
     * app enters background or the system is under memory pressure. On
     * `TRIM_MEMORY_BACKGROUND`, `TRIM_MEMORY_UI_HIDDEN`, `TRIM_MEMORY_RUNNING_CRITICAL`,
     * or `TRIM_MEMORY_COMPLETE`, clear the entire cache so decoded cover art / avatar
     * bitmaps are not retained while the process runs as a background foreground service
     * under a cgroup v2 memory limit.
     */
    override fun onTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            clear()
        } else if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            // Running low: evict expired entries only, keep hot entries for quick resume.
            pruneExpiredLocked(System.currentTimeMillis())
        }
    }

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

    /** A null image result uses the short negative TTL; real URLs use [ttlMs]. */
    private fun isExpired(entry: CachedMediaVisuals, nowMs: Long): Boolean {
        val ttl = if (entry.smallImageKey.isNullOrBlank()) negativeTtlMs else ttlMs
        return nowMs - entry.resolvedAtMs > ttl
    }

    /** Returns non-expired cached visuals for [key], or `null` on miss/expiration. */
    fun get(key: SessionKey, nowMs: Long = System.currentTimeMillis()): CachedMediaVisuals? {
        synchronized(lock) {
            val entry = cache[key] ?: return null
            if (isExpired(entry, nowMs)) {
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
            if (existingCached != null && !isExpired(existingCached, nowMs)) {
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
            // Use the same injected clock for storage and lookups so TTL tests and
            // production share one time base (production nowMs = System.currentTimeMillis()).
            val completedAt = nowMs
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
            if (isExpired(item.value, nowMs)) {
                iterator.remove()
            }
        }
    }
}
