/*
 * ******************************************************************
 *  * PlayStoreIconResolver.kt is part of Kizzy
 *  *  and can not be copied and/or distributed without the express
 *  * permission of yzziK(Vaibhav)
 * ******************************************************************
 */

package com.himyjan.kizzy.data.rpc

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared HTTP client for Play Store listing lookups.
 *
 * The DI-provided client can be attached so the app reuses one connection pool;
 * otherwise a bounded client is created lazily (also keeps JVM unit tests simple).
 */
object PlayStoreHttpClient {

    private const val LISTINGS_URL = "https://play.google.com/store/apps/details"
    private const val REQUEST_TIMEOUT_MS = 5_000L
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Safari/537.36"

    @Volatile
    private var client: HttpClient? = null

    fun attachClient(httpClient: HttpClient) {
        client = httpClient
    }

    private fun httpClient(): HttpClient = client ?: synchronized(this) {
        client ?: HttpClient(OkHttp) {
            install(HttpTimeout) {
                connectTimeoutMillis = REQUEST_TIMEOUT_MS
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
                socketTimeoutMillis = REQUEST_TIMEOUT_MS
            }
            engine {
                config {
                    followRedirects(true)
                    retryOnConnectionFailure(true)
                }
            }
            expectSuccess = false
        }.also { client = it }
    }

    /** Fetches the Play Store page for [packageName], or null on any failure. */
    suspend fun fetchListingHtml(packageName: String): String? = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
        try {
            httpClient().get(LISTINGS_URL) {
                parameter("id", packageName)
                parameter("hl", "en")
                parameter("gl", "US")
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Resolves an installed app's official icon from its Google Play Store listing.
 *
 * Play publishes the icon as a public `https://play-lh.googleusercontent.com/...`
 * URL in the listing's `og:image` meta tag. Sending that URL directly to Discord
 * avoids decoding the launcher icon to a Bitmap and uploading it to Cloudflare
 * on every presence tick. Apps without a listing (modded, cloned, sideloaded,
 * or a consent/block page) return null so callers fall back to the local upload.
 *
 * Guardrails: per-package single-flight, long positive TTL, short negative TTL,
 * and strict validation so only a public https Play CDN URL is ever returned.
 *
 * [fetchHtml] and [clockMs] are injectable for deterministic tests; production
 * code uses the [Default] instance.
 */
class PlayStoreIconResolver(
    private val fetchHtml: suspend (String) -> String? = { PlayStoreHttpClient.fetchListingHtml(it) },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val positiveTtlMs: Long = DEFAULT_POSITIVE_TTL_MS,
    private val negativeTtlMs: Long = DEFAULT_NEGATIVE_TTL_MS,
) {

    private data class CachedIcon(val url: String?, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, CachedIcon>()
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

    /**
     * Returns the Play Store icon URL for [packageName], or null when there is
     * no valid public image. Cache hits (positive and negative) never hit the
     * network, and concurrent callers for the same package share one lookup.
     */
    suspend fun resolve(packageName: String): String? {
        val key = packageName.trim().lowercase()
        if (key.isEmpty()) return null
        val now = clockMs()

        // 1. Positive/negative cache hit — return immediately without a fetch.
        val cached = cache[key]
        if (cached != null && cached.expiresAt > now) return cached.url
        if (cached != null) cache.remove(key, cached)

        // 2. Single-flight: coalesce concurrent lookups for the same package.
        val existing = inFlight[key]
        if (existing != null) return existing.await()

        val deferred = CompletableDeferred<String?>()
        val raced = inFlight.putIfAbsent(key, deferred)
        if (raced != null) return raced.await()

        try {
            val html = fetchHtml(key)
            val url = html?.let { extractValidHttpsOgImage(it) }
            val ttl = if (url == null) negativeTtlMs else positiveTtlMs
            cache[key] = CachedIcon(url, clockMs() + ttl)
            deferred.complete(url)
            return url
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (_: Exception) {
            deferred.complete(null)
            return null
        } finally {
            inFlight.remove(key, deferred)
        }
    }

    /** Clears cache and in-flight state (tests / memory pressure). */
    fun clearCache() {
        cache.clear()
        inFlight.clear()
    }

    companion object {
        /** Play icons rarely change; keep a valid URL for 7 days. */
        const val DEFAULT_POSITIVE_TTL_MS: Long = 7L * 24L * 60L * 60L * 1_000L

        /** Short negative TTL (6 hours) so unlisted apps are not re-fetched every tick. */
        const val DEFAULT_NEGATIVE_TTL_MS: Long = 6L * 60L * 60L * 1_000L

        val Default: PlayStoreIconResolver = PlayStoreIconResolver()

        private val META_TAG_REGEX = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val IMAGE_PROPERTY_REGEX = Regex(
            """(?:property|name)=["']og:image["']""",
            RegexOption.IGNORE_CASE,
        )
        private val CONTENT_REGEX = Regex("""content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        /**
         * Extracts the `og:image` URL from Play Store HTML and validates it as a
         * public https Play CDN URL. Rejects http://, relative paths, content://,
         * raw HTML fragments and non-Play hosts — only a real https URL with a
         * non-blank host may reach a Discord presence asset.
         */
        internal fun extractValidHttpsOgImage(html: String): String? {
            for (tag in META_TAG_REGEX.findAll(html)) {
                if (!IMAGE_PROPERTY_REGEX.containsMatchIn(tag.value)) continue
                val raw = CONTENT_REGEX.find(tag.value)?.groupValues?.getOrNull(1)
                    ?.trim()?.replace("&amp;", "&") ?: continue

                val uri = runCatching { URI(raw) }.getOrNull() ?: continue
                val scheme = uri.scheme?.lowercase() ?: continue
                val host = uri.host ?: continue
                if (scheme != "https" || host.isBlank()) continue
                if (!host.equals("play-lh.googleusercontent.com", ignoreCase = true)) continue
                return raw
            }
            return null
        }
    }
}
