package com.himyjan.kizzy.data.rpc.widget

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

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
