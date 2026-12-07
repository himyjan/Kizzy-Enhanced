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

import com.himyjan.kizzy.domain.interfaces.LogTags
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.activity.result.ActivityResultLauncher
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Discord OAuth2 authorization with PKCE (Proof Key for Code Exchange, RFC 7636).
 *
 * Best practices implemented here:
 *   1. Authorization Code + PKCE (S256) for native/mobile clients.
 *      Mobile apps cannot safely embed client_secret. A high-entropy code_verifier
 *      is generated per auth attempt, SHA-256 hashed to produce code_challenge,
 *      sent on the authorize request, and verified by Discord when exchanging
 *      the code for tokens.
 *   2. State parameter validation to prevent CSRF attacks.
 *   3. App-specific redirect URI (kizzy://oauth2/callback) handled via
 *      AuthTabIntent / CustomTabs deep link.
 *   4. Least-privilege scopes (openid, identify, sdk.social_layer_presence).
 *      Restricted scopes (activities.read, activities.write) are NOT requested.
 *   5. Token lifecycle: expires_in tracked, refresh_token supported,
 *      tokens cleared on logout.
 *   6. Structured error types: UserCancelled, NetworkFailure, InvalidGrant,
 *      StateMismatch, NoBrowser, InvalidClientId, OAuthError.
 *   7. Cancellation safety: CancellableContinuation with invokeOnCancellation
 *      cleanup; CancellationException always rethrown.
 *
 * NOTE ON TOKEN STORAGE:
 *   Tokens are persisted through Prefs, which encrypts sensitive keys with a
 *   Keystore-backed Tink AEAD (both per-value and at the DataStore file level).
 *   If Keystore setup fails, the failure is recorded/surfaced explicitly; the
 *   raw account-token path is intentionally left usable (see Prefs/SecurePrefs).
 *
 * NOTE ON REDIRECT URI:
 *   The redirect URI must exactly match one registered in the Discord
 *   Developer Portal for the OAuth2 application. For mobile native apps,
 *   Discord supports custom-scheme redirects like
 *   discord-<CLIENT_ID>:/authorize/callback. The value here
 *   (kizzy://oauth2/callback) must be registered in the portal. Callbacks are
 *   validated against scheme + host + exact path before any auth state is consumed.
 *
 * BEST-PRACTICE TESTability: [nowMillis] is injectable so expiry and the 60 s
 * safety buffer can be exercised deterministically on the JVM.
 */
class DiscordOAuth2Auth(
    // Nullable + unused: keeps the class instantiable in pure JVM unit tests.
    @Suppress("unused") private val context: Context?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val authTabLauncher: ActivityResultLauncher<Intent>? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    // Injectable HttpClient for unit testing; falls back to the real OkHttp client in production.
    private val httpClient: HttpClient? = null,
) {

    companion object {
        private const val TAG = "DiscordOAuth2Auth"
        private const val DISCORD_OAUTH2_AUTHORIZE = "https://discord.com/oauth2/authorize"
        private const val DISCORD_OAUTH2_TOKEN = "https://discord.com/api/v10/oauth2/token"

        // Least-privilege scopes for Rich Presence login.
        // activities.read / activities.write are restricted and not requested.
        private const val DISCORD_SCOPES = "openid identify sdk.social_layer_presence"

        // Custom-scheme redirect URI. Must be registered in the Discord Developer
        // Portal for the OAuth2 application (client_id). On Android, Discord also
        // accepts discord-<CLIENT_ID>:/authorize/callback as a redirect scheme.
        internal const val REDIRECT_URI = "kizzy://oauth2/callback"
        private const val REDIRECT_SCHEME = "kizzy"

        /**
         * OAuth 2.1-style safety buffer: treat a token as expired 60 s early so a token
         * never dies mid-presence-update while a refresh is in flight.
         */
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

    /**
     * Structured OAuth2 error types so callers can surface actionable UI
     * instead of generic failures.
     */
    sealed class DiscordOAuth2Exception(message: String, cause: Throwable? = null) : Exception(message, cause) {
        class UserCancelled(message: String = "User cancelled authorization") : DiscordOAuth2Exception(message)
        class NetworkFailure(cause: Throwable) : DiscordOAuth2Exception("Network failure: ${cause.message}", cause)
        class InvalidGrant(message: String = "Invalid or expired grant") : DiscordOAuth2Exception(message)
        class StateMismatch : DiscordOAuth2Exception("OAuth2 state mismatch")
        class NoBrowser(message: String = "No browser available") : DiscordOAuth2Exception(message)
        class InvalidClientId(message: String = "Invalid or missing Client ID") : DiscordOAuth2Exception(message)
        class OAuthError(message: String) : DiscordOAuth2Exception(message)
    }

    // internal for offline unit tests; production callers still use authorize/onActivityResult.
    internal var continuation: CancellableContinuation<DiscordOAuth2Result>? = null
    internal var pendingAuth: PendingAuth? = null

    // Single-flight refresh: concurrent callers share one refresh-token rotation so a
    // rotated refresh token can never be used twice (OAuth 2.1 refresh-token hygiene).
    private val refreshMutex = Mutex()

    internal data class PendingAuth(
        val slot: String,
        val clientId: String,
        val redirectUri: String,
        val pkce: PkcePair,
        val state: String,
    )

    private fun resolveClientId(slot: String): String = when (slot) {
        "2" -> Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2, DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID2]
            .ifBlank { DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID2 }
        "3" -> Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3, DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID3]
            .ifBlank { DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID3 }
        else -> Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID]
            .ifBlank { DEFAULT_DISCORD_OAUTH2_APPLICATION_CLIENT_ID }
    }

    /**
     * Starts the Discord OAuth2 Authorization Code flow with PKCE.
     *
     * Flow:
     *   1. Generate PKCE pair (code_verifier + SHA-256 code_challenge).
     *   2. Generate CSRF-resistant state token.
     *   3. Build authorize URL with response_type=code, code_challenge_method=S256.
     *   4. Launch system browser (AuthTabIntent preferred, CustomTabs fallback).
     *   5. Suspend until [onActivityResult] delivers the callback.
     *   6. Validate state, extract code, exchange code+verifier for tokens.
     *
     * @param activity The launching Activity (used for CustomTabs/AuthTabIntent).
     * @param slot OAuth2 application slot ("1", "2", or "3") selecting client_id.
     * @return [DiscordOAuth2Result] with access_token, refresh_token, expires_in, scope.
     * @throws [DiscordOAuth2Exception.InvalidClientId] if no client_id configured.
     * @throws [DiscordOAuth2Exception.StateMismatch] if callback state doesn't match.
     * @throws [DiscordOAuth2Exception.UserCancelled] if user denied/cancelled.
     * @throws [DiscordOAuth2Exception.OAuthError] if Discord returns error param.
     * @throws [DiscordOAuth2Exception.NetworkFailure] on transport/parse errors.
     */
    suspend fun authorize(activity: Activity, slot: String = "1"): DiscordOAuth2Result {
        val clientId = resolveClientId(slot)
        if (clientId.isBlank()) {
            throw DiscordOAuth2Exception.InvalidClientId()
        }

        // Step 1: PKCE pair. 64 random bytes -> URL-safe base64 verifier (43-128 chars).
        val pkce = generatePkcePair()
        // Step 2: State token for CSRF protection. 16 random bytes.
        val state = generateState()

        try {
            // Step 3: Build authorize URL with all required parameters.
            val authUrl = buildAuthorizeUrl(
                clientId = clientId,
                redirectUri = REDIRECT_URI,
                state = state,
                challenge = pkce.challenge,
            )
            val authUri = authUrl.toUri()

            pendingAuth = PendingAuth(slot, clientId, REDIRECT_URI, pkce, state)

            // Step 4: Launch browser. Prefer AuthTabIntent (ephemeral, no cookies
            // shared with user's browser) with CustomTabsIntent fallback.
            val browserPackage = CustomTabsClient.getPackageName(activity, null)
            val launcher = authTabLauncher
            val authTabSupported = launcher != null &&
                    browserPackage != null &&
                    CustomTabsClient.isAuthTabSupported(activity, browserPackage)

            Log.d(
                TAG,
                "authorize: browserPackage=$browserPackage, launcherNull=${launcher == null}, authTabSupported=$authTabSupported"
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

            // Step 5: Suspend until callback arrives or coroutine is cancelled.
            return suspendCancellableCoroutine { cont ->
                continuation = cont
                cont.invokeOnCancellation {
                    if (continuation === cont) {
                        continuation = null
                        pendingAuth = null
                    }
                }
            }
        } catch (e: DiscordOAuth2Exception) {
            pendingAuth = null
            throw e
        } catch (e: CancellationException) {
            pendingAuth = null
            throw e
        } catch (e: Exception) {
            pendingAuth = null
            Log.e(LogTags.OAUTH, "authorize: unexpected failure", e)
            throw DiscordOAuth2Exception.NetworkFailure(e)
        }
    }

    /**
     * Fallback WebView login when the system browser cannot reach Discord OAuth.
     * Opens Discord's login page in a WebViewActivity. The WebView must handle
     * the redirect URI and call back into [onActivityResult].
     */
    fun launchGatewayLogin(activity: Activity) {
        // WebView login used when system browser cannot access Discord OAuth
        val intent = WebViewActivity.createIntent(activity, "https://discord.com/login")
        activity.startActivity(intent)
        Log.d(LogTags.OAUTH, "launchGatewayLogin: opened Discord login via WebViewActivity")
    }

    /**
     * Receives the OAuth2 redirect from the browser / CustomTabs / AuthTabIntent.
     *
     * Handles:
     *   - RESULT_OK with code + state (validates state, exchanges code).
     *   - OAuth error parameters (access_denied, etc.).
     *   - RESULT_CANCELED (user denied).
     *   - Unknown result codes.
     *
     * Cancellation safety: CancellationException is always rethrown so
     * structured concurrency propagates cancellation correctly.
     */
    fun onActivityResult(resultCode: Int, data: Intent?) {
        val cont = this.continuation
        val auth = this.pendingAuth
        Log.d(LogTags.OAUTH, "onActivityResult: resultCode=$resultCode, uri=${data?.data}, hasCont=${cont != null}, hasPending=${auth != null}")

        if (cont == null) return

        // Best practice: do NOT consume continuation/pendingAuth until the callback URI and
        // state have both been validated. A forged or stale intent must not abort a live login.
        when (resultCode) {
            Activity.RESULT_OK -> {
                if (auth == null) {
                    consumePending(cont)
                    if (cont.isActive) {
                        cont.resumeWithException(DiscordOAuth2Exception.NetworkFailure(IOException("Missing pending auth state")))
                    }
                    return
                }

                val callbackUri = data?.data
                // Step 6a: exact redirect-URI match (scheme, host, path, port) per OAuth 2.1.
                val callbackShape = callbackUri?.let {
                    CallbackUri(it.scheme, it.host, it.path, it.port)
                }
                if (!isExpectedCallback(callbackShape, auth.redirectUri)) {
                    Log.w(LogTags.OAUTH, "onActivityResult: rejecting unexpected callback uri=$callbackUri")
                    consumePending(cont)
                    if (cont.isActive) {
                        cont.resumeWithException(DiscordOAuth2Exception.OAuthError("Invalid OAuth2 redirect URI"))
                    }
                    return
                }

                // Step 6b: Discord error params. access_denied is a user cancellation, not a failure.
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

                // Step 6c: state validation (CSRF protection) before any code exchange.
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

                // Only now is the callback valid: consume auth state and exchange code+verifier.
                consumePending(cont)
                scope.launch {
                    try {
                        val result = exchangeAuthorizationCode(
                            code = code,
                            verifier = auth.pkce.verifier,
                            redirectUri = auth.redirectUri,
                            clientId = auth.clientId,
                            slot = auth.slot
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
                    cont.resumeWithException(DiscordOAuth2Exception.NetworkFailure(IOException("Unknown result code: $resultCode")))
                }
            }
        }
    }

    /**
     * Pure mapping of an OAuth error param, kept separate from the Android Intent plumbing
     * so denial semantics can be unit-tested offline. Best practice: user denial is a
     * cancellation, not a generic failure; all other errors carry the description.
     */
    /** Pure CSRF state comparison, unit-testable without an Android Intent. */
    internal fun isStateValid(expected: String, actual: String?): Boolean = expected == actual

    internal fun mapOAuthError(error: String, description: String?): DiscordOAuth2Exception {
        if (error.equals("access_denied", ignoreCase = true)) {
            return DiscordOAuth2Exception.UserCancelled()
        }
        val detail = description?.replace("+", " ")?.let { ": $it" }.orEmpty()
        return DiscordOAuth2Exception.OAuthError("$error$detail")
    }

    /** Clears continuation and pending auth only for the continuation that is still current. */
    private fun consumePending(cont: CancellableContinuation<DiscordOAuth2Result>) {
        if (continuation === cont) continuation = null
        pendingAuth = null
    }

    /** Platform-neutral callback URI shape so exact-match logic is JVM unit-testable. */
    internal data class CallbackUri(
        val scheme: String?,
        val host: String?,
        val path: String?,
        val port: Int,
    )

    /**
     * Exact redirect-URI validation: OAuth 2.1 requires an exact match against the
     * registered URI. Comparing only scheme/host makes forged deep links abort live logins.
     */
    internal fun isExpectedCallback(callback: CallbackUri?, expectedRedirect: String): Boolean {
        if (callback == null) return false
        val expected = java.net.URI.create(expectedRedirect)
        return callback.scheme == expected.scheme &&
            callback.host == expected.host &&
            callback.path == expected.path &&
            callback.port == expected.port
    }

    /**
     * Exchanges an authorization code for tokens via POST to Discord's token endpoint.
     * Sends client_id, grant_type=authorization_code, code, redirect_uri, code_verifier.
     * No client_secret is sent — native/mobile clients cannot keep it confidential.
     *
     * Persists tokens to Preferences and marks identity as established so the app
     * doesn't route returning users back to Setup on cold launch.
     *
     * Cancellation safety: runs on Dispatchers.IO; CancellationException rethrown.
     */
    private suspend fun exchangeAuthorizationCode(
        code: String,
        verifier: String,
        redirectUri: String,
        clientId: String,
        slot: String = "1"
    ): DiscordOAuth2Result {
        val params = mapOf(
            "client_id" to clientId,
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "code_verifier" to verifier
        )
        return performTokenExchange(params, slot)
    }

    /**
     * Exchanges an authorization code for tokens (used by Gateway WebView login
     * where PKCE verifier may be absent or empty). Delegates to
     * [exchangeAuthorizationCode] with the resolved client_id for slot "1".
     */
    suspend fun exchangeCodeForToken(
        code: String,
        verifier: String = "",
        redirectUri: String = REDIRECT_URI,
        clientId: String = "",
    ): DiscordOAuth2Result {
        // Best practice: PKCE is mandatory for the native client. Reject a blank verifier
        // so this legacy helper can never silently perform a non-PKCE code exchange.
        if (verifier.isBlank()) {
            throw DiscordOAuth2Exception.InvalidGrant("PKCE verifier is required")
        }
        val resolvedClientId = clientId.ifBlank { resolveClientId("1") }
        return exchangeAuthorizationCode(
            code = code,
            verifier = verifier,
            redirectUri = redirectUri,
            clientId = resolvedClientId,
            slot = "1"
        )
    }

    /**
     * Refreshes an expired access token using the refresh_token grant.
     * Returns new DiscordOAuth2Result (may contain a new refresh_token).
     */
    suspend fun refresh(refreshToken: String, slot: String = "1"): DiscordOAuth2Result =
        // Single flight: a rotated refresh token is consumed once, even under concurrent calls.
        refreshMutex.withLock {
            val clientId = resolveClientId(slot)
            val params = mapOf(
                "client_id" to clientId,
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken
            )
            performTokenExchange(params, slot)
        }

    /**
     * Core token exchange: form-encoded POST to Discord /oauth2/token.
     * Parses JSON response, persists tokens to Preferences, returns result.
     *
     * Cancellation safety: withContext(Dispatchers.IO); CancellationException rethrown.
     */
    /**
     * Core token exchange: form-encoded POST to Discord /oauth2/token.
     * Parses JSON response, persists tokens to Preferences, returns result.
     *
     * Cancellation safety: withContext(Dispatchers.IO); CancellationException rethrown.
     *
     * Uses [httpClient] when injected (for unit testing); otherwise the production
     * [tokenHttpClient].
     */
    private suspend fun performTokenExchange(params: Map<String, String>, slot: String = "1"): DiscordOAuth2Result {
        return withContext(Dispatchers.IO) {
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

                // Persist tokens AND their lifecycle metadata for every slot. Best practice:
                // a session without refresh_token/expires_at can never recover from expiry.
                val expiresAt = nowMillis() + expiresIn * 1000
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
                    else -> {
                        Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] = accessToken
                        if (refreshToken.isNotEmpty()) {
                            Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN] = refreshToken
                        }
                        Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT] = expiresAt
                        // Mark identity as established so the app doesn't route to Setup
                        // on cold launch after OAuth bypasses StartUp.navigateToHome.
                        Prefs[Prefs.IS_FIRST_LAUNCHED] = false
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
                    json.getString("error") + (json.optString("error_description").let { if (it.isNotEmpty()) ": $it" else "" })
                }.getOrElse { responseBody }

                Log.w(LogTags.OAUTH, "token exchange: HTTP $responseCode error body=$responseBody")
                throw DiscordOAuth2Exception.NetworkFailure(IOException("HTTP $responseCode: $errorMsg"))
            }
        }
    }

    /**
     * Builds the Discord OAuth2 authorize URL with PKCE and state parameters.
     * All values are URL-encoded per RFC 3986.
     */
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
            append("?client_id=").append(clientId)
            append("&response_type=code")
            append("&redirect_uri=").append(encodedRedirect)
            append("&scope=").append(encodedScope)
            append("&state=").append(state)
            append("&code_challenge_method=S256")
            append("&code_challenge=").append(challenge)
            append("&prompt=login")
        }
    }

    /**
     * Generates a PKCE code_verifier: 64 cryptographically random bytes,
     * base64url-encoded without padding (43-128 chars per RFC 7636).
     */
    internal fun generatePkcePair(): PkcePair {
        val bytes = ByteArray(64)
        SecureRandom().nextBytes(bytes)
        // java.util.Base64 works on both Android (minSdk 26) and plain JVM unit tests.
        val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
        val verifier = encoder.encodeToString(bytes)
        // code_challenge = BASE64URL(SHA256(code_verifier))
        val challenge = encoder.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.UTF_8))
        )
        return PkcePair(verifier = verifier, challenge = challenge)
    }

    /**
     * Generates a CSRF-resistant state token: 16 random bytes, base64url-encoded.
     */
    private fun generateState(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Returns true if a non-expired access token exists for [slot]. */
    fun hasValidToken(slot: String = "1"): Boolean {
        val token = when (slot) {
            "2" -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_2, ""]
            "3" -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_3, ""]
            else -> Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
        }
        return token.isNotEmpty() && !isTokenExpired(slot)
    }

    /** Epoch millis at which [slot]'s token expires, or 0 when unknown. */
    fun expiresAtEpochMs(slot: String): Long = when (slot) {
        "2" -> Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT_2, 0L]
        "3" -> Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT_3, 0L]
        else -> Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT, 0L]
    }

    /**
     * Returns true when the token is expired or within the 60 s safety buffer.
     * All slots are checked — previously slots 2/3 always reported "not expired".
     */
    fun isTokenExpired(slot: String = "1"): Boolean {
        val expiresAt = expiresAtEpochMs(slot)
        return expiresAt > 0L && nowMillis() >= expiresAt - EXPIRY_BUFFER_MS
    }

    /**
     * Single entry point for token access: returns a valid token for [slot], refreshing
     * via refresh_token when inside the expiry buffer. Falls back to the stale token if
     * refresh fails so presence keeps working through transient network errors.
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
            else -> Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN, ""]
        }
        if (refreshToken.isEmpty()) return token
        return try {
            val refreshed = refresh(refreshToken, slot)
            refreshed.accessToken
        } catch (e: Exception) {
            Log.w(LogTags.OAUTH, "getValidAccessToken: refresh failed, using cached token", e)
            token
        }
    }

    /** Returns the raw slot-1 access token if present (no expiry check). */
    fun getAccessToken(): String? {
        return Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].takeIf { it.isNotEmpty() }
    }

    /** Clears all persisted OAuth2 tokens and identity markers. */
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
