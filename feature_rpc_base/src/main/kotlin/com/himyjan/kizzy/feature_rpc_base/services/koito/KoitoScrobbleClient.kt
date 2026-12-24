package com.himyjan.kizzy.feature_rpc_base.services.koito

import com.himyjan.kizzy.preference.Prefs
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val SUBMISSION_CLIENT_AGENT = "Kizzy-Enhanced"
private const val SUBMISSION_CLIENT_VERSION = "1.0"
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * Submits listens to a self-hosted Koito instance (ListenBrainz-compatible API).
 *
 * Koito is a self-hosted ListenBrainz-compatible scrobbler. It accepts the same
 * [submit-listens](https://listenbrainz.readthedocs.io/en/latest/submit-listens/) API
 * as ListenBrainz, but at a custom base URL and authenticated with a Koito-generated
 * API key instead of a ListenBrainz user token.
 *
 * Each provider opens its own independent OkHttp client connection — KoitoScrobbleClient
 * receives an injected [OkHttpClient] that is shared within this provider but isolated
 * from other scrobbler providers, so no socket/connection pool is shared between providers.
 *
 * The API key is never logged; it is masked in diagnostics.
 */
@Singleton
class KoitoScrobbleClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val json: Json,
) {

    private val userAgent = "$SUBMISSION_CLIENT_AGENT/$SUBMISSION_CLIENT_VERSION"

    /**
     * Normalizes a Koito base URL by stripping trailing slashes and ensuring no duplicate
     * `/apis/listenbrainz` path segments.
     */
    fun normalizeBaseUrl(baseUrl: String): String {
        var url = baseUrl.trim()
            .removeSuffix("/")
        // If user included /apis/listenbrainz or /apis/listenbrainz/1, strip it to avoid doubling
        if (url.contains("/apis/listenbrainz")) {
            url = url.substringBefore("/apis/listenbrainz").removeSuffix("/")
        }
        return url
    }

    /**
     * Builds the full submit-listens endpoint URL from a normalized base URL.
     */
    fun submitListensUrl(baseUrl: String): String {
        val normalized = normalizeBaseUrl(baseUrl)
        return "$normalized/apis/listenbrainz/1/submit-listens"
    }

    /**
     * Submits a single scrobble (`listen_type = "single"`) to Koito.
     *
     * @param baseUrl normalized Koito base URL
     * @param apiKey Koito API key (used as the ListenBrainz-style token)
     * @param artist track artist
     * @param track track name
     * @param timestamp listen start time in epoch seconds
     * @param album album name (optional)
     * @param durationMs track duration in milliseconds (optional)
     * @return [SubmitKoitoResult] indicating success, rate-limit, auth failure, or error
     */
    suspend fun scrobbleSingle(
        baseUrl: String,
        apiKey: String,
        artist: String,
        track: String,
        timestamp: Long,
        album: String? = null,
        durationMs: Long? = null,
    ): SubmitKoitoResult = withContext(Dispatchers.IO) {
        val cleanArtist = artist.trim()
        val cleanTrack = track.trim()
        if (cleanArtist.isEmpty() || cleanTrack.isEmpty()) {
            return@withContext SubmitKoitoResult.Error(
                code = null,
                message = "Artist name and track name must not be blank",
            )
        }
        if (apiKey.isBlank()) {
            return@withContext SubmitKoitoResult.Error(
                code = null,
                message = "Koito API key is not configured",
            )
        }

        val url = submitListensUrl(baseUrl)
        val requestBody = buildJsonObject {
            put("listen_type", "single")
            put("payload", buildJsonObject {
                put("listened_at", timestamp)
                put("track_metadata", buildJsonObject {
                    put("artist_name", cleanArtist)
                    put("track_name", cleanTrack)
                    album?.takeIf { it.isNotBlank() }?.let { put("release_name", it) }
                    put("additional_info", buildJsonObject {
                        durationMs?.takeIf { it > 0 }?.let { put("duration_ms", it) }
                        put("submission_client", SUBMISSION_CLIENT_AGENT)
                        put("submission_client_version", SUBMISSION_CLIENT_VERSION)
                    })
                })
            })
        }.toString()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Token $apiKey")
            .header("User-Agent", userAgent)
            .header("Content-Type", "application/json")
            .post(requestBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = okHttpClient.newCall(request)
        val response = call.execute()
        return@withContext try {
            response.use { resp ->
                when (resp.code) {
                    200, 201, 204 -> SubmitKoitoResult.Success
                    401 -> SubmitKoitoResult.AuthFailure(
                        message = resp.body.string().ifBlank { null } ?: "Invalid Koito API key"
                    )
                    429 -> {
                        val retrySeconds = resp.header("Retry-After")
                            ?.toLongOrNull()?.coerceAtLeast(0L)
                        SubmitKoitoResult.RateLimited(retrySeconds)
                    }
                    else -> SubmitKoitoResult.Error(
                        code = resp.code,
                        message = resp.body.string().ifBlank { null }
                            ?: "HTTP ${resp.code}",
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Exception) {
            SubmitKoitoResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting to Koito",
            )
        }
    }

    /**
     * Submits a now-playing update (`listen_type = "playing_now"`) to Koito.
     */
    suspend fun updateNowPlaying(
        baseUrl: String,
        apiKey: String,
        artist: String,
        track: String,
        album: String? = null,
        durationMs: Long? = null,
    ): SubmitKoitoResult = withContext(Dispatchers.IO) {
        val cleanArtist = artist.trim()
        val cleanTrack = track.trim()
        if (cleanArtist.isEmpty() || cleanTrack.isEmpty()) {
            return@withContext SubmitKoitoResult.Error(
                code = null,
                message = "Artist name and track name must not be blank",
            )
        }
        if (apiKey.isBlank()) {
            return@withContext SubmitKoitoResult.Error(
                code = null,
                message = "Koito API key is not configured",
            )
        }

        val url = submitListensUrl(baseUrl)
        val requestBody = buildJsonObject {
            put("listen_type", "playing_now")
            put("payload", buildJsonObject {
                put("track_metadata", buildJsonObject {
                    put("artist_name", cleanArtist)
                    put("track_name", cleanTrack)
                    album?.takeIf { it.isNotBlank() }?.let { put("release_name", it) }
                    put("additional_info", buildJsonObject {
                        durationMs?.takeIf { it > 0 }?.let { put("duration_ms", it) }
                        put("submission_client", SUBMISSION_CLIENT_AGENT)
                        put("submission_client_version", SUBMISSION_CLIENT_VERSION)
                    })
                })
            })
        }.toString()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Token $apiKey")
            .header("User-Agent", userAgent)
            .header("Content-Type", "application/json")
            .post(requestBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = okHttpClient.newCall(request)
        val response = call.execute()
        return@withContext try {
            response.use { resp ->
                when (resp.code) {
                    200, 201, 204 -> SubmitKoitoResult.Success
                    401 -> SubmitKoitoResult.AuthFailure(
                        message = resp.body.string().ifBlank { null } ?: "Invalid Koito API key"
                    )
                    429 -> {
                        val retrySeconds = resp.header("Retry-After")
                            ?.toLongOrNull()?.coerceAtLeast(0L)
                        SubmitKoitoResult.RateLimited(retrySeconds)
                    }
                    else -> SubmitKoitoResult.Error(
                        code = resp.code,
                        message = resp.body.string().ifBlank { null }
                            ?: "HTTP ${resp.code}",
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Exception) {
            SubmitKoitoResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting now-playing to Koito",
            )
        }
    }
}

/** Result of submitting a listen to Koito. */
sealed interface SubmitKoitoResult {
    /** The listen was accepted by Koito. */
    object Success : SubmitKoitoResult

    /** The request was rate-limited. [retryAfterSeconds] is the suggested wait in seconds. */
    data class RateLimited(val retryAfterSeconds: Long?) : SubmitKoitoResult

    /** The API key is invalid or missing. */
    data class AuthFailure(val message: String) : SubmitKoitoResult

    /** An unexpected error occurred. */
    data class Error(val code: Int?, val message: String) : SubmitKoitoResult
}
