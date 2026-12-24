package com.himyjan.kizzy.feature_rpc_base.services.lastfm

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import java.io.Closeable
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.Logger
import org.slf4j.LoggerFactory

private const val LASTFM_API_BASE_URL = "https://ws.audioscrobbler.com/2.0/"
private const val LIBREFM_API_BASE_URL = "https://libre.fm/2.0/"
private const val MAX_API_RETRIES = 3

const val DEFAULT_LASTFM_API_KEY = "d678407da0340da567478a3e5645f864"
const val DEFAULT_LASTFM_SECRET = "7c3200d4a626f3d546da37eecd0849a2"

// Libre.fm API credentials (registered for Kizzy Enhanced).
const val DEFAULT_LIBREFM_API_KEY = "8158e915047740ec314737cd452febe1"
const val DEFAULT_LIBREFM_SECRET = "14e44a74da6fdca8ca708b716d1e2b39"

/**
 * Shared client for Last.fm and Libre.fm scrobbling APIs (`/2.0/`).
 *
 * Handles MD5 API signatures, structured error parsing, token/session state,
 * and exponential retry backoff for transient failures.
 */
open class LastFMandLibreFMApiClient(
    private val apiBaseUrl: String,
    private val serviceName: String,
) : Closeable {

    private val credentialLock = Any()

    @Volatile
    private var apiKey: String = ""

    @Volatile
    private var secret: String = ""

    /** Current session key, set after successful authentication. */
    @Volatile
    var sessionKey: String? = null

    /** Whether the client has credentials and an active session key. */
    val isAuthenticated: Boolean
        get() = isInitialized() && !sessionKey.isNullOrBlank()

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    @Volatile
    private var httpClientInstance: HttpClient? = null

    private fun getOrCreateHttpClient(): HttpClient {
        httpClientInstance?.let { return it }
        synchronized(credentialLock) {
            httpClientInstance?.let { return it }
            return HttpClient(OkHttp) {
                install(ContentNegotiation) {
                    json(json)
                }
                install(HttpTimeout) {
                    connectTimeoutMillis = 10_000
                    requestTimeoutMillis = 30_000
                    socketTimeoutMillis = 30_000
                }
                defaultRequest {
                    url(apiBaseUrl)
                    header(HttpHeaders.UserAgent, "Kizzy/1.0")
                }
                engine {
                    config {
                        followRedirects(true)
                        retryOnConnectionFailure(true)
                        callTimeout(45, TimeUnit.SECONDS)
                    }
                }
                expectSuccess = false
            }.also { httpClientInstance = it }
        }
    }

    private val logger: Logger = LoggerFactory.getLogger(serviceName)

    /**
     * Executes a scrobbling API call with exponential retry backoff (1s, 2s)
     * for transient network/server errors while immediately rethrowing client/auth errors.
     */
    private suspend fun <T> apiCallWithRetry(call: suspend () -> T): T? {
        var delayMs = 1_000L
        var lastError: String? = null
        for (attempt in 1..MAX_API_RETRIES) {
            val result = try {
                call()
            } catch (e: LastFmException) {
                lastError = e.errorMessage
                // Do not retry HTTP 4xx client errors or Last.fm auth/invalid-param error codes.
                if (e.code in 400..499 || e.code in setOf(4, 6, 9, 10, 13, 26)) throw e
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message
                null
            }
            if (result != null) return result
            if (attempt < MAX_API_RETRIES) {
                logger.debug("$serviceName API call attempt $attempt failed, retrying in ${delayMs}ms")
                delay(delayMs.milliseconds)
                delayMs *= 2L
            }
        }
        logger.warn("$serviceName API call failed after $MAX_API_RETRIES attempts: $lastError")
        return null
    }

    /** Initializes API credentials. */
    fun init(apiKey: String, secret: String) {
        synchronized(credentialLock) {
            this.apiKey = apiKey.trim()
            this.secret = secret.trim()
        }
    }

    /** Returns `true` if both `apiKey` and `secret` are non-blank. */
    fun isInitialized(): Boolean = apiKey.isNotBlank() && secret.isNotBlank()

    private fun Map<String, String>.apiSig(secret: String): String {
        val sorted = toSortedMap()
        val toHash = sorted.entries.joinToString("") { it.key + it.value } + secret
        val digest = MessageDigest.getInstance("MD5").digest(toHash.toByteArray(StandardCharsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                append(String.format(Locale.ROOT, "%02x", byte))
            }
        }
    }

    private fun tryParseLastFmError(responseBody: String): LastFmError? {
        val trimmed = responseBody.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val element = json.parseToJsonElement(trimmed)
            val obj: JsonObject = element as? JsonObject ?: return null
            val errorCode = obj["error"]?.jsonPrimitive?.intOrNull ?: return null
            val message = obj["message"]?.jsonPrimitive?.content ?: "Unknown Last.fm error"
            LastFmError(error = errorCode, message = message)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun validateResponse(responseCode: Int, responseBody: String, retryAfterSeconds: Long? = null) {
        if (responseCode !in 200..299) {
            val parsedError = tryParseLastFmError(responseBody)
            if (parsedError != null) {
                throw LastFmException(parsedError.error, parsedError.message, retryAfterSeconds)
            }
            throw LastFmException(responseCode, responseBody, retryAfterSeconds)
        }
        val parsedError = tryParseLastFmError(responseBody)
        if (parsedError != null) {
            throw LastFmException(parsedError.error, parsedError.message, retryAfterSeconds)
        }
    }

    internal fun decodeSessionResponse(responseBody: String): LastFmSession {
        tryParseLastFmError(responseBody)?.let { error ->
            throw LastFmException(error.error, error.message)
        }
        return json.decodeFromString<LastFmSessionResponse>(responseBody).session
    }

    private fun buildPostData(
        method: String,
        sessionKey: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): String {
        val currentKey: String
        val currentSecret: String
        synchronized(credentialLock) {
            currentKey = apiKey
            currentSecret = secret
        }

        val params = mutableMapOf(
            "method" to method,
            "api_key" to currentKey,
        )
        sessionKey?.takeIf { it.isNotBlank() }?.let { params["sk"] = it }
        params.putAll(extra)

        val apiSig = params.apiSig(currentSecret)
        params["api_sig"] = apiSig
        params["format"] = "json"

        val utf8 = StandardCharsets.UTF_8.name()
        return params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, utf8)}=${URLEncoder.encode(v, utf8)}"
        }
    }

    private data class FormResponse(val body: String, val retryAfterSeconds: Long?)

    private suspend fun postForm(body: String): FormResponse = withContext(Dispatchers.IO) {
        val response = getOrCreateHttpClient().post {
            url(apiBaseUrl)
            header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
            setBody(body)
        }
        val responseBody = response.bodyAsText()
        val retryAfter = response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.coerceAtLeast(0L)
        validateResponse(response.status.value, responseBody, retryAfter)
        FormResponse(responseBody, retryAfter)
    }

    /** Requests an authentication token (step 1 of web/desktop auth). */
    suspend fun getToken(): LastFmTokenResponse? = apiCallWithRetry {
        val body = postForm(buildPostData("auth.getToken")).body
        json.decodeFromString<LastFmTokenResponse>(body)
    }

    /** Exchanges an authorized token for a session key (step 2 of web/desktop auth). */
    suspend fun getSession(token: String): LastFmSession? = apiCallWithRetry {
        val body = postForm(
            buildPostData(
                method = "auth.getSession",
                extra = mapOf("token" to token),
            ),
        ).body
        decodeSessionResponse(body)
    }

    /** Authenticates using username and password (mobile session auth). */
    suspend fun getMobileSession(username: String, password: String): LastFmSession? = apiCallWithRetry {
        val body = postForm(
            buildPostData(
                method = "auth.getMobileSession",
                extra = mapOf("username" to username, "password" to password),
            ),
        ).body
        decodeSessionResponse(body)
    }

    /** Submits a completed track scrobble. */
    suspend fun scrobble(
        artist: String,
        track: String,
        timestamp: Long,
        album: String? = null,
        trackNumber: Int? = null,
        duration: Int? = null,
        url: String? = null,
    ): Boolean = apiCallWithRetry {
        val currentSession = sessionKey?.takeIf { it.isNotBlank() } ?: return@apiCallWithRetry false
        postForm(
            buildPostData(
                method = "track.scrobble",
                sessionKey = currentSession,
                extra = buildMap {
                    put("artist[0]", artist)
                    put("track[0]", track)
                    put("timestamp[0]", timestamp.toString())
                    album?.takeIf { it.isNotBlank() }?.let { put("album[0]", it) }
                    trackNumber?.takeIf { it > 0 }?.let { put("trackNumber[0]", it.toString()) }
                    duration?.takeIf { it > 0 }?.let { put("duration[0]", it.toString()) }
                    url?.takeIf { it.isNotBlank() }?.let { put("url[0]", it) }
                },
            ),
        )
        true
    } != null

    /** Updates the user's current "now playing" track on the service. */
    suspend fun updateNowPlaying(
        artist: String,
        track: String,
        album: String? = null,
        trackNumber: Int? = null,
        duration: Int? = null,
        url: String? = null,
    ): Boolean = apiCallWithRetry {
        val currentSession = sessionKey?.takeIf { it.isNotBlank() } ?: return@apiCallWithRetry false
        postForm(
            buildPostData(
                method = "track.updateNowPlaying",
                sessionKey = currentSession,
                extra = buildMap {
                    put("artist", artist)
                    put("track", track)
                    album?.takeIf { it.isNotBlank() }?.let { put("album", it) }
                    trackNumber?.takeIf { it > 0 }?.let { put("trackNumber", it.toString()) }
                    duration?.takeIf { it > 0 }?.let { put("duration", it.toString()) }
                    url?.takeIf { it.isNotBlank() }?.let { put("url", it) }
                },
            ),
        )
        true
    } != null

    /** Sets or clears love status for a track. */
    suspend fun setLoveStatus(
        artist: String,
        track: String,
        love: Boolean,
    ): Boolean = apiCallWithRetry {
        val currentSession = sessionKey?.takeIf { it.isNotBlank() } ?: return@apiCallWithRetry false
        val method = if (love) "track.love" else "track.unlove"
        postForm(
            buildPostData(
                method = method,
                sessionKey = currentSession,
                extra = mapOf(
                    "artist" to artist,
                    "track" to track,
                ),
            ),
        )
        true
    } != null

    /** Closes the underlying HTTP client when no longer needed. */
    override fun close() {
        synchronized(credentialLock) {
            httpClientInstance?.close()
            httpClientInstance = null
        }
    }
}

object LastFMandLibreFM : LastFMandLibreFMApiClient(LASTFM_API_BASE_URL, "LastFM") {
    const val API_BASE_URL = "https://ws.audioscrobbler.com/2.0/"
}

object LibreFMandLibreFM : LastFMandLibreFMApiClient(LIBREFM_API_BASE_URL, "LibreFM") {
    const val API_BASE_URL = "https://libre.fm/2.0/"
}

/** Exception thrown when a Last.fm-compatible API returns an error code or non-2xx status. */
class LastFmException(
    val code: Int,
    val errorMessage: String,
    val retryAfterSeconds: Long? = null,
) : Exception("Scrobbling API error $code: $errorMessage")