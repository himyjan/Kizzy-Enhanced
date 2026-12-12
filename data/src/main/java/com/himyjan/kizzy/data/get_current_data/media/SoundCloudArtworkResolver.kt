package com.himyjan.kizzy.data.get_current_data.media

import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.utils.toMaxResolutionUrl
import com.himyjan.kizzy.domain.interfaces.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "SoundCloudArtHelper"

private const val POSITIVE_TTL_MS = 30 * 60 * 1_000L // 30 min for resolved track + cover art
private const val NEGATIVE_TTL_MS = 5 * 60 * 1_000L  // 5 min for misses/errors to prevent storms
private const val MAX_CACHE_ENTRIES = 128
private const val SEARCH_TIMEOUT_MS = 5_000L

private const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

// Matches SoundCloud CDN artwork/avatar URLs embedded in HTML or SSR payloads.
private val SNDCDN_IMAGE_REGEX = Regex(
    pattern = """https?://i\d+\.sndcdn\.com/(?:artworks|avatars)-[A-Za-z0-9_-]+-(?:original|t3000x3000|t500x500|crop|t300x300|t240x240|large|t67x67|badge|small|tiny|mini)\.(?:jpg|jpeg|png|webp)""",
    option = RegexOption.IGNORE_CASE,
)

// Matches track URLs of the form https://soundcloud.com/<artist>/<track-slug>.
private val TRACK_URL_REGEX = Regex(
    pattern = """https?://(?:www\.|m\.)?soundcloud\.com/([A-Za-z0-9_-]+)/([A-Za-z0-9._-]+)""",
    option = RegexOption.IGNORE_CASE,
)

private val RESERVED_FIRST_SEGMENTS = setOf(
    "search", "discover", "stream", "you", "stations", "charts",
    "upload", "messages", "notifications", "settings", "pages", "terms-of-use",
)

data class SoundCloudResolvedMedia(
    val trackUrl: String?,
    val artistUrl: String?,
    val artworkImage: RpcImage.ExternalImage?,
)

private data class CachedSoundCloudResult(
    val data: SoundCloudResolvedMedia,
    val expiresAtMs: Long,
)

/**
 * Deduplicates and caches SoundCloud track & cover-art lookups across concurrent presence updates.
 *
 * Why this exists:
 * Rapid media callbacks or startup ticks for the same track can otherwise launch overlapping
 * Ktor requests; cancelling one mid-flight logs `JobCancellationException` and wastes bandwidth.
 */
@Singleton
class SoundCloudArtworkResolver @Inject constructor(
    private val httpClient: HttpClient,
    private val logger: Logger,
) {
    // SupervisorJob isolates one lookup's failure from sibling lookups and keeps background
    // fetches alive across short-lived caller coroutine cancellations.
    private val job = SupervisorJob()
    private val ioScope = CoroutineScope(job + Dispatchers.IO)

    private val cache = ConcurrentHashMap<String, CachedSoundCloudResult>()
    private val inFlight = ConcurrentHashMap<String, Deferred<SoundCloudResolvedMedia>>()

    suspend fun resolveByTrackAndArtist(
        title: String?,
        artist: String?,
    ): SoundCloudResolvedMedia {
        val cleanTitle = title?.trim().orEmpty()
        val cleanArtist = artist?.trim().orEmpty()
        if (cleanTitle.isEmpty() && cleanArtist.isEmpty()) {
            return SoundCloudResolvedMedia(trackUrl = null, artistUrl = null, artworkImage = null)
        }

        val normalizedQuery = listOf(cleanArtist, cleanTitle)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .lowercase(Locale.ROOT)
        val cacheKey = "sc:$normalizedQuery"

        val now = System.currentTimeMillis()
        cache[cacheKey]?.let { entry ->
            if (entry.expiresAtMs > now) return entry.data
            cache.remove(cacheKey, entry)
        }

        // Join an already running lookup for the exact same normalized query.
        inFlight[cacheKey]?.let { return it.await() }

        val created = ioScope.async {
            try {
                val resolved = fetchAndExtract(normalizedQuery)
                val hasHit = resolved.trackUrl != null || resolved.artworkImage != null
                val ttl = if (hasHit) POSITIVE_TTL_MS else NEGATIVE_TTL_MS
                withContext(NonCancellable) {
                    putEntry(
                        key = cacheKey,
                        entry = CachedSoundCloudResult(
                            data = resolved,
                            expiresAtMs = System.currentTimeMillis() + ttl,
                        ),
                    )
                }
                resolved
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.d(TAG, "SoundCloud lookup failed for '$normalizedQuery': ${t.message}")
                val fallback = SoundCloudResolvedMedia(trackUrl = null, artistUrl = null, artworkImage = null)
                withContext(NonCancellable) {
                    putEntry(
                        key = cacheKey,
                        entry = CachedSoundCloudResult(
                            data = fallback,
                            expiresAtMs = System.currentTimeMillis() + NEGATIVE_TTL_MS,
                        ),
                    )
                }
                fallback
            } finally {
                withContext(NonCancellable) {
                    inFlight.remove(cacheKey)
                }
            }
        }

        // Atomic winner claim: cancel our duplicate Deferred if another caller registered first.
        val winner = inFlight.putIfAbsent(cacheKey, created)
        return if (winner != null) {
            created.cancel()
            winner.await()
        } else {
            created.await()
        }
    }

    private suspend fun fetchAndExtract(normalizedQuery: String): SoundCloudResolvedMedia {
        val encoded = URLEncoder.encode(normalizedQuery, StandardCharsets.UTF_8.name())
        val searchUrl = "https://soundcloud.com/search/sounds?q=$encoded"

        val html = try {
            withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                val response = httpClient.get(searchUrl) {
                    headers {
                        append("User-Agent", DESKTOP_USER_AGENT)
                        append("Accept-Language", "en-US,en;q=0.9")
                    }
                }
                if (response.status.value in 200..299) response.bodyAsText() else null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: return SoundCloudResolvedMedia(trackUrl = null, artistUrl = null, artworkImage = null)

        val trackMatch = TRACK_URL_REGEX.findAll(html).firstOrNull { match ->
            val userSlug = match.groupValues.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
            val trackSlug = match.groupValues.getOrNull(2)?.lowercase(Locale.ROOT).orEmpty()
            userSlug.isNotBlank() &&
                trackSlug.isNotBlank() &&
                userSlug !in RESERVED_FIRST_SEGMENTS
        }

        val userSlug = trackMatch?.groupValues?.getOrNull(1)
        val trackSlug = trackMatch?.groupValues?.getOrNull(2)
        val artistUrl = userSlug?.let { "https://soundcloud.com/$it" }
        val trackUrl = if (userSlug != null && trackSlug != null) {
            "https://soundcloud.com/$userSlug/$trackSlug"
        } else {
            null
        }

        val rawArtwork = extractArtworkUrl(html)
        val maxResArtwork = rawArtwork?.toMaxResolutionUrl(httpClient) ?: rawArtwork
        val artworkImage = maxResArtwork?.takeIf { it.isNotBlank() }?.let { RpcImage.ExternalImage(it) }

        return SoundCloudResolvedMedia(
            trackUrl = trackUrl,
            artistUrl = artistUrl,
            artworkImage = artworkImage,
        )
    }

    private fun extractArtworkUrl(html: String): String? {
        // Prefer `og:image` first, then fall back to any embedded SoundCloud artwork/avatar CDN URL.
        val ogMatch = Regex(
            pattern = """<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""",
            option = RegexOption.IGNORE_CASE,
        ).find(html)?.groupValues?.getOrNull(1)

        if (!ogMatch.isNullOrBlank() && ogMatch.contains("sndcdn.com", ignoreCase = true)) {
            return ogMatch
        }
        return SNDCDN_IMAGE_REGEX.find(html)?.value
    }

    private fun putEntry(key: String, entry: CachedSoundCloudResult) {
        if (cache.size >= MAX_CACHE_ENTRIES) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { it.value.expiresAtMs <= now }
            while (cache.size >= MAX_CACHE_ENTRIES) {
                val oldestKey = cache.entries.minByOrNull { it.value.expiresAtMs }?.key ?: break
                cache.remove(oldestKey)
            }
        }
        cache[key] = entry
    }

    fun clear() {
        job.cancelChildren()
        cache.clear()
        inFlight.clear()
    }
}

private fun kotlinx.coroutines.Job.cancelChildren() {
    children.forEach { it.cancel() }
}