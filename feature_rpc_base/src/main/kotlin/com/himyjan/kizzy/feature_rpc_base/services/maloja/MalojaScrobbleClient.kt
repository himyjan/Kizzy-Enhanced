package com.himyjan.kizzy.feature_rpc_base.services.maloja

import com.himyjan.kizzy.preference.Prefs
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
 * Submits scrobbles to a self-hosted Maloja instance via its native `/apis/mlj_1` API.
 *
 * Maloja is a self-hosted music scrobble database and statistics backend. It supports
 * multiple API interfaces:
 * - Native Maloja API: `POST /apis/mlj_1/newscrobble` (JSON body)
 * - ListenBrainz-compatible: `POST /apis/listenbrainz/1/submit-listens`
 * - GNU FM / Audioscrobbler-compatible: various endpoints
 *
 * This client uses the native Maloja API (`/apis/mlj_1/newscrobble`) with JSON body,
 * authenticated with a per-client API key.
 *
 * Each provider opens its own independent OkHttp client connection — MalojaScrobbleClient
 * receives an injected [OkHttpClient] that is shared within this provider but isolated
 * from other scrobbler providers.
 *
 * The API key is never logged; it is masked in diagnostics.
 */
@Singleton
class MalojaScrobbleClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val json: Json,
) {

    private val userAgent = "$SUBMISSION_CLIENT_AGENT/$SUBMISSION_CLIENT_VERSION"

    /**
     * Normalizes a Maloja base URL by stripping trailing slashes.
     */
    fun normalizeBaseUrl(baseUrl: String): String {
        return baseUrl.trim().removeSuffix("/")
    }

    /**
     * Builds the full new-scrobble endpoint URL from a normalized base URL.
     */
    fun newScrobbleUrl(baseUrl: String): String {
        val normalized = normalizeBaseUrl(baseUrl)
        // If user already included /apis/mlj_1, don't double it
        return if (normalized.contains("/apis/mlj_1")) {
            "$normalized/newscrobble"
        } else {
            "$normalized/apis/mlj_1/newscrobble"
        }
    }

    /**
     * Submits a scrobble to Maloja via `POST /apis/mlj_1/newscrobble`.
     *
     * @param baseUrl normalized Maloja base URL
     * @param apiKey per-client API key from Maloja Web UI
     * @param artist track artist
     * @param track track name
     * @param album album name (optional)
     * @param timestamp listen start time in epoch seconds
     * @param durationMs track duration in milliseconds (optional)
     * @return [SubmitMalojaResult] indicating success or error
     */
    suspend fun scrobble(
        baseUrl: String,
        apiKey: String,
        artist: String,
        track: String,
        timestamp: Long,
        album: String? = null,
        durationMs: Long? = null,
    ): SubmitMalojaResult = withContext(Dispatchers.IO) {
        val cleanArtist = artist.trim()
        val cleanTrack = track.trim()
        if (cleanArtist.isEmpty() || cleanTrack.isEmpty()) {
            return@withContext SubmitMalojaResult.Error(
                code = null,
                message = "Artist name and track name must not be blank",
            )
        }
        if (apiKey.isBlank()) {
            return@withContext SubmitMalojaResult.Error(
                code = null,
                message = "Maloja API key is not configured",
            )
        }

        val url = newScrobbleUrl(baseUrl)
        val requestBody = buildJsonObject {
            put("time", timestamp)
            put("artists", buildJsonArray {
                add(buildJsonObject {
                    put("name", cleanArtist)
                })
            })
            put("title", cleanTrack)
            album?.takeIf { it.isNotBlank() }?.let { put("album", it) }
            // Maloja's native API expects duration in seconds, matching `time`.
            durationMs?.takeIf { it > 0 }?.let { put("duration", it / 1_000L) }
            put("submission_client", SUBMISSION_CLIENT_AGENT)
            put("submission_client_version", SUBMISSION_CLIENT_VERSION)
        }.toString()

        val request = Request.Builder()
            .url(url)
            .header("X-Api-Key", apiKey)
            .header("User-Agent", userAgent)
            .header("Content-Type", "application/json")
            .post(requestBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = okHttpClient.newCall(request)
        val response = call.execute()
        return@withContext try {
            response.use { resp ->
                when (resp.code) {
                    200, 201 -> SubmitMalojaResult.Success
                    401 -> SubmitMalojaResult.AuthFailure(
                        message = resp.body.string().ifBlank { null } ?: "Invalid Maloja API key"
                    )
                    429 -> {
                        val retrySeconds = resp.header("Retry-After")
                            ?.toLongOrNull()?.coerceAtLeast(0L)
                        SubmitMalojaResult.RateLimited(retrySeconds)
                    }
                    else -> SubmitMalojaResult.Error(
                        code = resp.code,
                        message = resp.body.string().ifBlank { null }
                            ?: "HTTP ${resp.code}",
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Exception) {
            SubmitMalojaResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting to Maloja",
            )
        }
    }

    private fun buildJsonArray(block: JsonArrayBuilder.() -> Unit): kotlinx.serialization.json.JsonArray {
        val builder = JsonArrayBuilder()
        block(builder)
        return builder.build()
    }

    private class JsonArrayBuilder {
        private val items = mutableListOf<Any>()
        fun add(item: Any) = items.add(item)
        fun build(): kotlinx.serialization.json.JsonArray {
            return kotlinx.serialization.json.JsonArray(items.map { item ->
                when (item) {
                    is JsonObject -> item
                    else -> throw IllegalArgumentException("Unsupported item type: ${item::class}")
                }
            })
        }
    }
}

/** Result of submitting a scrobble to Maloja. */
sealed interface SubmitMalojaResult {
    /** The scrobble was accepted by Maloja. */
    object Success : SubmitMalojaResult

    /** The request was rate-limited. [retryAfterSeconds] is the suggested wait in seconds. */
    data class RateLimited(val retryAfterSeconds: Long?) : SubmitMalojaResult

    /** The API key is invalid or missing. */
    data class AuthFailure(val message: String) : SubmitMalojaResult

    /** An unexpected error occurred. */
    data class Error(val code: Int?, val message: String) : SubmitMalojaResult
}
