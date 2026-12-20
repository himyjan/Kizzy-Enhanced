package com.himyjan.kizzy.feature_settings.rpc_settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import com.himyjan.kizzy.data.rpc.widget.WidgetOAuthHelper
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Drives Discord's `application_identities.write` authorization-code + PKCE flow for a
 * widget app and resolves the provider-issued user id (identity_id).
 *
 * The transient user access token never leaves [WidgetOAuthHelper.completeLink]; only the
 * identity id is returned to the caller for storage in [WidgetConfig].
 */
class WidgetOAuthLauncher(
    private val context: Context,
    private val httpClient: HttpClient,
    private val authTabLauncher: ActivityResultLauncher<Intent>? = null,
) {
    private data class Pending(
        val appId: String,
        val verifier: String,
        val state: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var pending: Pending? = null

    @Volatile
    private var continuation: CancellableContinuation<WidgetOAuthHelper.WidgetOAuthResult>? = null

    private val lock = Any()

    val isActive: Boolean get() = pending != null

    /** Launches the browser flow and suspends until the redirect callback is delivered. */
    suspend fun link(appId: String): WidgetOAuthHelper.WidgetOAuthResult {
        val activity = context as? Activity
            ?: return WidgetOAuthHelper.WidgetOAuthResult.Error("OAuth requires an Activity context")

        val pkce = WidgetOAuthHelper.generatePkcePair()
        val state = WidgetOAuthHelper.generateState()
        val authorizeUrl = WidgetOAuthHelper.buildAuthorizeUrl(
            appId = appId,
            redirectUri = DiscordOAuth2Auth.REDIRECT_URI,
            state = state,
            codeChallenge = pkce.challenge,
        )

        synchronized(lock) {
            pending = Pending(appId, pkce.verifier, state)
        }

        try {
            val uri = authorizeUrl.toUri()
            val browserPackage = CustomTabsClient.getPackageName(activity, null)
            val launcher = authTabLauncher
            val authTabSupported = launcher != null &&
                browserPackage != null &&
                CustomTabsClient.isAuthTabSupported(activity, browserPackage)

            if (authTabSupported) {
                AuthTabIntent.Builder()
                    .setEphemeralBrowsingEnabled(true)
                    .build()
                    .launch(launcher, uri, REDIRECT_SCHEME)
            } else {
                CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build()
                    .launchUrl(activity, uri)
            }

            return suspendCancellableCoroutine { cont ->
                synchronized(lock) { continuation = cont }
                cont.invokeOnCancellation {
                    synchronized(lock) {
                        if (continuation === cont) {
                            continuation = null
                            pending = null
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            clear()
            throw e
        } catch (e: Exception) {
            clear()
            return WidgetOAuthHelper.WidgetOAuthResult.Error(
                e.message ?: "Failed to launch OAuth2 flow",
            )
        }
    }

    /** Handles the AuthTab/CustomTabs redirect result delivered by MainActivity. */
    fun onActivityResult(resultCode: Int, data: Intent?) {
        val pendingAuth = synchronized(lock) { pending } ?: return
        val callbackUri = data?.data
        val errorParam = callbackUri?.getQueryParameter("error")

        val result = when {
            resultCode != Activity.RESULT_OK || (callbackUri == null && errorParam == null) ->
                WidgetOAuthHelper.WidgetOAuthResult.Cancelled
            errorParam != null && errorParam.contains("access_denied", ignoreCase = true) ->
                WidgetOAuthHelper.WidgetOAuthResult.ScopeDenied
            errorParam != null ->
                WidgetOAuthHelper.WidgetOAuthResult.ExchangeFailed(errorParam)
            else -> {
                val code = WidgetOAuthHelper.extractCode(callbackUri, pendingAuth.state)
                if (code == null) {
                    WidgetOAuthHelper.WidgetOAuthResult.InvalidState("Invalid OAuth2 redirect or state")
                } else {
                    scope.launch {
                        val linked = WidgetOAuthHelper.completeLink(
                            client = httpClient,
                            appId = pendingAuth.appId,
                            code = code,
                            codeVerifier = pendingAuth.verifier,
                            redirectUri = DiscordOAuth2Auth.REDIRECT_URI,
                        )
                        resumeWith(linked)
                    }
                    return
                }
            }
        }
        resumeWith(result)
    }

    private fun resumeWith(result: WidgetOAuthHelper.WidgetOAuthResult) {
        val cont = synchronized(lock) {
            val current = continuation
            continuation = null
            pending = null
            current
        }
        cont?.takeIf { it.isActive }?.resume(result)
    }

    private fun clear() {
        synchronized(lock) {
            continuation = null
            pending = null
        }
    }

    private companion object {
        const val REDIRECT_SCHEME = "kizzy"
    }
}
