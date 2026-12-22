package com.himyjan.kizzy.feature_rpc_base.services.rocksky

import com.himyjan.kizzy.feature_rpc_base.services.teal.TealApiClient
import com.himyjan.kizzy.feature_rpc_base.services.teal.TealScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.teal.TealSession
import com.himyjan.kizzy.feature_rpc_base.services.teal.buildTealPlayRecord
import com.himyjan.kizzy.feature_rpc_base.services.teal.tealRecordKey
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val SUBMISSION_CLIENT_AGENT = "Kizzy-Enhanced"
private const val SUBMISSION_CLIENT_VERSION = "1.0"
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * Rocksky record collection NSID.
 */
internal const val ROCKSKY_SCRABBLE = "app.rocksky.scrobble"

/**
 * Submits scrobbles to Rocksky via AT Protocol PDS `com.atproto.repo.putRecord`.
 *
 * Rocksky is an AT Protocol / Atmosphere music tracking platform. Like teal.fm, it writes
 * directly to the user's PDS repository, but uses a different lexicon
 * (`app.rocksky.scrobble`) with different field names and types.
 *
 * Key differences from teal.fm:
 * - Record key field is `tid` instead of a custom base32 key
 * - Duration is in milliseconds (not seconds)
 * - Multiple artists supported as an array
 * - External streaming links (Spotify, Apple Music, etc.)
 * - ISRC and MBID fields
 *
 * Each provider opens its own independent OkHttp client connection.
 */
@Singleton
class RockskyScrobbleClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val tealScrobbleClient: TealScrobbleClient,
    private val json: Json,
) {

    private val userAgent = "$SUBMISSION_CLIENT_AGENT/$SUBMISSION_CLIENT_VERSION"

    /**
     * Submits a scrobble to Rocksky's PDS.
     *
     * @param session the authenticated Rocksky session (DID, PDS URL, access JWT)
     * @param artist track artist
     * @param track track name
     * @param album album name (optional)
     * @param durationMs track duration in milliseconds
     * @param timestampMs listen start time in epoch milliseconds
     * @param appId optional app/package ID
     * @param externalUrl external streaming URL (Spotify, Apple Music, YouTube, etc.)
     * @param isrc International Standard Recording Code (optional)
     * @param mbid MusicBrainz recording ID (optional)
     * @return [SubmitRockskyResult] indicating success or error
     */
    suspend fun scrobble(
        session: TealSession,
        artist: String,
        track: String,
        album: String?,
        durationMs: Long?,
        timestampMs: Long,
        appId: String?,
        externalUrl: String? = null,
        isrc: String? = null,
        mbid: String? = null,
    ): SubmitRockskyResult = withContext(Dispatchers.IO) {
        val cleanArtist = artist.trim()
        val cleanTrack = track.trim()
        if (cleanArtist.isEmpty() || cleanTrack.isEmpty()) {
            return@withContext SubmitRockskyResult.Error(
                code = null,
                message = "Artist name and track name must not be blank",
            )
        }

        // Rocksky uses a simple timestamp-based record key
        val rkey = "$timestampMs-${cleanArtist.take(10).filter { !it.isWhitespace() }}-${cleanTrack.take(10).filter { !it.isWhitespace() }}"
        val record = buildRockskyScrobbleRecord(
            artist = cleanArtist,
            track = cleanTrack,
            album = album,
            durationMs = durationMs,
            timestampMs = timestampMs,
            submissionClientAgent = userAgent,
            externalUrl = externalUrl,
            isrc = isrc,
            mbid = mbid,
        )
        submitRecord(session, rkey, record)
    }

    private suspend fun submitRecord(
        session: TealSession,
        rkey: String,
        record: JsonObject,
    ): SubmitRockskyResult {
        val bodyJson = json.encodeToString(record)
        val request = Request.Builder()
            .url("${session.pds}/xrpc/com.atproto.repo.putRecord")
            .header("Authorization", "Bearer ${session.accessJwt}")
            .header("User-Agent", userAgent)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = okHttpClient.newCall(request)
        val response = call.execute()
        return try {
            response.use { resp ->
                when (resp.code) {
                    200 -> SubmitRockskyResult.Success
                    401, 400 -> {
                        val error = resp.body.string().ifBlank { null }
                        SubmitRockskyResult.SessionExpired(
                            message = error ?: "Session expired or invalid"
                        )
                    }
                    429 -> {
                        val retrySeconds = resp.header("Retry-After")
                            ?.toLongOrNull()?.coerceAtLeast(0L)
                        SubmitRockskyResult.RateLimited(retrySeconds)
                    }
                    else -> SubmitRockskyResult.Error(
                        code = resp.code,
                        message = resp.body.string().ifBlank { null }
                            ?: "HTTP ${resp.code}",
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Exception) {
            SubmitRockskyResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting to Rocksky",
            )
        }
    }

    /** Resolves a handle → DID + PDS URL (delegates to TealApiClient). */
    suspend fun resolveHandle(handle: String): TealApiClient.ResolvedIdentity =
        tealScrobbleClient.resolveHandle(handle)

    /** Creates a session via `com.atproto.server.createSession`. */
    suspend fun createSession(
        pdsUrl: String,
        did: String,
        appPassword: String,
    ): TealSession =
        tealScrobbleClient.createSession(pdsUrl, did, appPassword)

    /** Refreshes an expired session via `com.atproto.server.refreshSession`. */
    suspend fun refreshSession(session: TealSession): TealSession =
        tealScrobbleClient.refreshSession(session)

    /**
     * Builds an `app.rocksky.scrobble` JSON object.
     *
     * Fields: $type, creator (DID), title, artists (array), album, duration (ms),
     * createdAt (ISO-8601), isrc, mbid, externalUrl, submissionClientAgent.
     */
    private fun buildRockskyScrobbleRecord(
        artist: String,
        track: String,
        album: String?,
        durationMs: Long?,
        timestampMs: Long,
        submissionClientAgent: String,
        externalUrl: String?,
        isrc: String?,
        mbid: String?,
    ): JsonObject {
        val artistsArray = if (artist.isNotBlank()) {
            JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive(artist)))))
        } else {
            JsonArray(emptyList())
        }
        val map = mutableMapOf<String, JsonElement>(
            "\$type" to JsonPrimitive(ROCKSKY_SCRABBLE),
            "title" to JsonPrimitive(track),
            "artists" to artistsArray,
            "createdAt" to JsonPrimitive(kotlin.time.Instant.fromEpochMilliseconds(timestampMs).toString()),
            "submissionClientAgent" to JsonPrimitive(submissionClientAgent),
        )
        if (album != null && album.isNotBlank()) map["album"] = JsonPrimitive(album)
        if (durationMs != null && durationMs > 0) map["duration"] = JsonPrimitive(durationMs)
        if (isrc != null && isrc.isNotBlank()) map["isrc"] = JsonPrimitive(isrc)
        if (mbid != null && mbid.isNotBlank()) map["mbid"] = JsonPrimitive(mbid)
        if (externalUrl != null && externalUrl.isNotBlank()) map["externalUrl"] = JsonPrimitive(externalUrl)
        return JsonObject(map)
    }
}

/** Result of submitting a scrobble to Rocksky. */
sealed interface SubmitRockskyResult {
    object Success : SubmitRockskyResult
    data class RateLimited(val retryAfterSeconds: Long?) : SubmitRockskyResult
    data class SessionExpired(val message: String) : SubmitRockskyResult
    data class Error(val code: Int?, val message: String) : SubmitRockskyResult
}
