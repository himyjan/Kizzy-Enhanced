package com.himyjan.kizzy.data.get_current_data.media

import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.utils.resolveMaxSoundCloudUrl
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

        val queries = buildCandidateQueries(title = cleanTitle, artist = cleanArtist)
        val primaryQuery = queries.first()
        val cacheKey = "sc:$primaryQuery"
        val now = System.currentTimeMillis()

        cache[cacheKey]?.let { entry ->
            if (entry.expiresAtMs > now) return entry.data
            cache.remove(cacheKey, entry)
        }

        inFlight[cacheKey]?.let { return it.await() }

        val created = ioScope.async {
            try {
                var resolved = SoundCloudResolvedMedia(null, null, null)
                for (q in queries) {
                    val c = fetchAndExtract(q)
                    if (c.artworkImage != null) {
                        resolved = c
                        break
                    }
                    if (resolved.trackUrl == null && c.trackUrl != null) {
                        resolved = c
                    }
                }
                val ttl = if (resolved.trackUrl != null || resolved.artworkImage != null) {
                    POSITIVE_TTL_MS
                } else {
                    NEGATIVE_TTL_MS
                }
                withContext(NonCancellable) {
                    putEntry(cacheKey, CachedSoundCloudResult(resolved, System.currentTimeMillis() + ttl))
                }
                resolved
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.d(TAG, "SoundCloud lookup failed for $primaryQuery: ${t.message}")
                val fb = SoundCloudResolvedMedia(null, null, null)
                withContext(NonCancellable) {
                    putEntry(cacheKey, CachedSoundCloudResult(fb, System.currentTimeMillis() + NEGATIVE_TTL_MS))
                }
                fb
            } finally {
                withContext(NonCancellable) {
                    inFlight.remove(cacheKey)
                }
            }
        }

        val winner = inFlight.putIfAbsent(cacheKey, created)
        return if (winner != null) {
            created.cancel()
            winner.await()
        } else {
            created.await()
        }
    }

    private fun buildCandidateQueries(title: String, artist: String): List<String> {
        fun norm(s: String) = s.replace(Regex("""\s+"""), " ").trim().lowercase(Locale.ROOT)
        val c = norm(listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" "))
        val t = norm(title)
        val sim = norm(
            title
                .replace(Regex("""[\(\[^\)\]]*[\)\]]"""), " ")
                .replace(Regex("""\b[A-Z]{2,6}$"""), "")
                .replace(Regex("""[&,/|]+"""), " ")
        )
        return listOf(c, t, sim)
            .map { it.replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private suspend fun fetchHtml(url: String): String? = try {
        withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
            val r = httpClient.get(url) {
                headers {
                    append("User-Agent", DESKTOP_USER_AGENT)
                    append("Accept-Language", "en-US,en;q=0.9")
                }
            }
            if (r.status.value in 200..299) r.bodyAsText() else null
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    private suspend fun fetchAndExtract(normalizedQuery: String): SoundCloudResolvedMedia {
        val html = fetchHtml(
            "https://soundcloud.com/search/sounds?q=" +
                URLEncoder.encode(normalizedQuery, StandardCharsets.UTF_8.name())
        ) ?: return SoundCloudResolvedMedia(null, null, null)

        val m = TRACK_URL_REGEX.findAll(html).firstOrNull { u ->
            val s1 = u.groupValues.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
            val s2 = u.groupValues.getOrNull(2)?.lowercase(Locale.ROOT).orEmpty()
            s1.isNotBlank() && s2.isNotBlank() && s1 !in RESERVED_FIRST_SEGMENTS
        }
        val userSlug = m?.groupValues?.getOrNull(1)
        val trackSlug = m?.groupValues?.getOrNull(2)
        val artistUrl = userSlug?.let { "https://soundcloud.com/$it" }
        val trackUrl = if (userSlug != null && trackSlug != null) {
            "https://soundcloud.com/$userSlug/$trackSlug"
        } else {
            null
        }
        var raw = extractArtworkUrl(html)
            ?: trackUrl?.let { fetchHtml(it)?.let(::extractArtworkUrl) }
            ?: artistUrl?.let { fetchHtml(it)?.let(::extractArtworkUrl) }
        val filteredRaw = raw?.takeIf { c -> !c.contains("/images/", ignoreCase = true) && !c.contains("/assets/", ignoreCase = true) && !c.contains("sc-icons", ignoreCase = true) }
        val maxRes = filteredRaw?.resolveMaxSoundCloudUrl(httpClient)?.takeIf { it.isNotBlank() }
        return SoundCloudResolvedMedia(
            trackUrl = trackUrl,
            artistUrl = artistUrl,
            artworkImage = maxRes?.takeIf { it.isNotBlank() }?.let(RpcImage::ExternalImage),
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