package com.himyjan.kizzy.feature_rpc_base.services.pleroma

import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
 * Submits scrobbles to a Pleroma instance via `POST /api/v1/pleroma/scrobble`.
 *
 * ⚠️ WARNING: Pleroma's scrobble endpoint is marked as **deprecated** in official
 * documentation and may be removed or changed without notice. Different Pleroma
 * instances may have it enabled or disabled. This client is marked experimental
 * and should be used with caution.
 *
 * Each provider opens its own independent OkHttp client connection — PleromaScrobbleClient
 * receives an injected [OkHttpClient] that is shared within this provider but isolated
 * from other scrobbler providers.
 *
 * The OAuth token is never logged; it is masked in diagnostics.
 */
@Singleton
class PleromaScrobbleClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val json: Json,
) {

    private val userAgent = "$SUBMISSION_CLIENT_AGENT/$SUBMISSION_CLIENT_VERSION"

    /**
     * Normalizes a Pleroma base URL by stripping trailing slashes.
     */
    fun normalizeBaseUrl(baseUrl: String): String {
        return baseUrl.trim().removeSuffix("/")
    }

    /**
     * Builds the full scrobble endpoint URL from a normalized base URL.
     */
    fun scrobbleUrl(baseUrl: String): String {
        val normalized = normalizeBaseUrl(baseUrl)
        return "$normalized/api/v1/pleroma/scrobble"
    }

    /**
     * Submits a scrobble to Pleroma via `POST /api/v1/pleroma/scrobble`.
     *
     * @param baseUrl normalized Pleroma base URL
     * @param oauthToken Pleroma OAuth bearer token
     * @param artist track artist
     * @param track track name
     * @param album album name (optional)
     * @param timestamp listen start time in epoch seconds
     * @param durationMs track duration in milliseconds (optional)
     * @return [SubmitPleromaResult] indicating success or error
     */
    suspend fun scrobble(
        baseUrl: String,
        oauthToken: String,
        artist: String,
        track: String,
        timestamp: Long,
        album: String? = null,
        durationMs: Long? = null,
    ): SubmitPleromaResult = withContext(Dispatchers.IO) {
        val cleanArtist = artist.trim()
        val cleanTrack = track.trim()
        if (cleanArtist.isEmpty() || cleanTrack.isEmpty()) {
            return@withContext SubmitPleromaResult.Error(
                code = null,
                message = "Artist name and track name must not be blank",
            )
        }
        if (oauthToken.isBlank()) {
            return@withContext SubmitPleromaResult.Error(
                code = null,
                message = "Pleroma OAuth token is not configured",
            )
        }

        val url = scrobbleUrl(baseUrl)
        val requestBody = buildJsonObject {
            put("artist", cleanArtist)
            put("track", cleanTrack)
            put("timestamp", timestamp)
            album?.takeIf { it.isNotBlank() }?.let { put("album", it) }
            durationMs?.takeIf { it > 0 }?.let { put("duration_ms", durationMs) }
        }.toString()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $oauthToken")
            .header("User-Agent", userAgent)
            .header("Content-Type", "application/json")
            .post(requestBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = okHttpClient.newCall(request)
        val response = call.execute()
        return@withContext try {
            response.use { resp ->
                when (resp.code) {
                    200, 201, 204 -> SubmitPleromaResult.Success
                    401 -> SubmitPleromaResult.AuthFailure(
                        message = resp.body.string().ifBlank { null } ?: "Invalid Pleroma OAuth token"
                    )
                    403 -> SubmitPleromaResult.AuthFailure(
                        message = "Pleroma scrobbling is forbidden on this instance"
                    )
                    404, 405, 501 -> SubmitPleromaResult.InstanceUnsupported(
                        message = "Pleroma scrobble endpoint not available on this instance"
                    )
                    429 -> {
                        val retrySeconds = resp.header("Retry-After")
                            ?.toLongOrNull()?.coerceAtLeast(0L)
                        SubmitPleromaResult.RateLimited(retrySeconds)
                    }
                    else -> SubmitPleromaResult.Error(
                        code = resp.code,
                        message = resp.body.string().ifBlank { null }
                            ?: "HTTP ${resp.code}",
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Exception) {
            SubmitPleromaResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting to Pleroma",
            )
        }
    }
}

/** Result of submitting a scrobble to Pleroma. */
sealed interface SubmitPleromaResult {
    /** The scrobble was accepted by Pleroma. */
    object Success : SubmitPleromaResult

    /** The request was rate-limited. [retryAfterSeconds] is the suggested wait in seconds. */
    data class RateLimited(val retryAfterSeconds: Long?) : SubmitPleromaResult

    /** The OAuth token is invalid or missing. */
    data class AuthFailure(val message: String) : SubmitPleromaResult

    /** The Pleroma instance does not support scrobbling (404/405/501). */
    data class InstanceUnsupported(val message: String) : SubmitPleromaResult

    /** An unexpected error occurred. */
    data class Error(val code: Int?, val message: String) : SubmitPleromaResult
}
