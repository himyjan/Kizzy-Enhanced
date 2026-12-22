package com.himyjan.kizzy.feature_rpc_base.services.teal

import com.himyjan.kizzy.preference.Prefs
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
 * Submits plays to the user's teal.fm PDS repository via `com.atproto.repo.putRecord`.
 *
 * Unlike ListenBrainz/Last.fm (centralized API key + session key), teal.fm writes
 * directly to the user's own PDS via AT Protocol. The client holds the resolved
 * [TealSession] (handle, DID, PDS URL, access/refresh JWTs) and performs:
 * - `com.atproto.repo.putRecord` with collection `fm.teal.alpha.feed.play`
 * - Automatic session refresh on `ExpiredToken` (401)
 * - create-only (`swapRecord: null`) to avoid duplicate plays on retry
 *
 * Credentials are never logged; JWTs and app passwords are masked in diagnostics.
 *
 * Each provider opens its own independent OkHttp client connection — TealScrobbleClient
 * receives an injected [OkHttpClient] that is shared within this provider but isolated
 * from Last.fm, Libre.fm, ListenBrainz, Koito, Rocksky, Maloja, and Pleroma clients,
 * so no socket/connection pool is shared between providers.
 */
@Singleton
class TealScrobbleClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val json: Json,
    private val userAgent: String = "$SUBMISSION_CLIENT_AGENT/$SUBMISSION_CLIENT_VERSION",
) {

    /**
     * Helper to safely extract string content from a JsonElement?.
     */
    private fun JsonElement?.strContent(): String? = (this as? JsonPrimitive)?.content

    /**
     * Submits a completed play (`fm.teal.alpha.feed.play`) to the user's PDS.
     *
     * @param session the authenticated teal.fm session (DID, PDS URL, access JWT)
     * @param artist track artist
     * @param track track name
     * @param album album name (optional)
     * @param durationMs track duration in milliseconds (optional)
     * @param timestampMs listen start time in epoch milliseconds
     * @param appId optional app/package ID used for stable record-key derivation
     * @param mbids optional MusicBrainz identifiers
     * @return [SubmitTealResult.Success] with the record URI, or an error result
     */
    suspend fun submitPlay(
        session: TealSession,
        artist: String,
        track: String,
        album: String?,
        durationMs: Long?,
        timestampMs: Long,
        appId: String?,
        mbids: TealMbids = TealMbids(),
    ): SubmitTealResult = withContext(Dispatchers.IO) {
        val cleanArtist = artist.trim()
        val cleanTrack = track.trim()
        if (cleanArtist.isEmpty() || cleanTrack.isEmpty()) {
            return@withContext SubmitTealResult.Error(
                code = null,
                message = "Artist name and track name must not be blank",
            )
        }
        val rkey = tealRecordKey(cleanArtist, cleanTrack, appId, timestampMs)
        val record = buildTealPlayRecord(
            artist = cleanArtist,
            track = cleanTrack,
            album = album,
            durationMs = durationMs,
            timestampMs = timestampMs,
            submissionClientAgent = userAgent,
            mbids = mbids,
        )
        submitRecord(session, rkey, record)
    }

    private suspend fun submitRecord(
        session: TealSession,
        rkey: String,
        record: JsonObject,
    ): SubmitTealResult {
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
                    200 -> {
                        val body = resp.body.string()
                        val obj = json.parseToJsonElement(body) as? JsonObject
                        val uri = obj?.get("uri")?.strContent()
                            ?: "putRecord accepted"
                        SubmitTealResult.Success(uri)
                    }
                    401, 400 -> {
                        val error = resp.body.string().ifBlank { null }
                        SubmitTealResult.SessionExpired(
                            message = error ?: "Session expired or invalid",
                        )
                    }
                    429 -> {
                        val retrySeconds = resp.header("Retry-After")
                            ?.toLongOrNull()?.coerceAtLeast(0L)
                        SubmitTealResult.RateLimited(retrySeconds)
                    }
                    else -> SubmitTealResult.Error(
                        code = resp.code,
                        message = resp.body.string().ifBlank { null }
                            ?: "HTTP ${resp.code}",
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Exception) {
            SubmitTealResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting play",
            )
        }
    }

    /** Resolves a handle → DID + PDS URL (public API, no auth needed). */
    suspend fun resolveHandle(handle: String): TealApiClient.ResolvedIdentity {
        val cleanHandle = handle.trim().removePrefix("@").lowercase()
        if (cleanHandle.isBlank()) {
            throw IllegalArgumentException("Handle cannot be empty")
        }

        // Step 1: Resolve handle → DID via public API
        var resolvedDid: String = ""
        val resolveUrl = "https://public.api.bsky.app/xrpc/com.atproto.identity.resolveHandle?handle=$cleanHandle"
        val resolveRequest = Request.Builder().url(resolveUrl).header("User-Agent", userAgent).get().build()
        val resolveCall = okHttpClient.newCall(resolveRequest)
        val resolveResponse = resolveCall.execute()
        try {
            resolveResponse.use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalArgumentException("Failed to resolve handle: HTTP ${resp.code}")
                }
                val body = resp.body.string()
                val obj = json.parseToJsonElement(body) as? JsonObject
                    ?: throw IllegalArgumentException("Invalid handle resolution response")
                resolvedDid = obj["did"]?.strContent()
                    ?: throw IllegalArgumentException("Handle resolution returned no DID")
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("Network error resolving handle: ${e.message}")
        }

        // Step 2: Fetch DID document → PDS endpoint
        var resolvedPdsUrl: String = ""
        val docUrl = when {
            resolvedDid.startsWith("did:plc:") -> "https://plc.directory/$resolvedDid"
            resolvedDid.startsWith("did:web:") -> {
                val didPart = resolvedDid.removePrefix("did:web:")
                "https://$didPart/.well-known/did.json"
            }
            else -> throw IllegalArgumentException("Unsupported DID method: $resolvedDid")
        }
        val docRequest = Request.Builder().url(docUrl).header("User-Agent", userAgent).get().build()
        val docCall = okHttpClient.newCall(docRequest)
        val docResponse = docCall.execute()
        try {
            docResponse.use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalArgumentException("Failed to fetch DID document: HTTP ${resp.code}")
                }
                val docObj = json.parseToJsonElement(resp.body.string()) as? JsonObject
                    ?: throw IllegalArgumentException("Invalid DID document")
                val services = docObj["service"] as? JsonArray
                    ?: throw IllegalArgumentException("DID document has no service entries")
                val pdsService = services
                    .mapNotNull { it as? JsonObject }
                    .firstOrNull { svc: JsonObject ->
                        svc["id"]?.strContent() in setOf("#atproto_pds", "$resolvedDid#atproto_pds") &&
                            svc["type"]?.strContent() == "AtprotoPersonalDataServer"
                    }
                    ?: throw IllegalArgumentException("No PDS service found for this account")
                val endpoint = pdsService["serviceEndpoint"]?.strContent()
                    ?: throw IllegalArgumentException("PDS service endpoint is missing")
                resolvedPdsUrl = httpsOrigin(endpoint)
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("Network error fetching DID document: ${e.message}")
        }

        return TealApiClient.ResolvedIdentity(did = resolvedDid, handle = cleanHandle, pdsUrl = resolvedPdsUrl)
    }

    /** Creates a session via `com.atproto.server.createSession`. */
    suspend fun createSession(
        pdsUrl: String,
        did: String,
        appPassword: String,
    ): TealSession {
        val requestBody = buildJsonObject {
            put("identifier", did)
            put("password", appPassword)
        }.toString()
        val request = Request.Builder()
            .url("$pdsUrl/xrpc/com.atproto.server.createSession")
            .header("Content-Type", "application/json")
            .header("User-Agent", userAgent)
            .post(requestBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = okHttpClient.newCall(request)
        val response = call.execute()
        return try {
            response.use { resp ->
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    val error = extractError(body)
                    when (resp.code) {
                        401, 400 -> throw IllegalArgumentException("Authentication failed: $error")
                        429 -> throw IllegalArgumentException("Rate limited: $error")
                        else -> throw IllegalArgumentException("Session creation failed: $error (HTTP ${resp.code})")
                    }
                }
                val obj = json.parseToJsonElement(body) as? JsonObject
                    ?: throw IllegalArgumentException("Invalid session creation response")
                val didFromResp = obj["did"]?.strContent()
                    ?: throw IllegalArgumentException("Session response missing DID")
                if (didFromResp != did) {
                    throw IllegalArgumentException("PDS returned a different account")
                }
                val active = obj["active"]?.strContent()?.toBoolean() != false
                if (!active) {
                    throw IllegalArgumentException("This account is not active")
                }
                TealSession(
                    did = did,
                    handle = obj["handle"]?.strContent() ?: did,
                    pds = pdsUrl,
                    accessJwt = obj["accessJwt"]?.strContent()
                        ?: throw IllegalArgumentException("Session response missing accessJwt"),
                    refreshJwt = obj["refreshJwt"]?.strContent()
                        ?: throw IllegalArgumentException("Session response missing refreshJwt"),
                )
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("Network error creating session: ${e.message}")
        }
    }

    /** Refreshes an expired session via `com.atproto.server.refreshSession`. */
    suspend fun refreshSession(session: TealSession): TealSession {
        val request = Request.Builder()
            .url("${session.pds}/xrpc/com.atproto.server.refreshSession")
            .header("Authorization", "Bearer ${session.refreshJwt}")
            .header("User-Agent", userAgent)
            .get()
            .build()

        val call = okHttpClient.newCall(request)
        val response = call.execute()
        return try {
            response.use { resp ->
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    val error = extractError(body)
                    throw IllegalArgumentException("Session refresh failed: $error")
                }
                val obj = json.parseToJsonElement(body) as? JsonObject
                    ?: throw IllegalArgumentException("Invalid refresh response")
                val refreshedDid = obj["did"]?.strContent()
                    ?: throw IllegalArgumentException("Refresh response missing DID")
                if (refreshedDid != session.did) {
                    throw IllegalArgumentException("PDS returned a different account on refresh")
                }
                TealSession(
                    did = session.did,
                    handle = obj["handle"]?.strContent() ?: session.handle,
                    pds = session.pds,
                    accessJwt = obj["accessJwt"]?.strContent()
                        ?: throw IllegalArgumentException("Refresh response missing accessJwt"),
                    refreshJwt = obj["refreshJwt"]?.strContent()
                        ?: throw IllegalArgumentException("Refresh response missing refreshJwt"),
                )
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("Network error refreshing session: ${e.message}")
        }
    }

    private fun extractError(body: String): String {
        return try {
            val obj = json.parseToJsonElement(body) as? JsonObject
            val error = obj?.get("error")?.strContent()
                ?: obj?.get("message")?.strContent()
                ?: "Unknown error"
            error
        } catch (_: Exception) {
            "Unknown error"
        }
    }

    /**
     * Ensures a PDS URL uses HTTPS and has no path/query/fragment.
     */
    private fun httpsOrigin(value: String): String {
        try {
            val url = java.net.URL(value)
            require(url.protocol == "https") { "PDS must use HTTPS" }
            require(url.userInfo.isBlank()) { "PDS URL must not contain credentials" }
            require(url.query.isNullOrBlank()) { "PDS URL must not contain query parameters" }
            require(url.ref.isNullOrBlank()) { "PDS URL must not contain fragments" }
            require(url.path in listOf("", "/")) { "PDS URL must not contain a path" }
            require(url.host.isNotBlank() && url.host != "localhost") { "Invalid PDS host" }
            return value.trimEnd('/')
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid PDS URL: $value")
        }
    }
}

/** Result of submitting a play to teal.fm. */
sealed interface SubmitTealResult {
    /** The play was accepted by the PDS. [recordUri] is the AT Protocol URI if available. */
    data class Success(val recordUri: String?) : SubmitTealResult

    /** The request was rate-limited. [retryAfterSeconds] is the suggested wait in seconds. */
    data class RateLimited(val retryAfterSeconds: Long?) : SubmitTealResult

    /** The session token is expired or invalid. The session must be refreshed or re-created. */
    data class SessionExpired(val message: String) : SubmitTealResult

    /** An unexpected error occurred. */
    data class Error(val code: Int?, val message: String) : SubmitTealResult
}
