package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val SUBMIT_LISTENS_URL = "https://api.listenbrainz.org/1/submit-listens"
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * Submits listens to ListenBrainz via `POST /1/submit-listens`.
 *
 * Sends `Authorization: Token <user_token>` and a descriptive `User-Agent` header.
 * Inspects `Retry-After` and `X-RateLimit-Reset-In` on HTTP 429 responses so callers
 * can back off appropriately.
 */
@Singleton
class ListenBrainzScrobbleClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val json: Json,
    private val userAgent: String = "Kizzy-Enhanced/1.0 ( https://github.com/kizzy-enhanced )",
) {

    /**
     * Submits a temporary "playing now" update (`listened_at` omitted).
     */
    suspend fun submitPlayingNow(
        token: String,
        artistName: String,
        trackName: String,
        releaseName: String? = null,
        mediaPlayer: String? = null,
        durationMs: Long? = null,
        clientVersion: String? = null,
    ): SubmitListenResult {
        val cleanArtist = artistName.trim()
        val cleanTrack = trackName.trim()
        if (cleanArtist.isEmpty() || cleanTrack.isEmpty()) {
            return SubmitListenResult.Error(
                code = null,
                message = "Artist name and track name must not be blank",
            )
        }

        val item = ListenPayloadItem(
            listenedAtSeconds = null,
            trackMetadata = ListenTrackMetadata(
                artistName = cleanArtist,
                trackName = cleanTrack,
                releaseName = releaseName?.trim()?.ifEmpty { null },
                additionalInfo = ListenAdditionalInfo(
                    mediaPlayer = mediaPlayer?.trim()?.ifEmpty { null },
                    submissionClientVersion = clientVersion?.trim()?.ifEmpty { null },
                    durationMs = durationMs?.takeIf { it > 0L },
                ),
            ),
        )
        return postListens(
            token = token,
            requestBodyModel = SubmitListensRequest(
                listenType = ListenType.PLAYING_NOW,
                payload = listOf(item),
            ),
        )
    }

    /**
     * Submits a permanent "single" scrobble with [listenedAtEpochSeconds].
     */
    suspend fun submitSingleListen(
        token: String,
        listenedAtEpochSeconds: Long,
        artistName: String,
        trackName: String,
        releaseName: String? = null,
        mediaPlayer: String? = null,
        durationMs: Long? = null,
        clientVersion: String? = null,
    ): SubmitListenResult {
        val cleanArtist = artistName.trim()
        val cleanTrack = trackName.trim()
        if (cleanArtist.isEmpty() || cleanTrack.isEmpty()) {
            return SubmitListenResult.Error(
                code = null,
                message = "Artist name and track name must not be blank",
            )
        }
        if (listenedAtEpochSeconds <= 0L) {
            return SubmitListenResult.Error(
                code = null,
                message = "listenedAtEpochSeconds must be positive",
            )
        }

        val item = ListenPayloadItem(
            listenedAtSeconds = listenedAtEpochSeconds,
            trackMetadata = ListenTrackMetadata(
                artistName = cleanArtist,
                trackName = cleanTrack,
                releaseName = releaseName?.trim()?.ifEmpty { null },
                additionalInfo = ListenAdditionalInfo(
                    mediaPlayer = mediaPlayer?.trim()?.ifEmpty { null },
                    submissionClientVersion = clientVersion?.trim()?.ifEmpty { null },
                    durationMs = durationMs?.takeIf { it > 0L },
                ),
            ),
        )
        return postListens(
            token = token,
            requestBodyModel = SubmitListensRequest(
                listenType = ListenType.SINGLE,
                payload = listOf(item),
            ),
        )
    }

    private fun parseRetryAfterSeconds(rawHeader: String?): Long? {
        val trimmed = rawHeader?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        trimmed.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        trimmed.toDoubleOrNull()?.let { seconds ->
            if (seconds.isFinite() && seconds >= 0.0) {
                return kotlin.math.ceil(seconds).toLong()
            }
        }
        return null
    }

    private suspend fun postListens(
        token: String,
        requestBodyModel: SubmitListensRequest,
    ): SubmitListenResult = withContext(Dispatchers.IO) {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) {
            return@withContext SubmitListenResult.Unauthorized("Missing ListenBrainz user token")
        }

        val bodyJson = json.encodeToString(requestBodyModel)
        val request = Request.Builder()
            .url(SUBMIT_LISTENS_URL)
            .header("Authorization", "Token $cleanToken")
            .header("User-Agent", userAgent)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            okHttpClient.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> SubmitListenResult.Success
                    401 -> SubmitListenResult.Unauthorized(
                        response.body.string().ifBlank { null } ?: "Unauthorized ListenBrainz token",
                    )

                    429 -> {
                        val retrySeconds = parseRetryAfterSeconds(response.header("Retry-After"))
                            ?: parseRetryAfterSeconds(response.header("X-RateLimit-Reset-In"))
                        SubmitListenResult.RateLimited(retrySeconds)
                    }

                    else -> SubmitListenResult.Error(
                        code = response.code,
                        message = response.body.string().ifBlank { null }
                            ?: "HTTP ${response.code}",
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Exception) {
            SubmitListenResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting listen",
            )
        }
    }
}