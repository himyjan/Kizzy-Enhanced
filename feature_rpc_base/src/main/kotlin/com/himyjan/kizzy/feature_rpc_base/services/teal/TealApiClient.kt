package com.himyjan.kizzy.feature_rpc_base.services.teal

import com.himyjan.kizzy.preference.Prefs
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import java.net.URL
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * teal.fm API errors. Response bodies are never surfaced in messages since they may
 * contain authentication secrets.
 */
sealed class TealApiException(override val message: String, val status: Int) : Exception(message) {
    class AuthRequired(message: String, status: Int = 401) : TealApiException(message, status)
    class RateLimited(message: String, status: Int = 429) : TealApiException(message, status)
    class Invalid(message: String, status: Int = 400) : TealApiException(message, status)
    class Network(message: String, cause: Throwable) : TealApiException(message, -1)
    class Unexpected(message: String, status: Int) : TealApiException(message, status)
}

/**
 * The teal.fm play lexicon record type.
 */
internal const val TEAL_PLAY = "fm.teal.alpha.feed.play"

/**
 * Client for teal.fm (AT Protocol / Bluesky account system).
 *
 * Responsibilities:
 * - Resolve a user handle to its DID and PDS endpoint via public API
 * - Create an AT Protocol session (createSession) using handle + app password
 * - Refresh the session via refreshSession when the access JWT expires
 * - Write fm.teal.alpha.feed.play records via com.atproto.repo.putRecord
 *
 * All credentials (handle, DID, PDS URL, session token) are owned by the caller
 * (Prefs); this client only performs network operations and never logs secrets.
 */
class TealApiClient(
    private val httpClient: HttpClient,
    private val json: Json,
) {

    /** Resolves an AT Protocol handle to its DID and PDS endpoint. */
    data class ResolvedIdentity(
        val did: String,
        val handle: String,
        val pdsUrl: String,
    )

    /** Helper to safely extract string content from a JsonElement?. */
    private fun JsonElement?.strContent(): String? = (this as? JsonPrimitive)?.content

    /**
     * Resolves [handle] to a DID and PDS URL.
     *
     * Steps:
     * 1. Query `https://public.api.bsky.app/xrpc/com.atproto.identity.resolveHandle?handle=...`
     * 2. Fetch the DID document and extract the `#atproto_pds` service endpoint
     * 3. Return the DID, normalized handle, and PDS base URL
     */
    suspend fun resolveHandle(handle: String): ResolvedIdentity = withContext(Dispatchers.IO) {
        val cleanHandle = handle.trim().removePrefix("@").lowercase()
        if (cleanHandle.isBlank()) {
            throw TealApiException.Invalid("Handle cannot be empty")
        }

        // Step 1: Resolve handle → DID via public API
        val didDocUrl: String = try {
            val resolveResponse = httpClient.get("https://public.api.bsky.app/xrpc/com.atproto.identity.resolveHandle") {
                url {
                    parameter("handle", cleanHandle)
                }
            }
            val body = resolveResponse.bodyAsText()
            if (resolveResponse.status.value !in 200..299) {
                throw TealApiException.AuthRequired("Failed to resolve handle: HTTP ${resolveResponse.status.value}")
            }
            val obj = json.parseToJsonElement(body) as? JsonObject
                ?: throw TealApiException.Invalid("Invalid handle resolution response")
            obj["did"]?.strContent()
                ?: throw TealApiException.Invalid("Handle resolution returned no DID")
        } catch (e: TealApiException) {
            throw e
        } catch (e: Exception) {
            throw TealApiException.Network("Network error resolving handle: ${e.message}", e)
        }

        // Step 2: Fetch DID document → PDS endpoint
        val pdsUrl: String = try {
            val docUrl = when {
                didDocUrl.startsWith("did:plc:") -> "https://plc.directory/$didDocUrl"
                didDocUrl.startsWith("did:web:") -> {
                    val didPart = didDocUrl.removePrefix("did:web:")
                    "https://$didPart/.well-known/did.json"
                }
                else -> throw TealApiException.Invalid("Unsupported DID method: $didDocUrl")
            }
            val docResponse = httpClient.get(docUrl) {
                url {
                    // ensure HTTPS only
                }
            }
            if (docResponse.status.value !in 200..299) {
                throw TealApiException.Invalid("Failed to fetch DID document: HTTP ${docResponse.status.value}")
            }
            val docObj = json.parseToJsonElement(docResponse.bodyAsText()) as? JsonObject
                ?: throw TealApiException.Invalid("Invalid DID document")
            val services = docObj["service"] as? JsonArray
                ?: throw TealApiException.Invalid("DID document has no service entries")
            val pdsService = services
                .mapNotNull { it as? JsonObject }
                .firstOrNull { svc: JsonObject ->
                    svc["id"]?.strContent() in setOf("#atproto_pds", "$didDocUrl#atproto_pds") &&
                        svc["type"]?.strContent() == "AtprotoPersonalDataServer"
                }
                ?: throw TealApiException.Invalid("No PDS service found for this account")
            val endpoint = pdsService["serviceEndpoint"]?.strContent()
                ?: throw TealApiException.Invalid("PDS service endpoint is missing")
            httpsOrigin(endpoint)
        } catch (e: TealApiException) {
            throw e
        } catch (e: Exception) {
            throw TealApiException.Network("Network error fetching DID document: ${e.message}", e)
        }

        ResolvedIdentity(did = didDocUrl, handle = cleanHandle, pdsUrl = pdsUrl)
    }

    /**
     * Creates an AT Protocol session via `com.atproto.server.createSession`.
     *
     * Returns a [TealSession] with access/refresh JWTs. The caller (Prefs layer) is
     * responsible for persisting the session; this client does not store it.
     */
    suspend fun createSession(
        pdsUrl: String,
        did: String,
        appPassword: String,
    ): TealSession = withContext(Dispatchers.IO) {
        try {
            val response = httpClient.post("$pdsUrl/xrpc/com.atproto.server.createSession") {
                header("Content-Type", "application/json")
                setBody(
                    buildJsonObject {
                        put("identifier", did)
                        put("password", appPassword)
                    }.toString()
                )
            }
            val body = response.bodyAsText()
            if (response.status.value !in 200..299) {
                val error = extractError(body)
                when (response.status.value) {
                    401, 400 -> throw TealApiException.AuthRequired(
                        "Authentication failed: $error", response.status.value
                    )
                    429 -> throw TealApiException.RateLimited(
                        "Rate limited: $error", response.status.value
                    )
                    else -> throw TealApiException.Unexpected(
                        "Session creation failed: $error", response.status.value
                    )
                }
            }
            val obj = json.parseToJsonElement(body) as? JsonObject
                ?: throw TealApiException.Invalid("Invalid session creation response")
            val didFromResp = obj["did"]?.strContent()
                ?: throw TealApiException.Invalid("Session response missing DID")
            if (didFromResp != did) {
                throw TealApiException.Invalid("PDS returned a different account")
            }
            val active = obj["active"]?.strContent()?.toBoolean() != false
            if (!active) {
                throw TealApiException.Invalid("This account is not active")
            }
            TealSession(
                did = did,
                handle = obj["handle"]?.strContent() ?: did,
                pds = pdsUrl,
                accessJwt = obj["accessJwt"]?.strContent()
                    ?: throw TealApiException.Invalid("Session response missing accessJwt"),
                refreshJwt = obj["refreshJwt"]?.strContent()
                    ?: throw TealApiException.Invalid("Session response missing refreshJwt"),
            )
        } catch (e: TealApiException) {
            throw e
        } catch (e: Exception) {
            throw TealApiException.Network("Network error creating session: ${e.message}", e)
        }
    }

    /**
     * Refreshes an expired session via `com.atproto.server.refreshSession`.
     *
     * Returns a new [TealSession] with rotated access/refresh JWTs.
     */
    suspend fun refreshSession(session: TealSession): TealSession = withContext(Dispatchers.IO) {
        try {
            val response = httpClient.post("${session.pds}/xrpc/com.atproto.server.refreshSession") {
                bearerAuth(session.refreshJwt)
            }
            val body = response.bodyAsText()
            if (response.status.value !in 200..299) {
                val error = extractError(body)
                throw TealApiException.AuthRequired(
                    "Session refresh failed: $error", response.status.value
                )
            }
            val obj = json.parseToJsonElement(body) as? JsonObject
                ?: throw TealApiException.Invalid("Invalid refresh response")
            val refreshedDid = obj["did"]?.strContent()
                ?: throw TealApiException.Invalid("Refresh response missing DID")
            if (refreshedDid != session.did) {
                throw TealApiException.Invalid("PDS returned a different account on refresh")
            }
            TealSession(
                did = session.did,
                handle = obj["handle"]?.strContent() ?: session.handle,
                pds = session.pds,
                accessJwt = obj["accessJwt"]?.strContent()
                    ?: throw TealApiException.Invalid("Refresh response missing accessJwt"),
                refreshJwt = obj["refreshJwt"]?.strContent()
                    ?: throw TealApiException.Invalid("Refresh response missing refreshJwt"),
            )
        } catch (e: TealApiException) {
            throw e
        } catch (e: Exception) {
            throw TealApiException.Network("Network error refreshing session: ${e.message}", e)
        }
    }

    /**
     * Writes a record to the user's PDS repository via `com.atproto.repo.putRecord`.
     *
     * If the access token is expired (ExpiredToken), automatically refreshes once and
     * retries. Returns the record URI on success.
     */
    suspend fun putRecord(
        session: TealSession,
        collection: String,
        rkey: String,
        record: JsonObject,
    ): String = withContext(Dispatchers.IO) {
        val result = putRecordOnce(session, collection, rkey, record)
        when (val error = result.exceptionOrNull()) {
            null -> result.getOrThrow()
            is TealApiException.AuthRequired -> {
                if (error.status == 400 || error.status == 401) {
                    // Token expired — refresh once and retry
                    val refreshed = refreshSession(session)
                    putRecordOnce(refreshed, collection, rkey, record).getOrThrow()
                } else {
                    throw error
                }
            }
            else -> throw error
        }
    }

    private suspend fun putRecordOnce(
        session: TealSession,
        collection: String,
        rkey: String,
        record: JsonObject,
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                put("repo", session.did)
                put("collection", collection)
                put("rkey", rkey)
                put("record", record)
                // createOnly: do not replace an existing play record
                put("swapRecord", kotlinx.serialization.json.JsonNull)
            }
            val response = httpClient.post("${session.pds}/xrpc/com.atproto.repo.putRecord") {
                header("Content-Type", "application/json")
                bearerAuth(session.accessJwt)
                setBody(body.toString())
            }
            val bodyText = response.bodyAsText()
            if (response.status.value !in 200..299) {
                val error = extractError(bodyText)
                when (response.status.value) {
                    401, 400 -> throw TealApiException.AuthRequired(
                        "putRecord failed: $error", response.status.value
                    )
                    429 -> throw TealApiException.RateLimited(
                        "Rate limited: $error", response.status.value
                    )
                    else -> throw TealApiException.Unexpected(
                        "putRecord failed: $error", response.status.value
                    )
                }
            }
            val obj = json.parseToJsonElement(bodyText) as? JsonObject
                ?: throw TealApiException.Invalid("Invalid putRecord response")
            val uri = obj["uri"]?.strContent()
                ?: throw TealApiException.Invalid("putRecord response missing URI")
            Result.success(uri)
        } catch (e: TealApiException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(TealApiException.Network("putRecord network error: ${e.message}", e))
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
            val url = URL(value)
            require(url.protocol == "https") { "PDS must use HTTPS" }
            require(url.userInfo.isBlank()) { "PDS URL must not contain credentials" }
            require(url.query.isNullOrBlank()) { "PDS URL must not contain query parameters" }
            require(url.ref.isNullOrBlank()) { "PDS URL must not contain fragments" }
            require(url.path in listOf("", "/")) { "PDS URL must not contain a path" }
            require(url.host.isNotBlank() && url.host != "localhost") { "Invalid PDS host" }
            return value.trimEnd('/')
        } catch (e: Exception) {
            throw TealApiException.Invalid("Invalid PDS URL: $value")
        }
    }

    /** Error models serialized from AT Protocol error responses. */
    @Serializable
    private data class ErrorResponse(
        @SerialName("error") val error: String? = null,
        @SerialName("message") val message: String? = null,
    )
}
