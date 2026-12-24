package com.himyjan.kizzy.feature_rpc_base.services.teal

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/** AT Protocol error codes that indicate an expired or invalid access JWT. */
private val TOKEN_EXPIRY_ERRORS = setOf(
    "ExpiredToken",
    "InvalidToken",
    "AuthenticationRequired",
)

/** Result of writing a lexicon record via `com.atproto.repo.putRecord`. */
internal sealed interface AtprotoPutResult {
    data class Success(val uri: String?) : AtprotoPutResult
    data class RateLimited(val retryAfterSeconds: Long?) : AtprotoPutResult
    data class SessionExpired(val message: String) : AtprotoPutResult
    data class Error(val code: Int?, val message: String) : AtprotoPutResult
}

/**
 * Writes a record to the user's PDS via `com.atproto.repo.putRecord`.
 *
 * AT Protocol requires the full `{ repo, collection, rkey, record }` envelope; sending the
 * bare lexicon record is rejected by every PDS. `swapRecord: null` enforces create-only
 * semantics so a retry of the same stable [rkey] cannot create duplicate scrobbles.
 *
 * On an expired access JWT (HTTP 401 or a 400 with `ExpiredToken`/`InvalidToken`), refreshes
 * the session once when a refresh JWT is available and notifies [onSessionRefreshed] so the
 * rotated tokens are persisted. Validation errors (other 400s) are reported as [AtprotoPutResult.Error]
 * rather than treating them as session expiry, which would needlessly log the user out.
 */
internal suspend fun putAtprotoRecord(
    httpClient: OkHttpClient,
    json: Json,
    userAgent: String,
    session: TealSession,
    collection: String,
    rkey: String,
    record: JsonObject,
    refreshSession: suspend (TealSession) -> TealSession?,
    onSessionRefreshed: (TealSession) -> Unit = {},
): AtprotoPutResult {
    val envelope = buildJsonObject {
        put("repo", session.did)
        put("collection", collection)
        put("rkey", rkey)
        put("record", record)
        // Create-only precondition: do not replace an existing play record on retry.
        put("swapRecord", JsonNull)
    }.toString()

    fun send(activeSession: TealSession): AtprotoPutResult {
        val request = Request.Builder()
            .url("${activeSession.pds}/xrpc/com.atproto.repo.putRecord")
            .header("Authorization", "Bearer ${activeSession.accessJwt}")
            .header("User-Agent", userAgent)
            .post(envelope.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return try {
            httpClient.newCall(request).execute().use { resp ->
                val body = resp.body.string()
                val errorCode = runCatching { (json.parseToJsonElement(body) as? JsonObject)?.get("error") }
                    .getOrNull().stringContent()
                when {
                    resp.code == 200 -> AtprotoPutResult.Success(
                        runCatching { (json.parseToJsonElement(body) as? JsonObject)?.get("uri") }
                            .getOrNull().stringContent(),
                    )
                    resp.code == 401 || (resp.code == 400 && errorCode in TOKEN_EXPIRY_ERRORS) ->
                        AtprotoPutResult.SessionExpired(body.ifBlank { errorCode ?: "Session expired" })
                    // A duplicate rkey rejected by the create-only precondition means this
                    // exact play was already written; treat it as an idempotent success.
                    resp.code == 400 && (errorCode == "InvalidSwapRecord" ||
                        body.contains("already exists", ignoreCase = true)) ->
                        AtprotoPutResult.Success(null)
                    resp.code == 429 -> AtprotoPutResult.RateLimited(
                        resp.header("Retry-After")?.toLongOrNull()?.coerceAtLeast(0L)
                    )
                    else -> AtprotoPutResult.Error(
                        code = resp.code,
                        message = body.ifBlank { "HTTP ${resp.code}" },
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Exception) {
            AtprotoPutResult.Error(
                code = null,
                message = throwable.message ?: "Network error submitting record",
            )
        }
    }

    val first = send(session)
    if (first !is AtprotoPutResult.SessionExpired || session.refreshJwt.isBlank()) return first
    return try {
        val refreshed = refreshSession(session)
        if (refreshed == null) first
        else {
            onSessionRefreshed(refreshed)
            send(refreshed)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        first
    }
}

private fun JsonElement?.stringContent(): String? = (this as? JsonPrimitive)?.content
