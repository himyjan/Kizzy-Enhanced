/*
 *
 *  ******************************************************************
 *  *  *  * Copyright (C) 2022
 *  *  *  * WebViewActivity.kt is part of Kizzy
 *  *  *  * and can not be copied and/or distributed without the express
 *  *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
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
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import com.himyjan.kizzy.feature_settings.R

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
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.javaScriptCanOpenWindowsAutomatically = true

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
        webView.loadUrl(url)
        startPolling()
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
        tokenResult = token.takeIf { it.isNotBlank() }
        if (tokenResult == null) return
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
        webView.destroy()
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
