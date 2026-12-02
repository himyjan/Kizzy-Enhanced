package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import jakarta.inject.Inject
import jakarta.inject.Singleton

private const val LISTENBRAINZ_VALIDATE_URL = "https://api.listenbrainz.org/1/validate-token"

@Serializable
private data class ListenBrainzValidateResponse(
    val code: Int = 0,
    val message: String = "",
    val valid: Boolean = false,
    @SerialName("user_name")
    val userName: String? = null,
)

sealed interface TokenValidationResult {
    data class Valid(val username: String) : TokenValidationResult
    data class Invalid(val reason: String) : TokenValidationResult
}

/**
 * Validates ListenBrainz user tokens against the /1/validate-token endpoint.
 *
 * ListenBrainz authenticates requests with `Authorization: Token <user_token>`
 * (not Bearer). On success it returns HTTP 200 with {"valid": true, "user_name": "..."}.
 */
@Singleton
class ListenBrainzAuthRepository @Inject constructor(
    private val json: Json,
) {
    private val okHttpClient = OkHttpClient()

    suspend fun validateToken(rawToken: String): TokenValidationResult = withContext(Dispatchers.IO) {
        val token = rawToken.trim()
        if (token.isEmpty()) {
            return@withContext TokenValidationResult.Invalid("Token cannot be empty")
        }

        val request = Request.Builder()
            .url(LISTENBRAINZ_VALIDATE_URL)
            .header("Authorization", "Token $token")
            .get()
            .build()

        runCatching {
            okHttpClient.newCall(request).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@use TokenValidationResult.Invalid(
                        "Validation failed (HTTP ${response.code})",
                    )
                }

                val parsed = json.decodeFromString<ListenBrainzValidateResponse>(bodyString)
                if (parsed.valid && parsed.userName != null && parsed.userName.isNotBlank()) {
                    TokenValidationResult.Valid(username = parsed.userName)
                } else {
                    TokenValidationResult.Invalid(
                        parsed.message.ifBlank { "Invalid ListenBrainz user token" },
                    )
                }
            }
        }.getOrElse { error ->
            TokenValidationResult.Invalid(error.message ?: "Network error while validating token")
        }
    }
}
