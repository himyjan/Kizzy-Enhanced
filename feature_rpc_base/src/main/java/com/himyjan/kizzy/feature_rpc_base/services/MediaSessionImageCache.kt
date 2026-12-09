package com.himyjan.kizzy.feature_rpc_base.services

import android.content.ComponentCallbacks2
import com.himyjan.kizzy.resources.Trimable
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Thread-safe, LRU, TTL-aware single-flight cache for resolved small-image keys
 * and channel/artist URLs keyed by `(packageName, title, artist, album)`.
 *
 * Prevents repeated network/avatar resolution on every presence/timeline tick while
 * ensuring transient failures (null image keys) expire quickly so retries can succeed.
 */
class MediaSessionImageCache(
    private val maxEntries: Int = 64,
    private val ttlMs: Long = 10L * 60L * 1_000L,
    private val negativeTtlMs: Long = 15L * 1_000L,
) : Trimable {

    companion object {
        // Tracks live cache instances weakly/explicitly via AtomicReference flags so
        // global memory trim events can clean up without retaining stale references.
        private val instances = ConcurrentHashMap<MediaSessionImageCache, AtomicReference<Boolean>>()

        fun register(instance: MediaSessionImageCache) {
            instances[instance] = AtomicReference(true)
        }

        fun unregister(instance: MediaSessionImageCache) {
            instances.remove(instance)?.set(false)
        }

        fun trimAll(level: Int) {
            instances.forEach { (cache, active) ->
                if (active.get()) {
                    cache.onTrimMemory(level)
                }
            }
        }
    }

    data class CachedMediaVisuals(
        val smallImageKey: String?,
        val smallImageChannelUrl: String?,
        val resolvedAtMs: Long,
    )

    data class SessionKey(
        val packageName: String,
        val title: String,
        val artist: String,
        val album: String,
    )

    private val lock = Any()
    private val inFlight = HashMap<SessionKey, Deferred<CachedMediaVisuals>>()

    // Access-ordered LRU cache bounded by `maxEntries`.
    private val cache = object : LinkedHashMap<SessionKey, CachedMediaVisuals>(
        maxEntries.coerceAtLeast(1),
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<SessionKey, CachedMediaVisuals>?,
        ): Boolean = size > maxEntries.coerceAtLeast(1)
    }

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        val shouldClearAll = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE

        if (shouldClearAll) {
            clear()
        } else if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            synchronized(lock) {
                pruneExpiredLocked(System.currentTimeMillis())
            }
        }
    }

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

    private fun isExpired(entry: CachedMediaVisuals, nowMs: Long): Boolean {
        val effectiveTtl = if (entry.smallImageKey.isNullOrBlank()) negativeTtlMs else ttlMs
        return (nowMs - entry.resolvedAtMs) > effectiveTtl
    }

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

    fun clear() {
        synchronized(lock) {
            cache.clear()
            inFlight.values.forEach { it.cancel() }
            inFlight.clear()
        }
    }

    /**
     * Returns a cached entry if fresh, joins an active in-flight lookup for the same [key],
     * or runs [loader] on [Dispatchers.IO] as the single-flight owner.
     */
    suspend fun getOrResolve(
        key: SessionKey,
        nowMs: Long = System.currentTimeMillis(),
        loader: suspend () -> Pair<String?, String?>,
    ): CachedMediaVisuals {
        get(key, nowMs)?.let { return it }

        val sharedDeferred: CompletableDeferred<CachedMediaVisuals>
        val isOwner: Boolean

        synchronized(lock) {
            val cached = cache[key]
            if (cached != null && !isExpired(cached, nowMs)) {
                return cached
            }

            val activeFlight = inFlight[key]
            if (activeFlight != null && activeFlight.isActive) {
                @Suppress("UNCHECKED_CAST")
                sharedDeferred = activeFlight as CompletableDeferred<CachedMediaVisuals>
                isOwner = false
            } else {
                val created = CompletableDeferred<CachedMediaVisuals>()
                inFlight[key] = created
                sharedDeferred = created
                isOwner = true
            }
        }

        if (!isOwner) {
            // Await owner completion; if this caller is cancelled, rethrow CancellationException
            // without cancelling the shared lookup for other active callers.
            return sharedDeferred.await()
        }

        return try {
            val (imageKey, channelUrl) = withContext(Dispatchers.IO) {
                loader()
            }
            val entry = CachedMediaVisuals(
                smallImageKey = imageKey,
                smallImageChannelUrl = channelUrl,
                resolvedAtMs = nowMs,
            )
            put(key, entry.smallImageKey, entry.smallImageChannelUrl, nowMs)
            sharedDeferred.complete(entry)
            entry
        } catch (e: CancellationException) {
            sharedDeferred.cancel(e)
            throw e
        } catch (t: Throwable) {
            sharedDeferred.completeExceptionally(t)
            throw t
        } finally {
            synchronized(lock) {
                if (inFlight[key] === sharedDeferred) {
                    inFlight.remove(key)
                }
            }
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (isExpired(entry.value, nowMs)) {
                iterator.remove()
            }
        }
    }
}