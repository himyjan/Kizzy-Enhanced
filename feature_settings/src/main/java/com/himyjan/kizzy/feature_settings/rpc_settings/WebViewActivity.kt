/*
 *
 *  ******************************************************************
 *  *  *  * Copyright (C) 2022
 *  *  *  *  * WebViewActivity.kt is part of Kizzy
 *  *  *  *  * and can not be copied and/or distributed without the express
 *  *  *  *  * permission of yzziK(Vaibhav)
 *  *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_settings.rpc_settings

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.himyjan.kizzy.feature_settings.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * WebViewActivity for gateway login.
 *
 * Loads Discord's login page in a WebView and extracts the session token after
 * login. Discord is a single-page app: after sign-in the URL changes via
 * history.pushState and WebViewClient.onPageFinished is NOT called again, so a
 * one-shot JS hook on page finish is unreliable. We therefore poll both the
 * WebView cookie jar (Discord's `token` cookie is HttpOnly, so JS cannot see it
 * but CookieManager can) and a JS extractor on a short interval.
 *
 * Returns the token via activity result under "discord_token".
 *
 * EPHEMERAL SESSION ISOLATION (best practice for gateway WebView login):
 *   Unlike AuthTabIntent.setEphemeralBrowsingEnabled(true) (Custom Tabs), a standard
 *   Android WebView shares a process-wide CookieManager and WebStorage across
 *   instances. Even a brand-new WebView object reuses the same stored cookies and
 *   localStorage unless explicitly wiped before loadUrl(...). This means Discord
 *   auto-logins into the previous account and the user cannot switch accounts.
 *
 *   To behave like an ephemeral tab:
 *     1. [clearWebViewSessionState] wipes CookieManager, WebStorage (localStorage /
 *        IndexedDB), cache, history, and form data *before* loadUrl(...).
 *     2. [configureEphemeralLoginSettings] disables disk cache and form autofill
 *        on the WebView instance while keeping DOM storage enabled (Discord's login
 *        SPA requires it).
 *     3. [onDestroy] tears down the WebView (stopLoading, loadUrl("about:blank"),
 *        clearHistory, clearCache, destroy) and wipes cookies/WebStorage again so
 *        no Discord tokens linger on disk after the screen is dismissed.
 *
 *   NOTE: loadUrl(...) is only called after removeAllCookies completes (inside its
 *   callback), because removeAllCookies is asynchronous. Loading before the callback
 *   finishes races with Discord reading the old session cookie.
 *
 *   For OAuth2 authorize URLs, also append prompt=consent so Discord prompts the
 *   user instead of silently reusing a previous session.
 */
class WebViewActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var tokenResult: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private var polling = false

    /**
     * Receives a raw *user account token* extracted from discord.com. This is
     * NOT OAuth2 and is not a PKCE flow. Using user tokens to automate a client
     * may violate Discord's Terms of Service; this path is preserved for users
     * who rely on Gateway v10 presence. Never log the token itself.
     */
    private class TokenBridge(private val callback: (String) -> Unit) {
        @JavascriptInterface
        fun onTokenReceived(token: String) {
            callback(token)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling || tokenResult != null || isFinishing || isDestroyed) return
            // Primary source: Discord's HttpOnly `token` cookie.
            val cookieToken = readTokenFromCookies()
            if (cookieToken != null) {
                deliverToken(cookieToken, "cookie")
                return
            }
            // Secondary source: JS-accessible storage / webpack state.
            injectTokenExtractor(webView)
            handler.postDelayed(this, TOKEN_POLL_INTERVAL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        webView = findViewById(R.id.webview)

        // Configure the WebView for isolated, non-persistent login sessions BEFORE
        // loading any URL. This disables disk cache and form autofill while keeping
        // DOM storage enabled (Discord's login SPA requires it).
        webView.configureEphemeralLoginSettings()

        webView.addJavascriptInterface(TokenBridge { token ->
            Log.d(TAG, "Token received via JS bridge")
            if (token.isNotBlank()) deliverToken(token, "js-bridge")
        }, JS_BRIDGE_NAME)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                Log.d(TAG, "Loading URL: $url")
                val uri = Uri.parse(url)
                if (uri.scheme == "kizzy" && uri.host == "oauth2" && uri.path == "/callback") {
                    val intent = Intent().apply { data = Uri.parse(url) }
                    setResult(Activity.RESULT_OK, intent)
                    finish()
                    return true
                }
                return false
            }

            override fun onReceivedError(
                view: WebView,
                errorCode: Int,
                description: String,
                failingUrl: String,
            ) {
                Log.e(TAG, "WebView error: $description (code=$errorCode, url=$failingUrl)")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                Log.d(TAG, "Page loaded: $url")
                startPolling()
            }
        }

        val url = intent.getStringExtra("url") ?: "https://discord.com/login"
        Log.d(TAG, "Loading: $url")

        // WIPE ALL SHARED WEBVIEW SESSION STATE BEFORE LOADING.
        // This is the critical ephemeral-tab behavior: without it, Discord reads the
        // previous session cookie/localStorage and auto-logs into the old account,
        // so the user can never switch Discord accounts.
        lifecycleScope.launch {
            clearWebViewSessionState(webView)
            Log.d(TAG, "Session state cleared; loading login URL: $url")
            webView.loadUrl(url)
            startPolling()
        }
    }

    private fun startPolling() {
        if (polling || tokenResult != null) return
        polling = true
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    /** Discord stores the session token in an HttpOnly cookie; CookieManager can read it. */
    private fun readTokenFromCookies(): String? = runCatching {
        val cookieHeader = CookieManager.getInstance().getCookie("https://discord.com/") ?: return null
        cookieHeader.split(';').map { it.trim() }.firstNotNullOfOrNull { part ->
            val name = part.substringBefore('=', "").trim()
            val value = part.substringAfter('=', "").trim()
            if (name.equals("token", ignoreCase = true) && isUsableToken(value)) value else null
        }
    }.getOrNull()

    private fun isUsableToken(value: String): Boolean =
        value.length > 20 && !value.startsWith("MFA.", ignoreCase = true)

    /**
     * Injects JS that tries several known storage locations. This runs on every
     * poll so it also works after SPA navigation without a new page load.
     */
    private fun injectTokenExtractor(view: WebView?) {
        view ?: return
        if (tokenResult != null) return
        val js = """
            (function() {
                try {
                    var candidates = [];
                    try { candidates.push(localStorage.getItem('token')); } catch (e) {}
                    for (var i = 0; i < localStorage.length; i++) {
                        var key = localStorage.key(i);
                        var val = localStorage.getItem(key);
                        if (val && /^[\w-]{20,}$/.test(val)) candidates.push(val);
                    }
                    try {
                        var m = document.cookie.match(/(?:^|;\s*)token=([^;]+)/);
                        if (m) candidates.push(decodeURIComponent(m[1]));
                    } catch (e) {}
                    for (var j = 0; j < candidates.length; j++) {
                        var t = candidates[j];
                        if (t) {
                            // Strip JSON-string quotes Discord wraps around the token.
                            t = t.replace(/^[\\\"']+|[\\\"']+$/g, '').trim();
                        }
                        if (t && t.length > 20 && t.toUpperCase().indexOf('MFA.') !== 0) {
                            $JS_BRIDGE_NAME.onTokenReceived(t);
                            return;
                        }
                    }
                } catch (e) {}
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun deliverToken(token: String, source: String) {
        if (tokenResult != null) return
        // Discord's WebView stores the token as a JSON string, e.g. "MTI...", so
        // localStorage.getItem() returns it WITH surrounding quotes. Sending those
        // to api/v10/users/@me yields 401 and the login silently fails.
        val clean = token.trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .replace("\\\"", "\"")
            .trim()
        tokenResult = clean.takeIf { it.isNotBlank() && !it.startsWith("MFA.", ignoreCase = true) }
        if (tokenResult == null) {
            Log.w(TAG, "Token received via $source was blank/MFA — ignored")
            return
        }
        polling = false
        handler.removeCallbacks(pollRunnable)
        Log.d(TAG, "Token received via $source")
        val intent = Intent().apply { putExtra(EXTRA_DISCORD_TOKEN, tokenResult) }
        setResult(Activity.RESULT_OK, intent)
        finish()
    }

    override fun onBackPressed() {
        // One last attempt before discarding the WebView: users often hit back
        // immediately after login, before the periodic extractor runs.
        startPolling()
        readTokenFromCookies()?.let { deliverToken(it, "cookie-on-back") }
        super.onBackPressed()
    }

    override fun onDestroy() {
        polling = false
        handler.removeCallbacks(pollRunnable)

        // TEARDOWN: stop loading, navigate to blank, clear instance-level state,
        // destroy the WebView, then wipe shared cookies/WebStorage so no Discord
        // tokens linger on disk after the screen is disposed.
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.clearHistory()
        webView.clearCache(true)
        webView.removeAllViews()
        webView.destroy()

        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()

        super.onDestroy()
    }

    companion object {
        const val TAG = "WebViewActivity"
        const val JS_BRIDGE_NAME = "Android"
        const val EXTRA_DISCORD_TOKEN = "discord_token"
        const val TOKEN_POLL_INTERVAL_MS = 1_000L

        @JvmStatic
        fun createIntent(context: android.content.Context, url: String): Intent =
            Intent(context, WebViewActivity::class.java).apply { putExtra("url", url) }
    }
}

/**
 * Wipes all shared WebView cookies, localStorage/IndexedDB, and cache so each
 * gateway login session starts fresh like an ephemeral tab.
 *
 * Must be called BEFORE [WebView.loadUrl] so Discord does not read a stale session
 * cookie and auto-login into the previous account.
 *
 * @param webView optional WebView instance whose in-memory cache/history/form data
 *   should also be cleared. May be null; cookie/WebStorage wipes are global anyway.
 */
suspend fun clearWebViewSessionState(webView: WebView? = null) {
    // 1. Clear all cookies and flush immediately so old Discord sessions cannot persist.
    //    removeAllCookies is asynchronous; loadUrl must wait for its callback to avoid
    //    racing with Discord reading the old session cookie.
    suspendCancellableCoroutine { cont ->
        val cookieManager = CookieManager.getInstance()
        cookieManager.removeAllCookies {
            cookieManager.flush()
            if (cont.isActive) cont.resume(Unit)
        }
    }

    // 2. Clear HTML5 WebStorage (localStorage / sessionStorage / IndexedDB) where
    //    Discord stores tokens.
    WebStorage.getInstance().deleteAllData()

    // 3. Clear in-memory and disk cache/history/form data on the active WebView instance.
    webView?.apply {
        clearCache(true)
        clearHistory()
        clearFormData()
    }
}

/**
 * Configures a WebView instance for isolated, non-persistent login sessions.
 *
 * Disables disk cache and form autofill so the WebView does not persist login state
 * across sessions, while keeping DOM storage enabled (Discord's web login SPA
 * requires domStorageEnabled=true to render).
 */
fun WebView.configureEphemeralLoginSettings() {
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true // Required for Discord's web login SPA to render
        cacheMode = WebSettings.LOAD_NO_CACHE
        databaseEnabled = false
        saveFormData = false
        setSupportMultipleWindows(false)
    }
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
}
