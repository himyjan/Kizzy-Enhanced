package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The type of listen being submitted to ListenBrainz.
 *
 * - [PLAYING_NOW]: Temporary "now playing" state. No [listenedAtSeconds] is sent.
 * - [SINGLE]: A permanent scrobble. Requires [listenedAtSeconds] (Unix epoch seconds).
 */
@Serializable
enum class ListenType {
    @SerialName("playing_now")
    PLAYING_NOW,

    @SerialName("single")
    SINGLE,
}

/**
 * Request body for `POST /1/submit-listens`.
 *
 * @property listenType Either [ListenType.PLAYING_NOW] or [ListenType.SINGLE].
 * @property payload One or more listen items (typically one per request).
 */
@Serializable
data class SubmitListensRequest(
    @SerialName("listen_type")
    val listenType: ListenType,
    @SerialName("payload")
    val payload: List<ListenPayloadItem>,
)

/**
 * A single listen item within a [SubmitListensRequest].
 *
 * @property listenedAtSeconds Unix epoch seconds. Required for [ListenType.SINGLE],
 *   omitted (null) for [ListenType.PLAYING_NOW].
 * @property trackMetadata The track being scrobbled or marked as now-playing.
 */
@Serializable
data class ListenPayloadItem(
    @SerialName("listened_at")
    val listenedAtSeconds: Long? = null,
    @SerialName("track_metadata")
    val trackMetadata: ListenTrackMetadata,
)

/**
 * Track metadata for a ListenBrainz listen submission.
 *
 * @property artistName Artist name.
 * @property trackName Track name.
 * @property releaseName Album/release name (optional).
 * @property additionalInfo Additional playback context (optional).
 */
@Serializable
data class ListenTrackMetadata(
    @SerialName("artist_name")
    val artistName: String,
    @SerialName("track_name")
    val trackName: String,
    @SerialName("release_name")
    val releaseName: String? = null,
    @SerialName("additional_info")
    val additionalInfo: ListenAdditionalInfo? = null,
)

/**
 * Additional playback context for a ListenBrainz listen submission.
 *
 * @property mediaPlayer Media player package name or identifier (optional).
 * @property submissionClient Client identifier, e.g. "Kizzy-Enhanced".
 * @property submissionClientVersion App version string (optional).
 * @property durationMs Track duration in milliseconds (optional, only when > 0).
 */
@Serializable
data class ListenAdditionalInfo(
    @SerialName("media_player")
    val mediaPlayer: String? = null,
    @SerialName("submission_client")
    val submissionClient: String = "Kizzy-Enhanced",
    @SerialName("submission_client_version")
    val submissionClientVersion: String? = null,
    @SerialName("duration_ms")
    val durationMs: Long? = null,
)

/**
 * Result of submitting one or more listens to ListenBrainz.
 */
sealed interface SubmitListenResult {
    /** The listen(s) were accepted by ListenBrainz. */
    data object Success : SubmitListenResult

    /** The request was rate-limited. [retryAfterSeconds] is the suggested wait time in seconds. */
    data class RateLimited(val retryAfterSeconds: Long?) : SubmitListenResult

    /** The user token is invalid or missing. */
    data class Unauthorized(val message: String) : SubmitListenResult

    /** An unexpected error occurred. */
    data class Error(val code: Int?, val message: String) : SubmitListenResult
}