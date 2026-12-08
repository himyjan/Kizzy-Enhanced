package com.himyjan.kizzy.data.rpc

import io.ktor.client.HttpClient
import io.ktor.client.call.body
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
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.data.utils.normalizeDiscordExternalAssetKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Request body for Discord's `external-assets` endpoint: a list of public image URLs
 * Discord resolves into `mp:external/<id>` asset keys.
 */
@Serializable
private data class DiscordExternalAssetRequest(
    val urls: List<String>,
)

/** Single item in Discord's `external-assets` response array. */
@Serializable
private data class DiscordExternalAssetItem(
    @SerialName("external_asset_path")
    val externalAssetPath: String? = null,
)

/** Worker response shape `{"id":"mp:external/..."}`. */
@Serializable
private data class DiscordExternalAssetIdResponse(
    @SerialName("id")
    val id: String? = null,
)

/**
 * One authenticated Discord credential eligible to call
 * `POST /api/v9/applications/{app_id}/external-assets`.
 *
 * Each entry is tried in order; a 429 records a per-[applicationId] cooldown so the next
 * call skips that credential and rotates to the next already-authenticated one instead of
 * blocking on a timeout or falling straight to Cloudflare.
 */
data class DiscordAssetCredential(
    val applicationId: String,
    val authToken: String,
)

/** Cached record of a URL that failed resolution on every credential and Cloudflare. */
private data class NegativeCacheEntry(
    val expiresAtMs: Long,
)

/**
 * Resolves external image URLs (YouTube thumbnails, Play Store icons, etc.) to Discord
 * asset keys (`mp:external/...`).
 *
 * Resolution strategy (direct-first with Cloudflare fallback):
 * 1. Short-circuit already-resolved Discord asset keys (`mp:external/...`,
 *    `mp:attachments/...`) and Discord CDN URLs (`cdn.discordapp.com`,
 *    `media.discordapp.net`) — these are directly usable and skip the endpoint entirely.
 * 2. Priority: `POST https://discord.com/api/v9/applications/{app_id}/external-assets`
 *    tried across the supplied [DiscordAssetCredential] pool in order. Each credential is
 *    already authenticated for its own `application_id`. On HTTP 429, a per-`applicationId`
 *    cooldown is recorded (from `Retry-After`, clamped to
 *    [defaultRateLimitBackoffMs]..[maxRateLimitBackoffMs]) so the next call skips that
 *    credential and rotates to the next one instead of blocking. Only once every eligible
 *    credential is exhausted (cooldown, missing auth, or non-2xx/empty) does resolution
 *    fall back to Cloudflare.
 * 3. Fallback: the Cloudflare Worker endpoint configured via [cloudflareImageEndpoint]
 *    (`GET <endpoint>?url=<imageUrl>`), returning plain-text `mp:external/...` or JSON
 *    containing `external_asset_path`.
 *
 * Presence-update latency protection:
 * - [requestTimeoutMs] bounds every network call so a slow or blackholed host never
 *   stalls a presence tick.
 * - Single-flight coalescing: concurrent [resolve] calls for the same URL share one
 *   in-flight [Deferred], avoiding duplicate network calls during a presence burst.
 * - Negative cache: URLs failing on every credential and Cloudflare are cached for
 *   [failureCacheTtlMs] so repeated presence ticks don't keep re-hitting dead URLs.
 *   [clearNegativeCache] resets it (e.g., on user-requested refresh).
 * - [CancellationException] is always rethrown; never swallowed or converted to failure.
 *
 * When all endpoints fail, [resolve] returns `null` so the caller cleanly omits
 * `largeImage`/`smallImage` instead of pushing an invalid key that Discord renders
 * as `[?]`.
 *
 * Note: the injected [HttpClient] must have [HttpTimeout] installed for the per-request
 * `timeout { ... }` blocks to take effect (see [AppModule]).
 */
class ExternalAssetResolver(
    private val httpClient: HttpClient,
    private val json: Json,
    private val cloudflareImageEndpoint: String,
    private val logger: Logger,
    private val requestTimeoutMs: Long = 2_500L,
    private val defaultRateLimitBackoffMs: Long = 15_000L,
    private val maxRateLimitBackoffMs: Long = 60_000L,
    private val failureCacheTtlMs: Long = 45_000L,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    /** Per-applicationId epoch-ms until which direct Discord calls are skipped due to a previous HTTP 429. */
    private val discordBlockedUntilByAppId = ConcurrentHashMap<String, Long>()

    /** URLs that failed on every credential and Cloudflare, keyed by URL, with negative-cache expiry. */
    private val failedUrls = ConcurrentHashMap<String, NegativeCacheEntry>()

    /** In-flight lookups keyed by URL, used for single-flight coalescing. */
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

    /**
     * Resolves [imageUrl] to a Discord asset key.
     *
     * @param credentials Already-authenticated (applicationId, authToken) candidates tried
     *   in priority order. The first usable non-cooldown credential is used for direct
     *   Discord; on 429 its applicationId is cooled down and the next credential is tried.
     *   When blank or all credentials are unavailable/in cooldown, only Cloudflare
     *   (if configured) is attempted.
     *
     * @return a non-blank asset key such as `mp:external/<id>` on success, or `null` when
     *   [imageUrl] is blank, neither endpoint is available/configured, or all fail.
     *
     * @throws CancellationException if the coroutine is cancelled (propagated, never swallowed).
     */
    suspend fun resolve(
        imageUrl: String,
        credentials: List<DiscordAssetCredential>,
    ): String? {
        val trimmedUrl = imageUrl.trim()
        if (trimmedUrl.isEmpty()) return null

        logger.d("ExternalAssetResolver", "resolve: url=$trimmedUrl credentialCount=${credentials.size}")

        // Short-circuit: already-resolved Discord asset keys need no resolution.
        if (trimmedUrl.startsWith("mp:external/", ignoreCase = true) ||
            trimmedUrl.startsWith("mp:attachments/", ignoreCase = true)) {
            return trimmedUrl
        }

        // Short-circuit: URLs already hosted on Discord's CDN are directly usable by
        // Discord; skip the external-assets endpoint entirely to avoid wasted calls.
        if (trimmedUrl.contains("cdn.discordapp.com", ignoreCase = true) ||
            trimmedUrl.contains("media.discordapp.net", ignoreCase = true)) {
            return null
        }

        val currentTime = nowMs()

        // Negative-cache hit: return null immediately, no network calls, while inside TTL.
        failedUrls[trimmedUrl]?.let { entry ->
            if (currentTime < entry.expiresAtMs) {
                return null
            } else {
                failedUrls.remove(trimmedUrl, entry)
            }
        }

        // Single-flight: if another coroutine is already resolving this URL, share its result.
        inFlight[trimmedUrl]?.let { return it.await() }

        val deferred = CompletableDeferred<String?>()
        val existing = inFlight.putIfAbsent(trimmedUrl, deferred)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val resolved = resolveAcrossCredentials(
                imageUrl = trimmedUrl,
                credentials = credentials,
            )
            if (resolved.isNullOrBlank()) {
                // Cache the failure so subsequent presence ticks skip re-resolution until TTL expires.
                failedUrls[trimmedUrl] = NegativeCacheEntry(expiresAtMs = nowMs() + failureCacheTtlMs)
                deferred.complete(null)
                null
            } else {
                failedUrls.remove(trimmedUrl)
                val clean = resolved.trim()
                deferred.complete(clean)
                clean
            }
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (_: Exception) {
            // Unexpected failure: treat like a resolution failure and negative-cache the URL.
            failedUrls[trimmedUrl] = NegativeCacheEntry(expiresAtMs = nowMs() + failureCacheTtlMs)
            deferred.complete(null)
            null
        } finally {
            inFlight.remove(trimmedUrl, deferred)
        }
    }

    /** Clears the negative cache and all per-appId 429 cooldowns. Exposed for tests and user-initiated refresh. */
    fun clearNegativeCache() {
        failedUrls.clear()
        discordBlockedUntilByAppId.clear()
    }

    /**
     * Tries direct Discord across the credential pool in order, skipping credentials whose
     * applicationId is currently in a 429 cooldown window. Returns the first non-blank asset
     * path, or null so the caller falls through to Cloudflare.
     *
     * An empty authToken is allowed — Discord will respond 401/403, and resolution will
     * rotate to the next credential or fall back to Cloudflare.
     */
    private suspend fun resolveAcrossCredentials(
        imageUrl: String,
        credentials: List<DiscordAssetCredential>,
    ): String? {
        val seenAppIds = HashSet<String>(credentials.size)

        for (cred in credentials) {
            val appId = cred.applicationId.trim()
            val token = cred.authToken.trim()
            // An empty appId is allowed: OAuth2 users may have a token but no explicit
            // application ID. Discord returns 404 for the empty path, after which we
            // rotate to the next credential / Cloudflare (see tryResolveDirectDiscord).
            if (!seenAppIds.add(appId)) continue

            val blockedUntil = discordBlockedUntilByAppId[appId] ?: 0L
            if (nowMs() < blockedUntil) {
                logger.d("ExternalAssetResolver", "Skipping appId $appId: in 429 cooldown until $blockedUntil ms")
                continue
            }

            logger.d("ExternalAssetResolver", "Trying direct Discord external-assets for appId=$appId url=$imageUrl")
            val assetPath = tryResolveDirectDiscord(
                imageUrl = imageUrl,
                applicationId = appId,
                authToken = token,
            )
            if (!assetPath.isNullOrBlank()) {
                logger.d("ExternalAssetResolver", "Direct Discord resolved asset key: $assetPath for url=$imageUrl")
                return assetPath
            }
        }

        // All eligible credentials exhausted (cooldown, missing auth, or non-2xx/empty).
        logger.d("ExternalAssetResolver", "All Discord credentials exhausted (count=${credentials.size}) for url=$imageUrl; falling back to Cloudflare Worker")
        return tryResolveViaCloudflare(imageUrl)
    }

    /**
     * Calls Discord `POST /api/v9/applications/{app_id}/external-assets` with the image URL
     * and Authorization header. On HTTP 429, records a per-[applicationId] cooldown so
     * subsequent calls skip that credential and rotate to the next one.
     *
     * Triggers rotation (returns null) on:
     * - network/DNS/TLS/timeout exceptions,
     * - non-success status codes (401, 403, 429, 5xx, ...),
     * - empty/unparseable body or blank `external_asset_path`.
     */
    private suspend fun tryResolveDirectDiscord(
        imageUrl: String,
        applicationId: String,
        authToken: String,
    ): String? {
        // applicationId may be empty if user has OAuth2 token but no explicit app ID.
        // authToken is required - Discord will respond 401/403 if invalid, and resolution
        // will rotate to the next credential or fall back to Cloudflare.
        if (authToken.isEmpty()) return null

        return try {
            val response = httpClient.post(
                "https://discord.com/api/v9/applications/$applicationId/external-assets",
            ) {
                timeout {
                    requestTimeoutMillis = this@ExternalAssetResolver.requestTimeoutMs
                }
                header(HttpHeaders.Authorization, authToken)
                contentType(ContentType.Application.Json)
                setBody(DiscordExternalAssetRequest(urls = listOf(imageUrl)))
            }

            when {
                response.status == HttpStatusCode.TooManyRequests -> {
                    val retryAfterMs = parseRetryAfterMs(response.headers[HttpHeaders.RetryAfter])
                        ?: defaultRateLimitBackoffMs
                    val clampedBackoff = retryAfterMs.coerceIn(1_000L, maxRateLimitBackoffMs)
                    discordBlockedUntilByAppId[applicationId] = nowMs() + clampedBackoff
                    logger.d("ExternalAssetResolver", "Discord 429 for appId=$applicationId; cooling down for $clampedBackoff ms, will rotate to next credential")
                    null
                }

                !response.status.isSuccess() -> {
                    // Surface the status and a short body so a wrong OAuth2 token/appId is
                    // diagnosable instead of silently falling through to Cloudflare.
                    val errorBody = runCatching { response.bodyAsText() }.getOrDefault("").take(300)
                    logger.d("ExternalAssetResolver", "Discord external-assets failed: status=${response.status} appId=$applicationId body='$errorBody' for url=$imageUrl")
                    null
                }

                else -> {
                    val items = runCatching {
                        response.body<List<DiscordExternalAssetItem>>()
                    }.getOrNull() ?: return null

                    // Discord returns `external/<id>/<url>` while the worker returns
                    // `mp:external/<id>/<url>`. Normalize both to the canonical mp: form
                    // and keep the URL suffix — Discord's media proxy needs it.
                    val rawPath = items.firstOrNull()?.externalAssetPath?.trim()
                    val key = normalizeDiscordExternalAssetKey(rawPath)
                    if (key == null) {
                        logger.d("ExternalAssetResolver", "Discord external-assets returned invalid/empty asset path for url=$imageUrl: '$rawPath'")
                    } else {
                        logger.d("ExternalAssetResolver", "Discord external-assets resolved asset key: $key for url=$imageUrl")
                    }
                    key
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Connection failure, DNS/TLS error, or timeout: rotate to next credential / Cloudflare.
            null
        }
    }

    /**
     * Calls the Cloudflare Worker image endpoint with `?url=<imageUrl>`.
     *
     * Accepts:
     * - plain-text `mp:external/...` response, or
     * - JSON body with `external_asset_path` (single object or a list).
     *
     * Returns null on missing/blank endpoint, non-success status, empty body, or blank path.
     */
    private suspend fun tryResolveViaCloudflare(imageUrl: String): String? {
        if (cloudflareImageEndpoint.isBlank()) return null

        return try {
            val response = httpClient.get(cloudflareImageEndpoint) {
                timeout {
                    requestTimeoutMillis = this@ExternalAssetResolver.requestTimeoutMs
                }
                parameter("url", imageUrl)
            }
            if (!response.status.isSuccess()) {
                logger.d("ExternalAssetResolver", "Cloudflare Worker failed: status=${response.status} endpoint=$cloudflareImageEndpoint for url=$imageUrl")
                return null
            }

            val rawBody = response.bodyAsText().trim()
            logger.d("ExternalAssetResolver", "Cloudflare Worker raw body for url=$imageUrl: '${rawBody.take(500)}' (len=${rawBody.length})")
            if (rawBody.isEmpty()) return null

            val parsedPath = runCatching {
                when {
                    rawBody.startsWith("[") ->
                        json.decodeFromString<List<DiscordExternalAssetItem>>(rawBody)
                            .firstOrNull()
                            ?.externalAssetPath
                    rawBody.startsWith("{") ->
                        json.decodeFromString<DiscordExternalAssetItem>(rawBody)
                            ?.externalAssetPath
                            ?: json.decodeFromString<DiscordExternalAssetIdResponse>(rawBody)
                                ?.id
                    else -> rawBody.trim('"')
                }
            }.getOrNull()?.trim()

            // The worker returns `{"id":"mp:external/<id>/<source-url>"}`. The URL suffix
            // is part of Discord's canonical external-asset key, so validate the asset ID
            // and preserve the suffix rather than rejecting keys containing "https/".
            val key = normalizeDiscordExternalAssetKey(parsedPath)
            if (key == null) {
                logger.d("ExternalAssetResolver", "Cloudflare Worker returned invalid/empty asset key: '$parsedPath' for url=$imageUrl — rejecting")
                return null
            }
            logger.d("ExternalAssetResolver", "Cloudflare Worker resolved asset key: $key for url=$imageUrl")
            key
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses Discord's `Retry-After` header. Discord sends seconds (e.g. `"5"` or `"1.5"`);
     * returns null when absent or unparsable so the caller applies the default backoff.
     */
    private fun parseRetryAfterMs(headerValue: String?): Long? {
        val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        raw.toDoubleOrNull()?.let { seconds ->
            if (seconds > 0.0) return (seconds * 1_000.0).toLong()
        }
        return null
    }
}
