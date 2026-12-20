package com.himyjan.kizzy.data.rpc.widget

import android.net.Uri
import com.himyjan.kizzy.preference.SecretBytes
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.net.URLEncoder
import kotlin.text.Charsets.UTF_8

/**
 * Helper to fetch the provider-issued user ID (identity_id) after completing Discord's
 * OAuth2 `application_identities.write` flow.
 *
 * ## OAuth2 Requirements
 *
 * - Scope must include `application_identities.write`.
 * - Authorize against **your own** custom Discord Application ID (the one holding your
 *   Developer Portal widget), not Kizzy's default public App ID.
 * - The user completes the one-time OAuth2 link. Discord then links their account to
 *   your application and exposes an Application Identity ID.
 *
 * ## Endpoint
 *
 *   GET https://discord.com/api/v10/users/@me/applications/{app_id}/role-connection
 *
 * ## Security
 *
 * - The access token obtained from OAuth2 is a **user token**. It must never be reused
 *   for the widget PATCH endpoint (which requires `Authorization: Bot <bot_token>`).
 * - Store the fetched `providerIssuedUserId` alongside the user's Discord user_id in
 *   encrypted preferences.
 */
object WidgetOAuthHelper {

    private const val DISCORD_API_BASE = "https://discord.com/api/v10"
    private const val AUTHORIZE_URL = "https://discord.com/oauth2/authorize"
    private const val TOKEN_URL = "$DISCORD_API_BASE/oauth2/token"

    /** Scope required to obtain an application identity id for the widget PATCH endpoint. */
    const val REQUIRED_SCOPE = "application_identities.write"

    /** Typed outcome so the UI can show a precise message for each failure mode. */
    sealed interface WidgetOAuthResult {
        data class Success(val providerIssuedUserId: String) : WidgetOAuthResult
        data object Cancelled : WidgetOAuthResult
        data object ScopeDenied : WidgetOAuthResult
        data class ExchangeFailed(val reason: String) : WidgetOAuthResult
        data class InvalidState(val reason: String) : WidgetOAuthResult
        data class Error(val message: String) : WidgetOAuthResult
    }

    data class PkcePair(val verifier: String, val challenge: String)

    /** Generates a PKCE S256 verifier/challenge pair (43–128 char verifier). */
    fun generatePkcePair(): PkcePair {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(UTF_8)),
        )
        return PkcePair(verifier, challenge)
    }

    /** Generates a high-entropy CSRF state value. */
    fun generateState(): String {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Builds the authorize URL for the widget's own Developer Portal application. */
    fun buildAuthorizeUrl(
        appId: String,
        redirectUri: String,
        state: String,
        codeChallenge: String,
    ): String {
        require(appId.isNotBlank()) { "Application ID is required for OAuth2 linkage" }
        return buildString {
            append(AUTHORIZE_URL)
            append("?response_type=code")
            append("&client_id=${encode(appId)}")
            append("&redirect_uri=${encode(redirectUri)}")
            append("&scope=${encode(REQUIRED_SCOPE)}")
            append("&state=${encode(state)}")
            append("&code_challenge=${encode(codeChallenge)}")
            append("&code_challenge_method=S256")
        }
    }

    /**
     * Validates the redirect callback and extracts the authorization code.
     * Returns null for cancellation or state mismatch so the caller can map to a
     * typed [WidgetOAuthResult] without leaking the code into logs.
     */
    fun extractCode(
        callbackUri: Uri?,
        expectedState: String,
    ): String? {
        if (callbackUri == null) return null
        val state = callbackUri.getQueryParameter("state")
        if (state == null || state != expectedState) return null
        if (callbackUri.getQueryParameter("error") != null) return null
        return callbackUri.getQueryParameter("code")
    }

    /**
     * Completes the link: exchanges the authorization code for a transient user access
     * token, fetches the provider-issued identity id, and returns the id only.
     *
     * The access token is never persisted, logged, or passed to [WidgetUpdater].
     */
    suspend fun completeLink(
        client: HttpClient,
        appId: String,
        code: String,
        codeVerifier: String,
        redirectUri: String,
    ): WidgetOAuthResult {
        val tokenSecret = try {
            exchangeCode(client, appId, code, codeVerifier, redirectUri)
        } catch (e: Exception) {
            return WidgetOAuthResult.ExchangeFailed(e.message ?: "Token exchange failed")
        }

        // The user access token is wrapped in a zeroable buffer and never persisted,
        // logged, or handed to WidgetUpdater (which uses Bot tokens exclusively).
        return try {
            tokenSecret.use { bytes ->
                val identityId = fetchIdentityId(client, appId, String(bytes, UTF_8))
                if (identityId.isNullOrBlank()) {
                    WidgetOAuthResult.Error("No application identity is linked for this app yet")
                } else {
                    WidgetOAuthResult.Success(identityId)
                }
            }
        } catch (e: Exception) {
            WidgetOAuthResult.Error(e.message ?: "Failed to resolve identity id")
        } finally {
            tokenSecret.close()
        }
    }

    private suspend fun exchangeCode(
        client: HttpClient,
        appId: String,
        code: String,
        codeVerifier: String,
        redirectUri: String,
    ): SecretBytes {
        val body = listOf(
            "client_id" to appId,
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "code_verifier" to codeVerifier,
        ).joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }

        val response = client.post(TOKEN_URL) {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(body)
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw IllegalStateException("Token exchange failed: ${response.status.value}")
        }
        val parsed = Json.decodeFromString<JsonObject>(text)
        val token = parsed["access_token"]?.toString()?.removeSurrounding("\"")
            ?: throw IllegalStateException("Token response did not contain access_token")
        val bytes = token.toByteArray(UTF_8)
        return SecretBytes.from(bytes).also {
            // Zero our intermediate buffer; SecretBytes holds its own defensive copy.
            bytes.fill(0)
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, UTF_8.name())

    /**
     * Fetches the provider-issued user ID (identity_id) for [appId] using the user's
     * OAuth2 access token.
     *
     * @param client Authenticated HTTP client (Ktor).
     * @param appId Your Discord Application ID from the Developer Portal.
     * @param accessToken The user's OAuth2 access token (scope: application_identities.write).
     * @return The provider-issued user ID, or `null` if no identity is linked yet.
     * @throws IllegalStateException if the API returns an unexpected error status.
     */
    suspend fun fetchIdentityId(
        client: HttpClient,
        appId: String,
        accessToken: String,
    ): String? {
        val url = "$DISCORD_API_BASE/users/@me/applications/$appId/role-connection"

        val response = client.get(url) {
            header("Authorization", "Bearer $accessToken")
            header("Content-Type", "application/json")
        }

        return when {
            response.status.isSuccess() -> {
                val json = response.bodyAsText()
                val parsed = Json.decodeFromString<JsonObject>(json)
                parsed["provider_issued_user_id"]?.toString()?.removeSurrounding("\"")
            }
            response.status == HttpStatusCode.NotFound -> {
                // Identity not linked yet
                null
            }
            else -> {
                throw IllegalStateException(
                    "Failed to fetch identity ID: ${response.status.value} ${response.bodyAsText()}",
                )
            }
        }
    }
}
