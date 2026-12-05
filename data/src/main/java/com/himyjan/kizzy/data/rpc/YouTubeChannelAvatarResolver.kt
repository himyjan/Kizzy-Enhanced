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

/**
 * Resolves and caches YouTube channel avatar URLs (`yt3.ggpht.com` / `yt3.googleusercontent.com`)
 * with fallback support and safe coroutine cancellation propagation.
 *
 * Positive hits are cached with a TTL so repeated `updatePresenceLocked` / image-cache
 * misses for the same video don't repeatedly hit YouTube endpoints. Transient null
 * results are not cached permanently, allowing retries on later session ticks.
 */
class YouTubeChannelAvatarResolver(
    private val logger: Logger,
    private val client: HttpClient,
    private val cacheTtlMs: Long = 10L * 60L * 1_000L,
    private val maxEntries: Int = 128,
) : Trimable {

    private data class CachedAvatar(val url: String?, val cachedAtMs: Long)

    private val avatarCache = ConcurrentHashMap<String, CachedAvatar>()

    companion object {
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Safari/537.36"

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
     * Android 18 (API 38) calls [android.content.ComponentCallbacks2.onTrimMemory] when the
     * app enters background or the system is under memory pressure. On background/critical
     * levels, clear the avatar cache so resolved YouTube channel avatar URLs are not retained
     * while the process runs as a background foreground service under a cgroup v2 memory limit.
     */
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
                avatarCache.remove(cleanVideoId)
            }
        }

        val resolved = try {
            // 1. Primary path: YouTubeResolver's built-in channel avatar lookup.
            YouTubeResolver.lookupChannelAvatar(cleanVideoId, client)
                ?: resolveFromChannelPage(fallbackChannelUrl)
        } catch (e: CancellationException) {
            // Never swallow coroutine cancellation.
            throw e
        } catch (e: Exception) {
            logger.v("YouTubeAvatar", "Failed to resolve channel avatar for $cleanVideoId: ${e.message}")
            null
        }

        if (resolved != null) {
            putBounded(cleanVideoId, resolved, now)
        }
        logger.v("YouTubeAvatar", "Resolved avatar for videoId=$cleanVideoId -> ${resolved ?: "null"}")
        return resolved
    }

    /** Fallback: fetches the canonical channel URL if available and extracts a `yt3.*` avatar URL. */
    private suspend fun resolveFromChannelPage(channelUrl: String?): String? {
        val targetUrl = channelUrl?.trim()?.takeIf {
            it.startsWith("https://", ignoreCase = true) && !it.contains("/search", ignoreCase = true)
        } ?: return null

        return try {
            val html = client.get(targetUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }.bodyAsText()

            val cleaned = html.replace("\\/", "/").replace("&amp;", "&")
            YouTubeChannelAvatarLookup.AVATAR_URL_REGEX.findAll(cleaned)
                .map { it.value.trimEnd(',', ';', '"', '\'', ')') }
                .firstOrNull { candidate ->
                    // Prefer channel profile/avatar images over banner/header assets.
                    val lower = candidate.lowercase()
                    (!lower.contains("=w") ||
                        lower.contains("s176-") ||
                        lower.contains("s160-") ||
                        lower.contains("s240-") ||
                        lower.contains("s800-") ||
                        lower.contains("c-k-c0x00ffffff-no-rj"))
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
        if (avatarCache.size >= maxEntries) {
            val expiredKeys = avatarCache.entries
                .filter { nowMs - it.value.cachedAtMs > cacheTtlMs }
                .map { it.key }
            expiredKeys.forEach { avatarCache.remove(it) }
            if (avatarCache.size >= maxEntries) {
                avatarCache.keys.firstOrNull()?.let { avatarCache.remove(it) }
            }
        }
        avatarCache[key] = CachedAvatar(url, nowMs)
    }
}
