package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

private const val LISTENBRAINZ_VALIDATE_URL = "https://api.listenbrainz.org/1/validate-token"

@Serializable
private data class ListenBrainzValidateResponse(
    @SerialName("code") val code: Int = 0,
    @SerialName("message") val message: String = "",
    @SerialName("valid") val valid: Boolean = false,
    @SerialName("user_name") val userName: String? = null,
)

sealed interface TokenValidationResult {
    data class Valid(val username: String) : TokenValidationResult
    data class Invalid(val reason: String) : TokenValidationResult
}

/**
 * Validates ListenBrainz user tokens against `/1/validate-token`.
 *
 * Uses `Authorization: Token <user_token>` and a descriptive `User-Agent` header
 * with bounded timeouts and clean client lifecycle management.
 */
@Singleton
class ListenBrainzAuthRepository @Inject constructor(
    private val json: Json,
    sharedOkHttpClient: OkHttpClient? = null,
) : Closeable {

    private val ownsClient: Boolean = sharedOkHttpClient == null
    private val okHttpClient: OkHttpClient = sharedOkHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun validateToken(rawToken: String): TokenValidationResult = withContext(Dispatchers.IO) {
        val token = rawToken.trim()
        if (token.isEmpty()) {
            return@withContext TokenValidationResult.Invalid("Token cannot be empty")
        }

        val request = Request.Builder()
            .url(LISTENBRAINZ_VALIDATE_URL)
            .header("Authorization", "Token $token")
            .header("User-Agent", "Kizzy-Enhanced/1.0 ( https://github.com/kizzy-enhanced )")
            .get()
            .build()

        try {
            okHttpClient.newCall(request).execute().use { response ->
                val bodyString = response.body.string()
                if (!response.isSuccessful) {
                    return@use TokenValidationResult.Invalid(
                        "Validation failed (HTTP ${response.code})",
                    )
                }

                val parsed = json.decodeFromString<ListenBrainzValidateResponse>(bodyString)
                val user = parsed.userName?.trim()
                if (parsed.valid && !user.isNullOrEmpty()) {
                    TokenValidationResult.Valid(username = user)
                } else {
                    TokenValidationResult.Invalid(
                        parsed.message.ifBlank { "Invalid ListenBrainz user token" },
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            TokenValidationResult.Invalid(error.message ?: "Network error while validating token")
        }
    }

    override fun close() {
        if (ownsClient) {
            okHttpClient.dispatcher.executorService.shutdown()
            okHttpClient.connectionPool.evictAll()
        }
    }
}