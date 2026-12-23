package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.data.utils.normalizeDiscordExternalAssetKey
import com.himyjan.kizzy.data.utils.toDiscordAssetKey
import com.himyjan.kizzy.data.utils.toMaxResolutionUrl
import com.himyjan.kizzy.domain.interfaces.Logger
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Deferred
import kotlinx.serialization.SerialName
import com.himyjan.kizzy.preference.SecretBytes
import kotlin.text.Charsets.UTF_8
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class DiscordExternalAssetRequest(
    val urls: List<String>,
)

@Serializable
private data class DiscordExternalAssetItem(
    @SerialName("external_asset_path")
    val externalAssetPath: String? = null,
)

@Serializable
private data class DiscordExternalAssetIdResponse(
    @SerialName("id")
    val id: String? = null,
)

/**
 * Authenticated `(applicationId, authToken)` pair used to call
 * `POST https://discord.com/api/v10/applications/{applicationId}/external-assets`.
 */
data class DiscordAssetCredential(
    val applicationId: String,
    val authToken: String,
)

private data class NegativeCacheEntry(
    val expiresAtMs: Long,
)

private data class LastGoodEntry(
    val assetKey: String,
    val expiresAtMs: Long,
)

/**
 * Outcome of an external asset upload attempt.
 *
 * A [Transient] result (network/worker timeout) must NOT be written to the negative cache:
 * the worker is merely slow, and poisoning the cache for the full TTL would drop a freshly
 * resolved channel icon until the TTL expires — exactly the "no icon after song change"
 * case, where the new avatar URL has no last-good entry to fall back to. A [Failed] result
 * (definitive HTTP error / invalid body) is safe to negative-cache.
 */
private sealed interface AssetAttempt {
    data class Success(val key: String) : AssetAttempt
    data object Transient : AssetAttempt
    data object Failed : AssetAttempt
}

/**
 * Resolves external image URLs into Discord `mp:external/...` asset keys for Rich Presence.
 *
 * Resolution flow:
 * 1. Trim input and normalize via [toMaxResolutionUrl]:
 *    - URL-decode percent-encoded tokens (e.g. `%3Ds48` -> `=s48`).
 *    - Normalize Google/YouTube size tokens (`=s48` -> `=s0`) for full-resolution avatars.
 *    - Strip CDN processing query params (e.g. OSS `x-oss-process`) while preserving
 *      signed Discord CDN signature params (`ex=...&is=...&hm=...`).
 *    - Upgrade YouTube video thumbnails to `maxresdefault.jpg`.
 * 2. Return already-resolved `mp:external/...` or `mp:attachments/...` keys directly.
 * 3. Apply negative caching and single-flight coalescing per URL.
 * 4. Call `POST https://discord.com/api/v10/applications/{applicationId}/external-assets` across all
 *    valid `(applicationId, authToken)` credentials before falling back to Cloudflare.
 * 5. Record per-`applicationId` cooldowns on HTTP 429 and rotate to remaining credentials or Cloudflare.
 */
class ExternalAssetResolver(
    private val httpClient: HttpClient,
    private val json: Json,
    private val cloudflareImageEndpoint: String,
    private val logger: Logger,
    private val requestTimeoutMs: Long = 6_000L,
    private val defaultRateLimitBackoffMs: Long = 15_000L,
    private val maxRateLimitBackoffMs: Long = 60_000L,
    private val failureCacheTtlMs: Long = 45_000L,
    private val positiveCacheTtlMs: Long = 300_000L,
    private val unauthorizedCooldownMs: Long = 30_000L,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    // Per-applicationId cooldown timestamps (epoch ms) after HTTP 429 responses.
    private val discordBlockedUntilByAppId = ConcurrentHashMap<String, Long>()

    // Per-(appId, token) cooldown after HTTP 401. Keying by the token hash means a
    // credential refresh naturally gets a fresh circuit, and the short TTL avoids
    // permanently masking a recovered credential.
    private val discordUnauthorizedUntilByCredential = ConcurrentHashMap<String, Long>()

    // URLs that resolved recently until TTL expires.
    private val resolvedUrls = ConcurrentHashMap<String, PositiveCacheEntry>()

    // URLs that failed across every credential and Cloudflare until TTL expires.
    private val failedUrls = ConcurrentHashMap<String, NegativeCacheEntry>()

    /** Last successfully resolved asset key per URL, kept beyond the positive TTL so a
     * transient worker timeout never drops large_image from an active presence. */
    private val lastGoodUrls = ConcurrentHashMap<String, LastGoodEntry>()

    // Coalesces concurrent lookups for the same URL into one network call.
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun resolve(
        imageUrl: String,
        credentials: List<DiscordAssetCredential>,
    ): String? {
        val trimmedUrl = imageUrl.trim()
        if (trimmedUrl.isEmpty()) return null

        // Normalize URL for maximum resolution: decode %3D -> =, strip CDN processing
        // queries (while preserving Discord CDN signature params), normalize Google
        // size tokens (=s48 -> =s0), upgrade YouTube thumbnails to maxresdefault.
        val networkUrl = trimmedUrl.toMaxResolutionUrl()

        logger.d("ExternalAssetResolver", "resolve: url=$trimmedUrl -> $networkUrl credentials=${credentials.size}")

        // Already-resolved Discord asset keys need no network call.
        if (networkUrl.startsWith("mp:external/", ignoreCase = true) ||
            networkUrl.startsWith("mp:attachments/", ignoreCase = true)
        ) {
            return networkUrl
        }

        // Positive cache: reuse recently resolved asset keys unless new direct credentials exist.
        val currentTime = nowMs()
        resolvedUrls[networkUrl]?.let { entry ->
            val hasNewCreds = !entry.usedDirectCredentials && credentials.any { it.applicationId.isNotBlank() }
            if (currentTime < entry.expiresAtMs && !hasNewCreds) {
                logger.d("ExternalAssetResolver", "Positive cache hit for url=$networkUrl")
                return entry.assetKey
            } else if (currentTime >= entry.expiresAtMs) {
                resolvedUrls.remove(networkUrl, entry)
            }
        }

        // Negative cache: return null for recently-failed URLs without hitting the network.
        failedUrls[networkUrl]?.let { entry ->
            if (currentTime < entry.expiresAtMs) {
                logger.d("ExternalAssetResolver", "Negative cache hit for url=$networkUrl")
                // Prefer the last good key over dropping the asset during a transient
                // worker timeout — otherwise SET_ACTIVITY sends large=null and the art
                // pops in seconds later when the worker recovers.
                lastGoodUrls[networkUrl]?.let { good ->
                    if (currentTime < good.expiresAtMs) {
                        logger.d(
                            "ExternalAssetResolver",
                            "Reusing last-good asset key after negative cache hit for url=$networkUrl",
                        )
                        return good.assetKey
                    }
                }
                return null
            } else {
                failedUrls.remove(networkUrl, entry)
            }
        }

        inFlight[networkUrl]?.let { return it.await() }

        // Start lazily: only the caller that wins putIfAbsent below runs the resolution, so
        // concurrent callers never issue duplicate endpoint requests before a loser is cancelled.
        val worker = ioScope.async(start = CoroutineStart.LAZY) {
            try {
                // YouTube thumbnails vary per upload: maxresdefault is frequently missing,
                // and a single timed-out CDN request can leave large_image blank right after
                // a song change. Walk a bounded fallback chain of standard thumbnails so
                // nearly every video resolves reliably to an mp:external/... key.
                val isYouTubeThumb = networkUrl.contains("i.ytimg.com/vi/", ignoreCase = true)
                val youtubeCandidates = if (isYouTubeThumb) {
                    val base = networkUrl.substringBefore('?').substringBeforeLast('/')
                    val suffix = networkUrl.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
                    listOf("hqdefault", "sddefault", "mqdefault", "default", "maxresdefault")
                        .map { "$base/$it.jpg$suffix" }
                        .distinct()
                } else {
                    emptyList()
                }

                var attempt: AssetAttempt = AssetAttempt.Transient
                val candidates = youtubeCandidates.ifEmpty { listOf(networkUrl) }
                for (candidate in candidates) {
                    attempt = resolveAcrossCredentials(
                        imageUrl = candidate,
                        credentials = credentials,
                    )
                    if (attempt is AssetAttempt.Success) break
                    logger.d(
                        "ExternalAssetResolver",
                        "YouTube thumbnail candidate failed ($attempt): $candidate; trying next",
                    )
                }
                val resolved = when (attempt) {
                    is AssetAttempt.Success -> attempt.key.trim().takeIf { it.isNotEmpty() }
                    else -> null
                }
                if (resolved == null) {
                    // Only definitive failures are negative-cached. A transient timeout is a
                    // slow worker, not a broken URL — caching it would suppress the icon for
                    // the whole TTL with no last-good fallback after a song change.
                    if (attempt is AssetAttempt.Failed) {
                        // Jitter the negative TTL so a burst of instances cannot retry the
                        // same failing worker on the same tick after cooldown expires.
                        val jitter = (networkUrl.hashCode().toLong() and 0x7fff) % failureCacheTtlMs
                        failedUrls[networkUrl] = NegativeCacheEntry(
                            expiresAtMs = nowMs() + failureCacheTtlMs + jitter,
                        )
                    } else {
                        logger.d(
                            "ExternalAssetResolver",
                            "Transient timeout for url=$networkUrl; falling back to last-good asset if available",
                        )
                        lastGoodUrls[networkUrl]?.let { return@async it.assetKey }
                    }
                    val good = lastGoodUrls[networkUrl]
                    if (good != null && nowMs() < good.expiresAtMs) {
                        logger.w(
                            "ExternalAssetResolver",
                            "Resolution failed for url=$networkUrl; keeping last-good asset",
                        )
                        good.assetKey
                    } else {
                        null
                    }
                } else {
                    failedUrls.remove(networkUrl)
                    val usedDirect = credentials.any { it.applicationId.isNotBlank() }
                    val resolvedAt = nowMs()
                    resolvedUrls[networkUrl] = PositiveCacheEntry(
                        assetKey = resolved,
                        expiresAtMs = resolvedAt + positiveCacheTtlMs,
                        usedDirectCredentials = usedDirect,
                    )
                    lastGoodUrls[networkUrl] = LastGoodEntry(
                        assetKey = resolved,
                        expiresAtMs = resolvedAt + positiveCacheTtlMs * 10L,
                    )
                    resolved
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("ExternalAssetResolver", "Unexpected resolution error for url=$networkUrl: ${e.message}")
                failedUrls[networkUrl] = NegativeCacheEntry(expiresAtMs = nowMs() + failureCacheTtlMs)
                null
            } finally {
                withContext(NonCancellable) { inFlight.remove(networkUrl) }
            }
        }
        val existing = inFlight.putIfAbsent(networkUrl, worker)
        if (existing != null) {
            worker.cancel() // Unused lazy worker never started; no network call was made
            return existing.await()
        }
        worker.start() // Kick off the single winning resolution
        return try { worker.await() } catch (e: CancellationException) { null }
    }

    fun clearNegativeCache() {
        resolvedUrls.clear()
        failedUrls.clear()
        discordBlockedUntilByAppId.clear()
        discordUnauthorizedUntilByCredential.clear()
    }

    private fun unauthorizedCredentialKey(appId: String, token: String): String =
        "$appId|${token.hashCode()}"

    private data class PositiveCacheEntry(
        val assetKey: String,
        val expiresAtMs: Long,
        val usedDirectCredentials: Boolean,
    )

    private suspend fun resolveAcrossCredentials(
        imageUrl: String,
        credentials: List<DiscordAssetCredential>,
    ): AssetAttempt {
        val seenPairs = HashSet<String>(credentials.size)
        var attemptedDirectDiscord = false

        for (cred in credentials) {
            val appId = cred.applicationId.trim()
            val token = normalizeToken(cred.authToken)

            if (appId.isEmpty() || token.isEmpty()) {
                logger.d(
                    "ExternalAssetResolver",
                    "Skipping incomplete credential: appIdBlank=${appId.isEmpty()} tokenBlank=${token.isEmpty()}",
                )
                continue
            }

            if (!seenPairs.add("$appId|$token")) continue

            val blockedUntil = discordBlockedUntilByAppId[appId] ?: 0L
            if (nowMs() < blockedUntil) {
                logger.d("ExternalAssetResolver", "Skipping appId=$appId: in 429 cooldown until $blockedUntil")
                continue
            }

            // Known-bad credential: skip the guaranteed 401 round-trip and go straight
            // to the worker/fallback. Token hash in the key means a refreshed token
            // automatically gets a fresh circuit.
            val credentialKey = unauthorizedCredentialKey(appId, token)
            val unauthorizedUntil = discordUnauthorizedUntilByCredential[credentialKey] ?: 0L
            if (nowMs() < unauthorizedUntil) {
                logger.d(
                    "ExternalAssetResolver",
                    "Skipping appId=$appId: in 401 cooldown until $unauthorizedUntil",
                )
                continue
            }

            attemptedDirectDiscord = true
            logger.d("ExternalAssetResolver", "Trying direct Discord external-assets for appId=$appId url=$imageUrl")

            val assetKey = tryResolveDirectDiscord(
                imageUrl = imageUrl,
                applicationId = appId,
                authTokenSecret = SecretBytes.from(token.toByteArray(UTF_8)),
            )
            if (!assetKey.isNullOrBlank()) {
                logger.d("ExternalAssetResolver", "Direct Discord resolved key=$assetKey for url=$imageUrl")
                return AssetAttempt.Success(assetKey)
            }
        }

        if (!attemptedDirectDiscord) {
            logger.d(
                "ExternalAssetResolver",
                "No valid direct Discord credentials (count=${credentials.size}) for url=$imageUrl; falling back to Cloudflare",
            )
        } else {
            logger.d(
                "ExternalAssetResolver",
                "All direct Discord credentials failed or cooling down for url=$imageUrl; falling back to Cloudflare",
            )
        }

        return tryResolveViaCloudflare(imageUrl)
    }

    /**
     * Resolves a Discord external-asset URL using [authToken] inside a [SecretBytes] zeroing
     * boundary. The Bearer header is built and the request executed inside [use]; the
     * transient plaintext ByteArray is zeroed when [use] exits, even on error or 429/401.
     *
     * Note: [authToken] is a caller-supplied String that may already exist elsewhere in memory.
     * This method only zeros the transient copy it creates — callers should also avoid
     * retaining the raw token longer than necessary.
     */
    private suspend fun tryResolveDirectDiscord(
        imageUrl: String,
        applicationId: String,
        authTokenSecret: SecretBytes,
    ): String? {
        return authTokenSecret.use { bytes ->
            val authHeader = String(bytes, UTF_8)
            try {
                val response = httpClient.post(
                    "https://discord.com/api/v10/applications/$applicationId/external-assets",
                ) {
                    timeout {
                        requestTimeoutMillis = this@ExternalAssetResolver.requestTimeoutMs
                    }
                    header(HttpHeaders.Authorization, authHeader)
                    contentType(ContentType.Application.Json)
                    setBody(DiscordExternalAssetRequest(urls = listOf(imageUrl)))
                }

                when {
                    response.status == HttpStatusCode.TooManyRequests -> {
                        val retryAfterMs = parseRetryAfterMs(response.headers[HttpHeaders.RetryAfter])
                            ?: defaultRateLimitBackoffMs
                        val clampedBackoff = retryAfterMs.coerceIn(1_000L, maxRateLimitBackoffMs)
                        discordBlockedUntilByAppId[applicationId] = nowMs() + clampedBackoff
                        logger.w(
                            "ExternalAssetResolver",
                            "Direct Discord 429 on appId=$applicationId; backing off for ${clampedBackoff}ms",
                        )
                        null
                    }

                    response.status == HttpStatusCode.Unauthorized -> {
                        val errorBody = runCatching { response.bodyAsText() }.getOrDefault("").take(300)
                        discordUnauthorizedUntilByCredential[
                            unauthorizedCredentialKey(applicationId, authHeader.removePrefix("Bearer ").trim())
                        ] = nowMs() + unauthorizedCooldownMs
                        logger.w(
                            "ExternalAssetResolver",
                            "Direct Discord 401 on appId=$applicationId; skipping registration for ${unauthorizedCooldownMs}ms body='$errorBody'",
                        )
                        null
                    }

                    !response.status.isSuccess() -> {
                        val errorBody = runCatching { response.bodyAsText() }.getOrDefault("").take(300)
                        logger.w(
                            "ExternalAssetResolver",
                            "Direct Discord failed: status=${response.status.value} appId=$applicationId body='$errorBody'",
                        )
                        null
                    }

                    else -> {
                        val items = runCatching {
                            response.body<List<DiscordExternalAssetItem>>()
                        }.getOrNull() ?: run {
                            logger.w("ExternalAssetResolver", "Failed to decode Discord external-assets body for appId=$applicationId")
                            return@use null
                        }

                        val rawPath = items.firstOrNull()?.externalAssetPath?.trim()
                        val normalizedKey = normalizeDiscordExternalAssetKey(rawPath)
                        if (normalizedKey == null) {
                            logger.w(
                                "ExternalAssetResolver",
                                "Direct Discord returned invalid external_asset_path='$rawPath' for url=$imageUrl",
                            )
                        }
                        normalizedKey
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpRequestTimeoutException) {
                logger.w(
                    "ExternalAssetResolver",
                    "Direct Discord timeout for appId=$applicationId; will retry next tick",
                )
                null
            } catch (e: Exception) {
                logger.w(
                    "ExternalAssetResolver",
                    "Direct Discord request error for appId=$applicationId: ${e::class.simpleName}: ${e.message}",
                )
                null
            }
        }
    }

    private suspend fun tryResolveViaCloudflare(imageUrl: String): AssetAttempt {
        if (cloudflareImageEndpoint.isBlank()) {
            logger.d("ExternalAssetResolver", "Cloudflare Worker endpoint is blank; skipping fallback for url=$imageUrl")
            return AssetAttempt.Failed
        }

        return try {
            val response = httpClient.get(cloudflareImageEndpoint) {
                timeout {
                    requestTimeoutMillis = this@ExternalAssetResolver.requestTimeoutMs
                }
                parameter("url", imageUrl)
            }
            if (!response.status.isSuccess()) {
                logger.w(
                    "ExternalAssetResolver",
                    "Cloudflare Worker failed: status=${response.status.value} url=$imageUrl",
                )
                // 5xx errors (except 504 Gateway Timeout) and 429 are definitive failures:
                // the worker explicitly rejected the request or the target URL is invalid.
                // 504 is a timeout — a slow worker, not a broken URL — so treat it as transient.
                return if (response.status == HttpStatusCode.GatewayTimeout) AssetAttempt.Transient else AssetAttempt.Failed
            }

            val rawBody = response.bodyAsText().trim()
            if (rawBody.isEmpty()) return AssetAttempt.Failed

            val parsedPath = runCatching {
                when {
                    rawBody.startsWith("[") ->
                        json.decodeFromString<List<DiscordExternalAssetItem>>(rawBody)
                            .firstOrNull()
                            ?.externalAssetPath
                    rawBody.startsWith("{") ->
                        json.decodeFromString<DiscordExternalAssetItem>(rawBody)
                            .externalAssetPath
                            ?: json.decodeFromString<DiscordExternalAssetIdResponse>(rawBody)
                                .id
                    else -> rawBody.trim('"')
                }
            }.getOrNull()?.trim()

            // Use the fully validated normalizer: normalizeDiscordExternalAssetKey accepts any
            // mp:attachments/... key verbatim, so a placeholder like
            // "mp:attachments/<id>/<id>/test.png" was cached as "resolved" and every later
            // request for that URL returned it, leaving large images blank. toDiscordAssetKey
            // rejects placeholder/invalid attachment keys before they enter the cache.
            val normalizedKey = toDiscordAssetKey(parsedPath)
            if (normalizedKey == null) {
                // The worker occasionally returns a placeholder key (e.g.
                // mp:attachments/<id>/<id>/test.png) when its upstream fetch is rate-limited.
                // That is a transient worker hiccup, not a broken image URL: treat it as
                // transient so it is NOT negative-cached for the full failure TTL (which
                // suppressed channel icons for ~1 minute before a retry succeeded).
                logger.w(
                    "ExternalAssetResolver",
                    "Cloudflare Worker returned invalid asset path='$parsedPath' for url=$imageUrl (transient, will retry)",
                )
                AssetAttempt.Transient
            } else {
                logger.d("ExternalAssetResolver", "Cloudflare Worker resolved key=$normalizedKey for url=$imageUrl")
                AssetAttempt.Success(normalizedKey)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpRequestTimeoutException) {
            // A timeout is a slow worker, not a broken URL — never negative-cache it.
            logger.w("ExternalAssetResolver", "Cloudflare Worker timeout for url=$imageUrl; will retry next tick")
            AssetAttempt.Transient
        } catch (e: Exception) {
            logger.w("ExternalAssetResolver", "Cloudflare Worker error for url=$imageUrl: ${e::class.simpleName}: ${e.message}")
            AssetAttempt.Failed
        }
    }

    private fun normalizeToken(raw: String): String {
        val cleaned = raw.trim().removeSurrounding("\"")
        if (cleaned.isEmpty()) return ""
        return if (cleaned.startsWith("Bearer ", ignoreCase = true)) {
            cleaned.substringAfter(" ").trim()
        } else {
            cleaned
        }
    }

    private fun parseRetryAfterMs(headerValue: String?): Long? {
        val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        raw.toDoubleOrNull()?.let { seconds ->
            if (seconds > 0.0) return (seconds * 1_000.0).toLong()
        }
        return null
    }
}
