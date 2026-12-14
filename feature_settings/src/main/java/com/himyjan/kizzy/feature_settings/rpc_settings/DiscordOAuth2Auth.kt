/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * KizzyRespositoryTest.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_settings.rpc_settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.activity.result.ActivityResultLauncher
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.preference.Prefs
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Discord OAuth2 Authorization Code + PKCE (S256) client for mobile/native flows.
 *
 * Thread-safe around [continuation] and [pendingAuth] via [authLock], and single-flight
 * around token refresh via [refreshMutex].
 */
class DiscordOAuth2Auth(
    @Suppress("unused") private val context: Context?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val authTabLauncher: ActivityResultLauncher<Intent>? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val httpClient: HttpClient? = null,
) {

    companion object {
        private const val TAG = "DiscordOAuth2Auth"
        private const val DISCORD_OAUTH2_AUTHORIZE = "https://discord.com/oauth2/authorize"
        private const val DISCORD_OAUTH2_TOKEN = "https://discord.com/api/v10/oauth2/token"
        private const val DISCORD_SCOPES = "openid identify sdk.social_layer_presence"

        internal const val REDIRECT_URI = "kizzy://oauth2/callback"
        private const val REDIRECT_SCHEME = "kizzy"

        /** Refresh tokens 60s ahead of expiry so in-flight requests do not race expiry. */
        private const val EXPIRY_BUFFER_MS = 60_000L

        private const val DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID = "1571063796418744412"
        private const val DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID2 = "1573725984845201438"
        private const val DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID3 = "1573728208854065293"

        private val tokenHttpClient by lazy {
            HttpClient(OkHttp) {
                install(HttpTimeout) {
                    connectTimeoutMillis = 15_000
                    requestTimeoutMillis = 15_000
                    socketTimeoutMillis = 10_000
                }
                defaultRequest {
                    url(DISCORD_OAUTH2_TOKEN)
                }
                engine {
                    config {
                        followRedirects(true)
                        retryOnConnectionFailure(true)
                    }
                }
            }
        }
    }

    data class DiscordOAuth2Result(
        val accessToken: String,
        val refreshToken: String,
        val expiresInSec: Long,
        val scope: String,
    )

    data class PkcePair(val verifier: String, val challenge: String)

    /** Typed OAuth2 errors for surfacing clear failure causes to UI and callers. */
    sealed class DiscordOAuth2Exception(
        message: String,
        cause: Throwable? = null,
    ) : Exception(message, cause) {
        class UserCancelled(message: String = "User cancelled authorization") : DiscordOAuth2Exception(message)
        class NetworkFailure(cause: Throwable) : DiscordOAuth2Exception("Network failure: ${cause.message}", cause)
        class InvalidGrant(message: String = "Invalid or expired grant") : DiscordOAuth2Exception(message)
        class StateMismatch : DiscordOAuth2Exception("OAuth2 state mismatch")
        class NoBrowser(message: String = "No browser available") : DiscordOAuth2Exception(message)
        class InvalidClientId(message: String = "Invalid or missing Client ID") : DiscordOAuth2Exception(message)
        class OAuthError(message: String) : DiscordOAuth2Exception(message)
    }

    private val authLock = Any()

    internal var continuation: CancellableContinuation<DiscordOAuth2Result>? = null
    internal var pendingAuth: PendingAuth? = null

    private val refreshMutex = Mutex()

    internal data class PendingAuth(
        val slot: String,
        val clientId: String,
        val redirectUri: String,
        val pkce: PkcePair,
        val state: String,
    )

    private fun parseSlotIndex(slot: String): Int? = slot.trim().toIntOrNull()?.takeIf { it in 1..16 }

    private fun resolveClientId(slot: String): String {
        val idx = parseSlotIndex(slot) ?: throw IllegalArgumentException("Invalid OAuth2 slot: $slot")
        return when (idx) {
            2 -> Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2, DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID2]
                .ifBlank { DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID2 }
            3 -> Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3, DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID3]
                .ifBlank { DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID3 }
            1 -> Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID]
                .ifBlank { DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID }
            else -> Prefs.getOAuthApps().firstOrNull { it.index == idx }?.clientId?.trim().orEmpty()
                .ifBlank {
                    Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID]
                        .ifBlank { DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID }
                }
        }
    }

    /**
     * Initiates Discord OAuth2 Authorization Code + PKCE (S256) and suspends until
     * [onActivityResult] delivers a validated redirect callback or the coroutine is cancelled.
     */
    suspend fun authorize(activity: Activity, slot: String = "1"): DiscordOAuth2Result {
        val clientId = resolveClientId(slot)
        if (clientId.isBlank()) {
            throw DiscordOAuth2Exception.InvalidClientId()
        }

        val pkce = generatePkcePair()
        val state = generateState()

        try {
            val authUrl = buildAuthorizeUrl(
                clientId = clientId,
                redirectUri = REDIRECT_URI,
                state = state,
                challenge = pkce.challenge,
            )
            val authUri = authUrl.toUri()

            synchronized(authLock) {
                pendingAuth = PendingAuth(slot, clientId, REDIRECT_URI, pkce, state)
            }

            val browserPackage = CustomTabsClient.getPackageName(activity, null)
            val launcher = authTabLauncher
            val authTabSupported = launcher != null &&
                browserPackage != null &&
                CustomTabsClient.isAuthTabSupported(activity, browserPackage)

            Log.d(
                TAG,
                "authorize: browserPackage=$browserPackage, launcherNull=${launcher == null}, authTabSupported=$authTabSupported",
            )

            if (authTabSupported) {
                Log.d(LogTags.OAUTH, "authorize: launching OAuth2 URL via AuthTabIntent (ephemeral)")
                val authTabIntent = AuthTabIntent.Builder()
                    .setEphemeralBrowsingEnabled(true)
                    .build()
                authTabIntent.launch(launcher, authUri, REDIRECT_SCHEME)
            } else {
                Log.d(LogTags.OAUTH, "authorize: launching OAuth2 URL via CustomTabsIntent fallback")
                val customTabsIntent = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build()
                customTabsIntent.launchUrl(activity, authUri)
            }

            return suspendCancellableCoroutine { cont ->
                synchronized(authLock) {
                    continuation = cont
                }
                cont.invokeOnCancellation {
                    synchronized(authLock) {
                        if (continuation === cont) {
                            continuation = null
                            pendingAuth = null
                        }
                    }
                }
            }
        } catch (e: DiscordOAuth2Exception) {
            clearPendingAuth()
            throw e
        } catch (e: CancellationException) {
            clearPendingAuth()
            throw e
        } catch (e: Exception) {
            clearPendingAuth()
            Log.e(LogTags.OAUTH, "authorize: unexpected failure", e)
            throw DiscordOAuth2Exception.NetworkFailure(e)
        }
    }

    private fun clearPendingAuth() {
        synchronized(authLock) {
            pendingAuth = null
        }
    }

    /** Opens Discord's login page in [WebViewActivity] for fallback flows. */
    fun launchGatewayLogin(activity: Activity) {
        val intent = WebViewActivity.createIntent(activity, "https://discord.com/login")
        activity.startActivity(intent)
        Log.d(LogTags.OAUTH, "launchGatewayLogin: opened Discord login via WebViewActivity")
    }

    /**
     * Processes the OAuth2 redirect result from [AuthTabIntent], Custom Tabs, or WebView.
     * Validates redirect URI and CSRF state before consuming pending auth state.
     */
    fun onActivityResult(resultCode: Int, data: Intent?) {
        val snapshot: Pair<CancellableContinuation<DiscordOAuth2Result>?, PendingAuth?> =
            synchronized(authLock) { continuation to pendingAuth }
        val cont = snapshot.first ?: return
        val auth = snapshot.second

        Log.d(
            LogTags.OAUTH,
            "onActivityResult: resultCode=$resultCode, uri=${data?.data}, hasCont=true, hasPending=${auth != null}",
        )

        when (resultCode) {
            Activity.RESULT_OK -> {
                if (auth == null) {
                    consumePending(cont)
                    if (cont.isActive) {
                        cont.resumeWithException(
                            DiscordOAuth2Exception.NetworkFailure(IOException("Missing pending auth state")),
                        )
                    }
                    return
                }

                val callbackUri = data?.data
                val callbackShape = callbackUri?.let {
                    CallbackUri(it.scheme, it.host, it.path, it.port)
                }
                if (!isExpectedCallback(callbackShape, auth.redirectUri)) {
                    Log.w(LogTags.OAUTH, "onActivityResult: rejecting unexpected callback uri=$callbackUri")
                    consumePending(cont)
                    if (cont.isActive) {
                        cont.resumeWithException(
                            DiscordOAuth2Exception.OAuthError("Invalid OAuth2 redirect URI"),
                        )
                    }
                    return
                }

                val oauthError = callbackUri!!.getQueryParameter("error")
                if (!oauthError.isNullOrBlank()) {
                    val description = callbackUri.getQueryParameter("error_description")
                    Log.w(LogTags.OAUTH, "onActivityResult: OAuth error: $oauthError")
                    consumePending(cont)
                    if (cont.isActive) {
                        cont.resumeWithException(mapOAuthError(oauthError, description))
                    }
                    return
                }

                val state = callbackUri.getQueryParameter("state")
                if (!isStateValid(auth.state, state)) {
                    Log.w(LogTags.OAUTH, "onActivityResult: state mismatch expected=${auth.state} actual=$state")
                    consumePending(cont)
                    if (cont.isActive) {
                        cont.resumeWithException(DiscordOAuth2Exception.StateMismatch())
                    }
                    return
                }

                val code = callbackUri.getQueryParameter("code")
                if (code.isNullOrBlank()) {
                    Log.w(LogTags.OAUTH, "onActivityResult: missing authorization code in uri=$callbackUri")
                    consumePending(cont)
                    if (cont.isActive) {
                        cont.resumeWithException(DiscordOAuth2Exception.NetworkFailure(IOException("Missing code")))
                    }
                    return
                }

                consumePending(cont)
                scope.launch {
                    try {
                        val result = exchangeAuthorizationCode(
                            code = code,
                            verifier = auth.pkce.verifier,
                            redirectUri = auth.redirectUri,
                            clientId = auth.clientId,
                            slot = auth.slot,
                        )
                        if (cont.isActive) cont.resume(result)
                    } catch (e: CancellationException) {
                        if (cont.isActive) cont.cancel(e)
                        throw e
                    } catch (e: DiscordOAuth2Exception) {
                        if (cont.isActive) cont.resumeWithException(e)
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWithException(DiscordOAuth2Exception.NetworkFailure(e))
                    }
                }
            }

            Activity.RESULT_CANCELED -> {
                consumePending(cont)
                if (cont.isActive) cont.resumeWithException(DiscordOAuth2Exception.UserCancelled())
            }

            else -> {
                consumePending(cont)
                if (cont.isActive) {
                    cont.resumeWithException(
                        DiscordOAuth2Exception.NetworkFailure(IOException("Unknown result code: $resultCode")),
                    )
                }
            }
        }
    }

    internal fun isStateValid(expected: String, actual: String?): Boolean = expected == actual

    internal fun mapOAuthError(error: String, description: String?): DiscordOAuth2Exception {
        if (error.equals("access_denied", ignoreCase = true)) {
            return DiscordOAuth2Exception.UserCancelled()
        }
        val detail = description?.replace("+", " ")?.let { ": $it" }.orEmpty()
        return DiscordOAuth2Exception.OAuthError("$error$detail")
    }

    private fun consumePending(cont: CancellableContinuation<DiscordOAuth2Result>) {
        synchronized(authLock) {
            if (continuation === cont) {
                continuation = null
            }
            pendingAuth = null
        }
    }

    internal data class CallbackUri(
        val scheme: String?,
        val host: String?,
        val path: String?,
        val port: Int,
    )

    internal fun isExpectedCallback(callback: CallbackUri?, expectedRedirect: String): Boolean {
        if (callback == null) return false
        val expected = URI.create(expectedRedirect)
        return callback.scheme == expected.scheme &&
            callback.host == expected.host &&
            callback.path == expected.path &&
            callback.port == expected.port
    }

    private suspend fun exchangeAuthorizationCode(
        code: String,
        verifier: String,
        redirectUri: String,
        clientId: String,
        slot: String = "1",
    ): DiscordOAuth2Result {
        val params = mapOf(
            "client_id" to clientId,
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "code_verifier" to verifier,
        )
        return performTokenExchange(params, slot)
    }

    /** Exchanges an authorization code using a required PKCE [verifier]. */
    suspend fun exchangeCodeForToken(
        code: String,
        verifier: String = "",
        redirectUri: String = REDIRECT_URI,
        clientId: String = "",
    ): DiscordOAuth2Result {
        if (verifier.isBlank()) {
            throw DiscordOAuth2Exception.InvalidGrant("PKCE verifier is required")
        }
        val resolvedClientId = clientId.ifBlank { resolveClientId("1") }
        return exchangeAuthorizationCode(
            code = code,
            verifier = verifier,
            redirectUri = redirectUri,
            clientId = resolvedClientId,
            slot = "1",
        )
    }

    /** Refreshes tokens in a single-flight lock for [slot]. */
    suspend fun refresh(refreshToken: String, slot: String = "1"): DiscordOAuth2Result =
        refreshMutex.withLock {
            val clientId = resolveClientId(slot)
            val params = mapOf(
                "client_id" to clientId,
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
            )
            performTokenExchange(params, slot)
        }

    private suspend fun performTokenExchange(
        params: Map<String, String>,
        slot: String = "1",
    ): DiscordOAuth2Result = withContext(Dispatchers.IO) {
        val postData = params.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(value, StandardCharsets.UTF_8.name())}"
        }
        val client = httpClient ?: tokenHttpClient
        val response = client.post {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(postData)
        }
        val responseCode = response.status.value
        val responseBody = response.bodyAsText()

        if (responseCode in 200..299) {
            val json = JSONObject(responseBody)
            val accessToken = json.getString("access_token")
            val refreshToken = json.optString("refresh_token", "")
            val expiresIn = json.optLong("expires_in", 0L)
            val scope = json.optString("scope", DISCORD_SCOPES)

            Log.d(LogTags.OAUTH, "token exchange: success for slot $slot")

            val expiresAt = nowMillis() + expiresIn * 1_000L
            when (slot) {
                "2" -> {
                    Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_2] = accessToken
                    if (refreshToken.isNotEmpty()) {
                        Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN_2] = refreshToken
                    }
                    Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT_2] = expiresAt
                    Prefs[Prefs.RPC_SESSION_2_ENABLED] = true
                }
                "3" -> {
                    Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_3] = accessToken
                    if (refreshToken.isNotEmpty()) {
                        Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN_3] = refreshToken
                    }
                    Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT_3] = expiresAt
                    Prefs[Prefs.RPC_SESSION_3_ENABLED] = true
                }
                "1" -> {
                    Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] = accessToken
                    if (refreshToken.isNotEmpty()) {
                        Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN] = refreshToken
                    }
                    Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT] = expiresAt
                    Prefs[Prefs.IS_FIRST_LAUNCHED] = false
                }
                else -> {
                    val slotIdx = parseSlotIndex(slot) ?: throw IllegalArgumentException("Invalid OAuth2 slot: $slot")
                    upsertDynamicSlotToken(slotIdx, accessToken, refreshToken, expiresAt)
                }
            }

            DiscordOAuth2Result(
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresInSec = expiresIn,
                scope = scope,
            )
        } else {
            val errorMsg = runCatching {
                val json = JSONObject(responseBody)
                json.getString("error") +
                    json.optString("error_description").takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
            }.getOrElse { responseBody }

            Log.w(LogTags.OAUTH, "token exchange: HTTP $responseCode error body=$responseBody")
            throw DiscordOAuth2Exception.NetworkFailure(IOException("HTTP $responseCode: $errorMsg"))
        }
    }

    private fun buildAuthorizeUrl(
        clientId: String,
        redirectUri: String,
        state: String,
        challenge: String,
    ): String {
        val encodedRedirect = URLEncoder.encode(redirectUri, StandardCharsets.UTF_8.name())
        val encodedScope = URLEncoder.encode(DISCORD_SCOPES, StandardCharsets.UTF_8.name())
        return buildString {
            append(DISCORD_OAUTH2_AUTHORIZE)
            append("?client_id=").append(URLEncoder.encode(clientId, StandardCharsets.UTF_8.name()))
            append("&response_type=code")
            append("&redirect_uri=").append(encodedRedirect)
            append("&scope=").append(encodedScope)
            append("&state=").append(URLEncoder.encode(state, StandardCharsets.UTF_8.name()))
            append("&code_challenge_method=S256")
            append("&code_challenge=").append(URLEncoder.encode(challenge, StandardCharsets.UTF_8.name()))
            append("&prompt=login")
        }
    }

    internal fun generatePkcePair(): PkcePair {
        val bytes = ByteArray(64)
        SecureRandom().nextBytes(bytes)
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val verifier = encoder.encodeToString(bytes)
        val challenge = encoder.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.UTF_8)),
        )
        return PkcePair(verifier = verifier, challenge = challenge)
    }

    private fun generateState(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }


    private fun upsertDynamicSlotToken(slotIndex: Int, accessToken: String, refreshToken: String, expiresAt: Long) {
        val apps = Prefs.getOAuthApps().toMutableList()
        val existingIdx = apps.indexOfFirst { it.index == slotIndex }
        val clientId = resolveClientId(slotIndex.toString())
        if (existingIdx >= 0) {
            val cur = apps[existingIdx]
            apps[existingIdx] = cur.copy(
                clientId = cur.clientId.ifBlank { clientId },
                token = accessToken,
                refreshToken = if (refreshToken.isNotEmpty()) refreshToken else cur.refreshToken,
                expiresAt = expiresAt,
            )
        } else {
            apps.add(
                com.himyjan.kizzy.preference.OAuthApp(
                    id = com.himyjan.kizzy.preference.OAuthApp.newId(),
                    index = slotIndex,
                    label = "App $slotIndex",
                    clientId = clientId,
                    token = accessToken,
                    refreshToken = refreshToken,
                    expiresAt = expiresAt,
                )
            )
        }
        Prefs.saveOAuthApps(apps)
    }

    private fun dynamicSlotApp(slot: String) = parseSlotIndex(slot)?.takeIf { it >= 4 }?.let { idx -> Prefs.getOAuthApps().firstOrNull { it.index == idx } }

    /** Returns `true` if a non-expired OAuth2 access token exists for [slot]. */
    fun hasValidToken(slot: String = "1"): Boolean {
        val token = when (slot) {
            "2" -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_2, ""]
            "3" -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_3, ""]
            "1" -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
            else -> dynamicSlotApp(slot)?.token.orEmpty()
        }
        return token.isNotEmpty() && !isTokenExpired(slot)
    }

    /** Epoch timestamp (ms) when [slot]'s token expires, or `0L` if unknown. */
    fun expiresAtEpochMs(slot: String): Long = when (slot) {
        "2" -> Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT_2, 0L]
        "3" -> Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT_3, 0L]
        "1" -> Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT, 0L]
        else -> dynamicSlotApp(slot)?.expiresAt ?: 0L
    }

    /** Returns `true` if [slot]'s token is expired or inside [EXPIRY_BUFFER_MS]. */
    fun isTokenExpired(slot: String = "1"): Boolean {
        val expiresAt = expiresAtEpochMs(slot)
        return expiresAt > 0L && nowMillis() >= expiresAt - EXPIRY_BUFFER_MS
    }

    /**
     * Returns a usable access token for [slot], refreshing proactively when near expiry
     * while rethrowing [CancellationException] and falling back to the cached token on transient
     * refresh failures.
     */
    suspend fun getValidAccessToken(slot: String = "1"): String? {
        val token = when (slot) {
            "2" -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_2, ""]
            "3" -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_3, ""]
            else -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
        }
        if (token.isEmpty()) return null
        if (!isTokenExpired(slot)) return token

        val refreshToken = when (slot) {
            "2" -> Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN_2, ""]
            "3" -> Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN_3, ""]
            "1" -> Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN, ""]
            else -> dynamicSlotApp(slot)?.refreshToken.orEmpty()
        }
        if (refreshToken.isEmpty()) return token

        return try {
            refresh(refreshToken, slot).accessToken
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LogTags.OAUTH, "getValidAccessToken: refresh failed, using cached token", e)
            token
        }
    }

    /** Returns slot 1's access token if non-empty, without checking expiration. */
    fun getAccessToken(): String? =
        Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].takeIf { it.isNotEmpty() }

    /** Clears persisted OAuth2 tokens and metadata across all slots. */
    suspend fun clearTokens() {
        Prefs.remove(Prefs.DISCORD_OAUTH2_ACCESS_TOKEN)
        Prefs.remove(Prefs.DISCORD_OAUTH2_REFRESH_TOKEN)
        Prefs.remove(Prefs.DISCORD_OAUTH2_EXPIRES_AT)
        Prefs.remove(Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_2)
        Prefs.remove(Prefs.DISCORD_OAUTH2_REFRESH_TOKEN_2)
        Prefs.remove(Prefs.DISCORD_OAUTH2_EXPIRES_AT_2)
        Prefs.remove(Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_3)
        Prefs.remove(Prefs.DISCORD_OAUTH2_REFRESH_TOKEN_3)
        Prefs.remove(Prefs.DISCORD_OAUTH2_EXPIRES_AT_3)
        Prefs.remove(Prefs.DISCORD_OAUTH2_USER_ID)
        Prefs.remove(Prefs.DISCORD_OAUTH2_USERNAME)
    }
}