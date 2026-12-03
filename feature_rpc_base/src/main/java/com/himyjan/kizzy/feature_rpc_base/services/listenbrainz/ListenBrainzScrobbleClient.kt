package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import jakarta.inject.Inject
import jakarta.inject.Singleton

private const val SUBMIT_LISTENS_URL = "https://api.listenbrainz.org/1/submit-listens"
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * Submits listens to ListenBrainz via POST /1/submit-listens.
 *
 * Every request sends [Authorization: Token <user_token>] over HTTPS and a
 * descriptive [User-Agent] header so MetaBrainz does not block the app as
 * scraper traffic. Rate-limit responses (429) are inspected for
 * [X-RateLimit-Reset-In] / [Retry-After] so callers can back off cleanly.
 *
 * @property okHttpClient HTTP client for network I/O.
 * @property json Kotlinx serialization instance for JSON encoding.
 * @property userAgent Descriptive User-Agent string sent with every request.
 */
@Singleton
class ListenBrainzScrobbleClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val json: Json,
    private val userAgent: String = "Kizzy-Enhanced/1.0 ( https://github.com/kizzy-enhanced )",
) {

    /**
     * Submit a "playing now" update (temporary state, no [listenedAtSeconds]).
     *
     * @param token ListenBrainz user token.
     * @param artistName Artist name.
     * @param trackName Track name.
     * @param releaseName Album/release name (optional).
     * @param mediaPlayer Media player package name (optional).
     * @param durationMs Track duration in milliseconds (optional).
     * @param clientVersion App version string (optional).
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
        val item = ListenPayloadItem(
            listenedAtSeconds = null,
            trackMetadata = ListenTrackMetadata(
                artistName = artistName.trim(),
                trackName = trackName.trim(),
                releaseName = releaseName?.trim()?.ifEmpty { null },
                additionalInfo = ListenAdditionalInfo(
                    mediaPlayer = mediaPlayer?.trim()?.ifEmpty { null },
                    submissionClientVersion = clientVersion,
                    durationMs = durationMs?.takeIf { it > 0 },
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
     * Submit a permanent "single" scrobble (requires [listenedAtEpochSeconds]).
     *
     * @param token ListenBrainz user token.
     * @param listenedAtEpochSeconds Unix epoch seconds when the track started.
     * @param artistName Artist name.
     * @param trackName Track name.
     * @param releaseName Album/release name (optional).
     * @param mediaPlayer Media player package name (optional).
     * @param durationMs Track duration in milliseconds (optional).
     * @param clientVersion App version string (optional).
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
        val item = ListenPayloadItem(
            listenedAtSeconds = listenedAtEpochSeconds,
            trackMetadata = ListenTrackMetadata(
                artistName = artistName.trim(),
                trackName = trackName.trim(),
                releaseName = releaseName?.trim()?.ifEmpty { null },
                additionalInfo = ListenAdditionalInfo(
                    mediaPlayer = mediaPlayer?.trim()?.ifEmpty { null },
                    submissionClientVersion = clientVersion,
                    durationMs = durationMs?.takeIf { it > 0 },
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

        runCatching {
            okHttpClient.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> SubmitListenResult.Success
                    401 -> SubmitListenResult.Unauthorized(
                        response.body.string().ifBlank { null } ?: "Unauthorized ListenBrainz token",
                    )
                    429 -> {
                        val retrySeconds = response.header("Retry-After")?.toLongOrNull()
                            ?: response.header("X-RateLimit-Reset-In")?.toLongOrNull()
                        SubmitListenResult.RateLimited(retrySeconds)
                    }
                    else -> SubmitListenResult.Error(
                        code = response.code,
                        message = response.body.string().ifBlank { null }
                            ?: "HTTP ${response.code}",
                    )
                }
            }
        }.getOrElse { throwable ->
            SubmitListenResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting listen",
            )
        }
    }
}
