package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Singleton client for submitting "playing_now" and "single" listens to ListenBrainz.
 */
object ListenBrainz {

    const val API_BASE_URL = "https://api.listenbrainz.org/1/"

    private val lock = Any()

    @Volatile
    private var _userToken: String = ""

    /** Configured ListenBrainz user token. */
    val userToken: String
        get() = _userToken

    /** Whether a non-blank ListenBrainz user token is configured. */
    val isAuthenticated: Boolean
        get() = _userToken.isNotBlank()

    /** Sets the user token after login. */
    fun setUserToken(token: String) {
        synchronized(lock) {
            _userToken = token.trim()
        }
    }

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    @Volatile
    private var httpClientInstance: HttpClient? = null

    private fun getOrCreateClient(): HttpClient {
        httpClientInstance?.let { return it }
        synchronized(lock) {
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
                    url(API_BASE_URL)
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

    private val logger: Logger = LoggerFactory.getLogger("ListenBrainz")

    /** Maximum number of retry attempts for failed ListenBrainz API calls. */
    private const val MAX_API_RETRIES = 3

    /**
     * Executes a ListenBrainz API call with exponential retry backoff (1s, 2s)
     * for transient network or server errors, while rethrowing HTTP 4xx and cancellation errors.
     */
    private suspend fun <T> apiCallWithRetry(call: suspend () -> T): T? {
        var delayMs = 1_000L
        var lastError: String? = null
        for (attempt in 1..MAX_API_RETRIES) {
            val result = try {
                call()
            } catch (e: ListenBrainzException) {
                lastError = e.errorMessage
                if (e.code in 400..499) throw e
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message
                null
            }
            if (result != null) return result
            if (attempt < MAX_API_RETRIES) {
                logger.debug("ListenBrainz API call attempt $attempt failed, retrying in ${delayMs}ms")
                delay(delayMs.milliseconds)
                delayMs *= 2L
            }
        }
        logger.warn("ListenBrainz API call failed after $MAX_API_RETRIES attempts: $lastError")
        return null
    }

    /** Initializes ListenBrainz with [userToken]. */
    fun init(userToken: String) {
        setUserToken(userToken)
    }

    fun isInitialized(): Boolean = userToken.isNotBlank()

    private suspend fun validateResponse(response: HttpResponse): String {
        val body = response.bodyAsText()
        if (response.status.value !in 200..299) {
            val retryAfter = response.headers["Retry-After"]?.toLongOrNull()?.coerceAtLeast(0L)
            throw ListenBrainzException(response.status.value, body, retryAfter)
        }
        return body
    }

    /** Validates the configured ListenBrainz user token against `/1/validate-token`. */
    suspend fun validateToken(): Boolean = withContext(Dispatchers.IO) {
        apiCallWithRetry {
            val currentToken = userToken
            if (currentToken.isBlank()) return@apiCallWithRetry false
            val response = getOrCreateClient().get {
                url("validate-token")
                header(HttpHeaders.Authorization, "Token $currentToken")
            }
            val responseBody = validateResponse(response)
            val parsed = json.decodeFromString<ValidateTokenResponse>(responseBody)
            parsed.valid
        } ?: false
    }

    /** Scrobbles a completed listen (`listen_type = "single"`). */
    suspend fun scrobble(
        artist: String,
        track: String,
        timestamp: Long,
        album: String? = null,
        duration: Int? = null,
        songId: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        apiCallWithRetry {
            val currentToken = userToken
            if (currentToken.isBlank() || artist.isBlank() || track.isBlank()) {
                return@apiCallWithRetry false
            }

            val requestPayload = ListenBrainzSubmitRequest(
                listenType = "single",
                payload = listOf(
                    ListenBrainzListenPayload(
                        listenedAt = timestamp,
                        trackMetadata = ListenBrainzTrackMetadata(
                            artistName = artist.trim(),
                            trackName = track.trim(),
                            releaseName = album?.trim()?.ifBlank { null },
                            additionalInfo = ListenBrainzAdditionalInfo(
                                durationMs = duration?.takeIf { it > 0 }?.times(1_000L),
                                originUrl = songId?.trim()?.takeIf { it.isNotEmpty() }
                                    ?.let { "https://music.youtube.com/watch?v=$it" },
                                submissionClient = "Kizzy",
                                submissionClientVersion = "1.0",
                            ),
                        ),
                    ),
                ),
            )

            val response = getOrCreateClient().post {
                url("submit-listens")
                header(HttpHeaders.Authorization, "Token $currentToken")
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(json.encodeToString(requestPayload))
            }
            validateResponse(response)
            true
        } ?: false
    }

    /** Updates the current "now playing" listen (`listen_type = "playing_now"`). */
    suspend fun updateNowPlaying(
        artist: String,
        track: String,
        album: String? = null,
        duration: Int? = null,
        songId: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        apiCallWithRetry {
            val currentToken = userToken
            if (currentToken.isBlank() || artist.isBlank() || track.isBlank()) {
                return@apiCallWithRetry false
            }

            val requestPayload = ListenBrainzSubmitRequest(
                listenType = "playing_now",
                payload = listOf(
                    ListenBrainzListenPayload(
                        listenedAt = null,
                        trackMetadata = ListenBrainzTrackMetadata(
                            artistName = artist.trim(),
                            trackName = track.trim(),
                            releaseName = album?.trim()?.ifBlank { null },
                            additionalInfo = ListenBrainzAdditionalInfo(
                                durationMs = duration?.takeIf { it > 0 }?.times(1_000L),
                                originUrl = songId?.trim()?.takeIf { it.isNotEmpty() }
                                    ?.let { "https://music.youtube.com/watch?v=$it" },
                                submissionClient = "Kizzy",
                                submissionClientVersion = "1.0",
                            ),
                        ),
                    ),
                ),
            )

            val response = getOrCreateClient().post {
                url("submit-listens")
                header(HttpHeaders.Authorization, "Token $currentToken")
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(json.encodeToString(requestPayload))
            }
            validateResponse(response)
            true
        } ?: false
    }

    /** Closes the underlying HTTP client when no longer needed. */
    fun close() {
        synchronized(lock) {
            httpClientInstance?.close()
            httpClientInstance = null
        }
    }
}

/** Exception thrown when ListenBrainz API returns an error response. */
class ListenBrainzException(
    val code: Int,
    val errorMessage: String,
    val retryAfterSeconds: Long? = null,
) : Exception("ListenBrainz error $code: $errorMessage")

@Serializable
private data class ValidateTokenResponse(
    @SerialName("valid") val valid: Boolean = false,
)

@Serializable
private data class ListenBrainzSubmitRequest(
    @SerialName("listen_type") val listenType: String,
    @SerialName("payload") val payload: List<ListenBrainzListenPayload>,
)

@Serializable
private data class ListenBrainzListenPayload(
    @SerialName("listened_at") val listenedAt: Long? = null,
    @SerialName("track_metadata") val trackMetadata: ListenBrainzTrackMetadata,
)

@Serializable
private data class ListenBrainzTrackMetadata(
    @SerialName("artist_name") val artistName: String,
    @SerialName("track_name") val trackName: String,
    @SerialName("release_name") val releaseName: String? = null,
    @SerialName("additional_info") val additionalInfo: ListenBrainzAdditionalInfo,
)

@Serializable
private data class ListenBrainzAdditionalInfo(
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("origin_url") val originUrl: String? = null,
    @SerialName("submission_client") val submissionClient: String,
    @SerialName("submission_client_version") val submissionClientVersion: String,
)