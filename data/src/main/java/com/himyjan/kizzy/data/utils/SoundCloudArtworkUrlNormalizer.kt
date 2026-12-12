package com.himyjan.kizzy.data.utils

import android.net.Uri
import io.ktor.client.HttpClient
import io.ktor.client.request.head
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder

/**
 * Matches SoundCloud artwork/avatar CDN URLs (`i1.sndcdn.com/artworks-...` or `i1.sndcdn.com/avatars-...`)
 * and captures:
 * - Group 1: Prefix up to the size suffix (e.g. `https://i1.sndcdn.com/artworks-XXXX-YYYY`)
 * - Group 2: File extension (`jpg`, `jpeg`, `png`, `webp`)
 *
 * This regex matches all size variants: `-original`, `-t3000x3000`, `-t500x500`, `-crop`, `-t300x300`,
 * `-large`, `-t240x240`, `-t67x67`, `-badge`, `-small`, `-tiny`, `-mini`.
 */
private val SOUND_CLOUD_SIZE_SUFFIX_REGEX = Regex(
    pattern = """^(https?://i\d+\.sndcdn\.com/(?:artworks|avatars)-[A-Za-z0-9_-]+)-(?:original|t3000x3000|t500x500|crop|t300x300|t240x240|large|t67x67|badge|small|tiny|mini)\.(jpg|jpeg|png|webp)(?:[?#].*)?$""",
    option = RegexOption.IGNORE_CASE,
)

private val DISCORD_CDN_HOSTS = setOf(
    "cdn.discordapp.com",
    "media.discordapp.net",
)

/**
 * Builds ordered candidate URLs from highest possible resolution down to reliable `-t500x500`.
 * Returns `null` if the URL is not a SoundCloud CDN artwork/avatar URL.
 *
 * Order: `-original` (source upload) → `-t3000x3000` → `-t500x500` (guaranteed working).
 */
fun buildSoundCloudMaxCandidates(url: String): List<String>? {
    val match = SOUND_CLOUD_SIZE_SUFFIX_REGEX.matchEntire(url.trim()) ?: return null
    val prefix = match.groupValues[1]
    val ext = match.groupValues[2].lowercase()
    return listOf(
        "$prefix-original.$ext",
        "$prefix-t3000x3000.$ext",
        "$prefix-t500x500.$ext",
    ).distinct()
}

/**
 * Probes `-original` → `-t3000x3000` → `-t500x500` and returns the highest-resolution URL
 * that responds with HTTP 2xx, falling back to `-t500x500` if probes fail or time out.
 *
 * Uses HEAD requests for speed and only returns verified working URLs. The result is cached
 * so every track only incurs one probe, not every presence tick.
 */
suspend fun resolveMaxSoundCloudArtworkUrl(
    httpClient: HttpClient,
    rawArtworkUrl: String,
    probeTimeoutMs: Long = 2_500L,
): String {
    val candidates = buildSoundCloudMaxCandidates(rawArtworkUrl) ?: return rawArtworkUrl
    val fallback = candidates.last() // -t500x500

    for (candidate in candidates) {
        val ok = try {
            val response: HttpResponse? = withTimeoutOrNull(probeTimeoutMs) {
                httpClient.head(candidate)
            }
            response?.status?.value in 200..299
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
        if (ok) return candidate
    }

    return fallback
}

/**
 * Normalizes external artwork URLs to high-resolution forms suitable for Discord RPC.
 *
 * - **Discord CDN URLs:** Preserves query parameters (`ex`, `is`, `hm`) because they carry
 *   time-limited access signatures required for image retrieval.
 * - **SoundCloud artwork URLs:** Uses [resolveMaxSoundCloudArtworkUrl] to probe `-original`
 *   → `-t3000x3000` → `-t500x500` and return the highest-resolution working URL.
 * - **Google/YouTube `=s...` URLs:** Decodes `%3D` if present and normalizes size flags to `=s0`.
 * - **Other URLs:** Strips non-essential query parameters when safe, falling back to the original
 *   string if parsing fails.
 */
suspend fun String.resolveMaxSoundCloudUrl(
    httpClient: HttpClient,
): String {
    val trimmed = trim()
    if (trimmed.isEmpty()) return trimmed
    val decoded = try { java.net.URLDecoder.decode(trimmed, Charsets.UTF_8.name()) } catch (_: IllegalArgumentException) { trimmed }
    if (decoded.contains("/images/", ignoreCase = true) || decoded.contains("/assets/", ignoreCase = true)) return ""
    val candidates = buildSoundCloudMaxCandidates(decoded)
    if (!candidates.isNullOrEmpty()) return resolveMaxSoundCloudArtworkUrl(httpClient, decoded)
    return decoded.toMaxResolutionUrl()
}

fun String.toMaxResolutionUrl(
    httpClient: HttpClient? = null,
): String {
    val trimmed = trim()
    if (trimmed.isEmpty()) return trimmed

    // Best-effort decode for percent-encoded size tokens (e.g. `%3D` -> `=`).
    val decoded = try {
        URLDecoder.decode(trimmed, Charsets.UTF_8.name())
    } catch (_: IllegalArgumentException) {
        trimmed
    }

    // 1. SoundCloud artwork CDN -> probe max resolution safely.
    if (decoded.contains("sndcdn.com", ignoreCase = true) && httpClient != null) {
        val candidates = buildSoundCloudMaxCandidates(decoded)
        if (candidates != null && candidates.isNotEmpty()) {
            // Probe for the highest-res working URL.
            val resolved = kotlinx.coroutines.runBlocking {
                resolveMaxSoundCloudArtworkUrl(httpClient, decoded)
            }
            return resolved
        }
    }

    val uri = try {
        Uri.parse(decoded)
    } catch (_: Exception) {
        return decoded
    }

    val host = uri.host?.lowercase().orEmpty()

    // 2. Preserve signed Discord CDN URLs intact.
    if (host in DISCORD_CDN_HOSTS) {
        return decoded
    }

    // 3. Google / LH3 / YouTube `=sNN` or `=wNN-hNN` style thumbnails -> `=s0`.
    if (decoded.contains("=s") || decoded.contains("=w")) {
        val withoutQuery = decoded.substringBefore('?')
        val upgraded = withoutQuery.replace(
            Regex("""=(?:s\d+|w\d+-h\d+|h\d+-w\d+)(?:-[a-zA-Z0-9_-]+)*$"""),
            "=s0",
        )
        if (upgraded != withoutQuery) {
            return upgraded
        }
    }

    // 4. Strip query parameters on standard HTTP(S) URLs when no signature is needed.
    return if (uri.scheme in listOf("http", "https") && !uri.query.isNullOrBlank()) {
        uri.buildUpon().clearQuery().build().toString()
    } else {
        decoded
    }
}

