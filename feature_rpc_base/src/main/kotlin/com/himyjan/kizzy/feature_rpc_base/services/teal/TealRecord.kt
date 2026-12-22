package com.himyjan.kizzy.feature_rpc_base.services.teal

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.security.MessageDigest
import kotlin.text.Charsets.UTF_8
import kotlin.time.Instant

/**
 * Stable record key across retries, process restarts and batches.
 *
 * The key is derived from artist + track + optional appId + timestamp, so replaying the
 * same listen after a network failure won't create duplicate records in the user's PDS
 * repository (the PDS `swapRecord: null` precondition also enforces create-only).
 */
internal fun tealRecordKey(
    artist: String,
    track: String,
    appId: String?,
    timestampMs: Long,
): String {
    if (timestampMs !in 1..8_000_000_000_000L) {
        throw IllegalArgumentException("Invalid listen timestamp.")
    }
    if (artist.isBlank() || track.isBlank()) {
        throw IllegalArgumentException("Artist and track must not be blank.")
    }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$artist\u0000$track\u0000${appId.orEmpty()}".toByteArray(UTF_8))
    // 2-bit clock from the first two digest bytes keeps collisions rare across retries.
    val clock = ((digest[0].toInt() and 0xFF) shl 2) or (digest[1].toInt() and 3)
    var value = (timestampMs * 1000 shl 10) or clock.toLong()
    val alphabet = "234567abcdefghijklmnopqrstuvwxyz"
    return CharArray(13).also { chars ->
        for (i in chars.lastIndex downTo 0) {
            chars[i] = alphabet[(value and 31).toInt()]
            value = value ushr 5
        }
    }.joinToString("")
}

/**
 * Builds an [fm.teal.alpha.feed.play](https://docs.teal.fm/lexicons/fm.teal.alpha.feed.play)
 * JSON object from a normalized [ScrobbleTrack].
 *
 * Required fields: `$type`, `trackName`, `playedTime`.
 * Optional fields: `artists`, `releaseName`, `duration`, `recordingMbId`, `releaseMbId`,
 * `trackMbId`, `submissionClientAgent`.
 */
internal fun buildTealPlayRecord(
    artist: String,
    track: String,
    album: String?,
    durationMs: Long?,
    timestampMs: Long,
    submissionClientAgent: String,
    mbids: TealMbids = TealMbids(),
): JsonObject = buildJsonObject {
    validateTealFields(artist, track, album)
    put("\$type", TEAL_PLAY)
    put("trackName", track)
    putJsonArray("artists") {
        if (artist.isNotBlank()) {
            add(buildJsonObject {
                put("artistName", artist)
                mbids.artistMbId?.let { put("artistMbId", it) }
            })
        }
    }
    album?.takeIf { it.isNotBlank() }?.let { put("releaseName", it) }
    mbids.recordingMbId?.let { put("recordingMbId", it) }
    mbids.releaseMbId?.let { put("releaseMbId", it) }
    mbids.trackMbId?.let { put("trackMbId", it) }
    durationMs?.takeIf { it > 0 }?.let { put("duration", it / 1000) }
    // playedTime is the listen's start time in ISO-8601, not the submit time.
    put("playedTime", Instant.fromEpochMilliseconds(timestampMs).toString())
    put("submissionClientAgent", submissionClientAgent)
}

internal fun validateTealFields(artist: String, track: String, album: String?) {
    if (track.isBlank()) {
        throw IllegalArgumentException("Track name is empty for teal.fm.")
    }
    if (track.toByteArray(UTF_8).size > 256) {
        throw IllegalArgumentException("Track name is too long for teal.fm.")
    }
    if (artist.toByteArray(UTF_8).size > 256) {
        throw IllegalArgumentException("Artist name is too long for teal.fm.")
    }
    if (album?.toByteArray(UTF_8)?.size ?: 0 > 256) {
        throw IllegalArgumentException("Album name is too long for teal.fm.")
    }
}

/** Optional MusicBrainz identifiers carried through from the media source. */
data class TealMbids(
    val artistMbId: String? = null,
    val recordingMbId: String? = null,
    val releaseMbId: String? = null,
    val trackMbId: String? = null,
)

internal const val TEAL_STATUS = "fm.teal.actor.status"
