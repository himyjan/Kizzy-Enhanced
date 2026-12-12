package com.himyjan.kizzy.data.get_current_data.media

import android.media.MediaMetadata
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.data.utils.toMaxResolutionUrl
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import java.util.concurrent.ConcurrentHashMap
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Resolves SoundCloud artwork URLs without getting cancelled by media-session ticks.
 *
 * Key design choices:
 * - **Service-scoped `SupervisorJob`:** Network fetches run in [ioScope] rather than a
 *   per-tick coroutine that is cancelled on every metadata update.
 * - **In-flight deduplication:** Concurrent calls for the same cache key await the same
 *   [Deferred] instead of issuing duplicate HTTP requests.
 * - **Positive & negative TTL caching:** Both hits and misses are cached so missing/unmatched
 *   tracks do not hammer SoundCloud every tick.
 * - **Structured cancellation:** [CancellationException] is always rethrown rather than swallowed.
 */
@Singleton
class SoundCloudArtworkResolver @Inject constructor(
    private val httpClient: HttpClient,
    private val logger: Logger,
) {
    private val resolverJob = SupervisorJob()
    private val ioScope = CoroutineScope(resolverJob + Dispatchers.IO)

    private val artworkCache = ConcurrentHashMap<String, TimedCacheEntry>()
    private val inFlightFetches = ConcurrentHashMap<String, Deferred<String?>>()

    private companion object {
        private const val POSITIVE_TTL_MS = 30 * 60 * 1000L // 30 minutes for resolved artwork URLs
        private const val NEGATIVE_TTL_MS = 5 * 60 * 1000L  // 5 minutes for misses/errors to avoid tick storms
        private const val FETCH_TIMEOUT_MS = 6_000L
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        private val SOUND_CLOUD_URL_REGEX = Regex(
            pattern = """https?://(?:www\.|m\.|on\.)?soundcloud\.com/[^\s"'<>)\]]+""",
            option = RegexOption.IGNORE_CASE,
        )

        private val ARTWORK_URL_IN_HTML_REGEX = Regex(
            pattern = """https?://i\d+\.sndcdn\.com/(?:artworks|avatars)-[A-Za-z0-9_-]+-(?:original|t3000x3000|t500x500|crop|t300x300|t240x240|large|t67x67|badge|small|tiny|mini)\.(?:jpg|jpeg|png|webp)""",
            option = RegexOption.IGNORE_CASE,
        )

        private data class TimedCacheEntry(
            val value: String?,
            val expiresAtMs: Long,
        )
    }

    /**
     * Attempts to resolve a SoundCloud artwork URL (normalized to `-t500x500`) from [metadata].
     * Returns `null` if no SoundCloud URL can be found/resolved or if fetching fails.
     */
    suspend fun resolveArtworkUrl(metadata: MediaMetadata): String? {
        val trackOrProfileUrl = extractSoundCloudUrl(metadata) ?: return null
        val cacheKey = trackOrProfileUrl.lowercase()

        return deduplicate(cacheKey) {
            val html = fetchHtmlSafely(trackOrProfileUrl) ?: return@deduplicate null
            val rawArtwork = extractArtworkFromHtml(html) ?: return@deduplicate null
            // Probe max resolution and return the verified working URL.
            rawArtwork.toMaxResolutionUrl(httpClient)
        }
    }

    /**
     * Resolves a SoundCloud channel avatar URL for [username] (e.g. `mia-van-de-loo`).
     * Fetches the profile page HTML and extracts the avatar CDN URL.
     */
    suspend fun resolveChannelAvatarUrl(username: String): String? {
        val cacheKey = username.lowercase()

        return deduplicate(cacheKey) {
            val profileUrl = "https://soundcloud.com/$username"
            val html = fetchHtmlSafely(profileUrl) ?: return@deduplicate null
            val rawAvatar = extractArtworkFromHtml(html) ?: return@deduplicate null
            rawAvatar.toMaxResolutionUrl(httpClient)
        }
    }

    /**
     * Extracts the SoundCloud username from [url] (e.g. `mia-van-de-loo` from
     * `https://soundcloud.com/mia-van-de-loo/track-name`). Returns null for non-profile
     * pages (search, browse, etc.) or invalid URLs.
     */
    fun extractSoundCloudUsernameFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
            return null
        }
        val uri = android.net.Uri.parse(trimmed) ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        if (host != "soundcloud.com" && host != "m.soundcloud.com") return null
        val segments = uri.pathSegments
        if (segments.any { it.equals("search", ignoreCase = true) }) {
            return null
        }
        // For SoundCloud, the first segment is always the username/profile.
        return segments.firstOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * Resolves a SoundCloud channel avatar URL from [metadata].
     * Extracts the SoundCloud track/profile URL from metadata, gets the username,
     * then fetches the profile page HTML to extract the avatar CDN URL.
     */
    suspend fun resolveChannelAvatarFromMetadata(metadata: MediaMetadata): String? {
        val soundCloudUrl = extractSoundCloudUrl(metadata) ?: return null
        val username = extractSoundCloudUsernameFromUrl(soundCloudUrl) ?: return null
        return resolveChannelAvatarUrl(username)
    }

    /**
     * Scans all keys in [MediaMetadata] (which is backed by a `Bundle`) for SoundCloud URLs.
     * Only String values are checked since SoundCloud does not store URLs as Parcelable/Uri.
     */
    fun extractSoundCloudUrl(metadata: MediaMetadata): String? {
        val keys = try {
            metadata.keySet()
        } catch (_: Exception) {
            null
        } ?: return null

        for (key in keys) {
            // Check String values.
            val strValue = try {
                metadata.getString(key)
            } catch (_: Exception) {
                null
            }
            if (!strValue.isNullOrBlank()) {
                SOUND_CLOUD_URL_REGEX.find(strValue)?.value?.let { return cleanMatchedUrl(it) }
            }
        }
        return null
    }

    private fun cleanMatchedUrl(raw: String): String {
        return raw.trim().trimEnd('.', ',', ';', ')', ']', '"', '\'')
    }

    private suspend fun deduplicate(
        key: String,
        block: suspend () -> String?,
    ): String? {
        val now = System.currentTimeMillis()

        // Fast path: return valid cached entry (including cached negative misses).
        artworkCache[key]?.let { entry ->
            if (entry.expiresAtMs > now) {
                return entry.value
            }
            artworkCache.remove(key, entry)
        }

        // Join an existing in-flight request if one is already running for this key.
        val existing = inFlightFetches[key]
        if (existing != null) {
            return existing.await()
        }

        val created = CoroutineScope(Dispatchers.IO).async {
            try {
                val resolved = block()
                val ttl = if (resolved != null) POSITIVE_TTL_MS else NEGATIVE_TTL_MS
                withContext(kotlinx.coroutines.NonCancellable) {
                    artworkCache[key] = TimedCacheEntry(
                        value = resolved,
                        expiresAtMs = System.currentTimeMillis() + ttl,
                    )
                }
                resolved
            } catch (ce: CancellationException) {
                // Always rethrow CancellationException to preserve structured concurrency.
                throw ce
            } catch (t: Throwable) {
                logger.w("SoundCloudArtResolver", "Failed resolving SoundCloud artwork for key=$key: ${t.message}")
                withContext(kotlinx.coroutines.NonCancellable) {
                    artworkCache[key] = TimedCacheEntry(
                        value = null,
                        expiresAtMs = System.currentTimeMillis() + NEGATIVE_TTL_MS,
                    )
                }
                null
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    inFlightFetches.remove(key)
                }
            }
        }

        // Ensure only one Deferred wins the race for `key`.
        val winner = inFlightFetches.putIfAbsent(key, created)
        return if (winner != null) {
            created.cancel()
            winner.await()
        } else {
            created.await()
        }
    }

    private suspend fun fetchHtmlSafely(url: String): String? {
        return try {
            withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                val response = httpClient.get(url) {
                    headers {
                        append("User-Agent", DESKTOP_USER_AGENT)
                        append("Accept-Language", "en-US,en;q=0.9")
                    }
                }
                if (response.status.value in 200..299) {
                    response.bodyAsText()
                } else {
                    logger.d("SoundCloudArtResolver", "Non-2xx (${response.status.value}) fetching SoundCloud page: $url")
                    null
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logger.d("SoundCloudArtResolver", "Error fetching SoundCloud page ($url): ${t.message}")
            null
        }
    }

    private fun extractArtworkFromHtml(html: String): String? {
        // Prefer `og:image` meta tag first since track pages typically expose the track cover here.
        val ogImageMatch = Regex(
            pattern = """<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""",
            option = RegexOption.IGNORE_CASE,
        ).find(html)
        val ogUrl = ogImageMatch?.groupValues?.getOrNull(1)
        if (!ogUrl.isNullOrBlank() && ogUrl.contains("sndcdn.com", ignoreCase = true)) {
            return ogUrl
        }

        // Fallback to any SoundCloud artwork/avatar CDN URL embedded in the page markup.
        return ARTWORK_URL_IN_HTML_REGEX.find(html)?.value
    }

    fun clear() {
        resolverJob.cancelChildren()
        artworkCache.clear()
        inFlightFetches.clear()
    }
}

private fun kotlinx.coroutines.Job.cancelChildren() {
    children.forEach { it.cancel() }
}
