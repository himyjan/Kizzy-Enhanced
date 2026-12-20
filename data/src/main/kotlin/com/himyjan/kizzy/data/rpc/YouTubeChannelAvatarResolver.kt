package com.himyjan.kizzy.data.rpc

import android.content.ComponentCallbacks2
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.resources.Trimable
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * Resolves and caches YouTube channel avatar URLs (`yt3.ggpht.com` / `yt3.googleusercontent.com`)
 * with fallback support, single-flight deduplication, and safe coroutine cancellation propagation.
 *
 * Positive hits are cached with a TTL so repeated `updatePresenceLocked` / image-cache
 * misses for the same video don't repeatedly hit YouTube endpoints. Transient null
 * results are not cached permanently, allowing retries on later session ticks.
 */
class YouTubeChannelAvatarResolver(
    private val logger: Logger,
    private val client: HttpClient,
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) : Trimable {

    private data class CachedAvatar(val url: String?, val cachedAtMs: Long)

    private val avatarCache = ConcurrentHashMap<String, CachedAvatar>()
    private val inFlightLookups = ConcurrentHashMap<String, Deferred<String?>>()

    /** Per-video failure cooldown: a single track must not fire bursts of failing
     * InnerTube/channel requests when DNS or YouTube returns 400/UnknownHostException. */
    private val failureCooldownUntilByVideoId = ConcurrentHashMap<String, Long>()

    companion object {
        private const val DEFAULT_CACHE_TTL_MS = 10L * 60L * 1_000L
        private const val DEFAULT_MAX_ENTRIES = 128
        private const val FAILURE_COOLDOWN_MS = 60_000L

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Safari/537.36"

        private val TRAILING_PUNCTUATION = charArrayOf(',', ';', '"', '\'', ')')

        /** Registry of all live [YouTubeChannelAvatarResolver] instances for trim-all. */
        private val instances = ConcurrentHashMap<YouTubeChannelAvatarResolver, AtomicReference<Boolean>>()

        /** Register an instance so [trimAll] can reach it. */
        fun register(instance: YouTubeChannelAvatarResolver) {
            instances[instance] = AtomicReference(true)
        }

        /** Unregister when the instance is no longer needed. */
        fun unregister(instance: YouTubeChannelAvatarResolver) {
            instances.remove(instance)
        }

        /** Trim every registered cache instance according to [level]. */
        fun trimAll(level: Int) {
            instances.keys.forEach { it.onTrimMemory(level) }
        }
    }

    /**
     * Trim this avatar cache according to system memory level [level].
     *
     * Clears cached avatar URLs when the app enters background or experiences memory
     * pressure so the foreground service stays lean under cgroup v2 memory limits.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            avatarCache.clear()
        }
    }

    /**
     * Resolves a channel avatar URL for [videoId], using [fallbackChannelUrl] if
     * `YouTubeResolver.lookupChannelAvatar(videoId)` returns `null`.
     * Coalesces concurrent requests for the same [videoId] into a single lookup.
     */
    suspend fun resolveAvatarUrl(
        videoId: String,
        fallbackChannelUrl: String? = null,
    ): String? {
        val cleanVideoId = videoId.trim()
        if (!YouTubeResolver.isValidVideoId(cleanVideoId)) return null

        val now = System.currentTimeMillis()
        avatarCache[cleanVideoId]?.let { entry ->
            if (now - entry.cachedAtMs <= cacheTtlMs) {
                logger.v("YouTubeAvatar", "Cache hit for videoId=$cleanVideoId -> ${entry.url ?: "null"}")
                return entry.url
            } else {
                avatarCache.remove(cleanVideoId, entry)
            }
        }

        val cooldownUntil = failureCooldownUntilByVideoId[cleanVideoId] ?: 0L
        if (now < cooldownUntil) {
            // Stale-on-error: keep the last avatar instead of retrying a failing host.
            logger.v("YouTubeAvatar", "Cooling down failed lookup for videoId=$cleanVideoId")
            return avatarCache[cleanVideoId]?.url
        }

        inFlightLookups[cleanVideoId]?.let { return it.await() }

        val deferred = CompletableDeferred<String?>()
        val raced = inFlightLookups.putIfAbsent(cleanVideoId, deferred)
        if (raced != null) return raced.await()

        return try {
            val resolved = try {
                // 1. Primary path: YouTubeResolver's built-in channel avatar lookup.
                YouTubeResolver.lookupChannelAvatar(cleanVideoId, client)
                    ?: resolveFromChannelPage(fallbackChannelUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.v("YouTubeAvatar", "Failed to resolve channel avatar for $cleanVideoId: ${e.message}")
                null
            }

            if (resolved != null) {
                failureCooldownUntilByVideoId.remove(cleanVideoId)
                putBounded(cleanVideoId, resolved, System.currentTimeMillis())
            } else {
                // One failed lookup per track for a short window, even when several
                // services/poll ticks ask for the same video concurrently.
                failureCooldownUntilByVideoId[cleanVideoId] =
                    System.currentTimeMillis() + FAILURE_COOLDOWN_MS
            }
            logger.v("YouTubeAvatar", "Resolved avatar for videoId=$cleanVideoId -> ${resolved ?: "null"}")
            deferred.complete(resolved)
            resolved
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            deferred.complete(null)
            null
        } finally {
            inFlightLookups.remove(cleanVideoId, deferred)
        }
    }

    /** Fallback: fetches the canonical channel URL if available and extracts a `yt3.*` avatar URL. */
    private suspend fun resolveFromChannelPage(channelUrl: String?): String? {
        val targetUrl = channelUrl?.trim()?.takeIf {
            it.startsWith("https://", ignoreCase = true) && !it.contains("/search", ignoreCase = true)
        } ?: return null

        return try {
            val response = client.get(targetUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }
            if (response.status.value !in 200..299) return null

            val html = response.bodyAsText()
            val cleaned = html.replace("\\/", "/").replace("&amp;", "&")
            YouTubeChannelAvatarLookup.AVATAR_URL_REGEX.findAll(cleaned)
                .map { it.value.trimEnd(*TRAILING_PUNCTUATION) }
                .firstOrNull { candidate ->
                    val lower = candidate.lowercase()
                    !lower.contains("=w") ||
                        lower.contains("s176-") ||
                        lower.contains("s160-") ||
                        lower.contains("s240-") ||
                        lower.contains("s800-") ||
                        lower.contains("c-k-c0x00ffffff-no-rj")
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("YouTubeAvatar", "Channel page fallback failed for $targetUrl: ${e.message}")
            null
        }
    }

    /** Clears all cached YouTube channel avatars. */
    fun clear() {
        avatarCache.clear()
    }

    private fun putBounded(key: String, url: String, nowMs: Long) {
        val safeMax = maxEntries.coerceAtLeast(1)
        if (avatarCache.size >= safeMax) {
            val expiredKeys = avatarCache.entries
                .filter { nowMs - it.value.cachedAtMs > cacheTtlMs }
                .map { it.key }
            expiredKeys.forEach { avatarCache.remove(it) }
            while (avatarCache.size >= safeMax) {
                val oldestKey = avatarCache.entries.minByOrNull { it.value.cachedAtMs }?.key ?: break
                avatarCache.remove(oldestKey)
            }
        }
        avatarCache[key] = CachedAvatar(url, nowMs)
    }
}