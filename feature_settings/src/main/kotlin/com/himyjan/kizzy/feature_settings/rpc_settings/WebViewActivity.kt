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
import android.content.Context
import android.content.Intent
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
import androidx.activity.OnBackPressedCallback
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.himyjan.kizzy.feature_settings.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Ephemeral-session WebView activity used for Gateway login and OAuth2 callback interception.
 *
 * Wipes shared [CookieManager] and [WebStorage] state before loading so previous sessions are
 * not silently reused, polls for Discord's session token across SPA navigation, and tears down
 * WebView/storage state on destroy.
 */
class WebViewActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var tokenResult: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private var polling = false

    private class TokenBridge(private val callback: (String) -> Unit) {
        @JavascriptInterface
        fun onTokenReceived(token: String) {
            callback(token)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling || tokenResult != null || isFinishing || isDestroyed) return
            val cookieToken = readTokenFromCookies()
            if (cookieToken != null) {
                deliverToken(cookieToken, "cookie")
                return
            }
            if (::webView.isInitialized) {
                injectTokenExtractor(webView)
            }
            handler.postDelayed(this, TOKEN_POLL_INTERVAL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        webView = findViewById(R.id.webview)
        webView.configureEphemeralLoginSettings()

        webView.addJavascriptInterface(
            TokenBridge { token ->
                Log.d(TAG, "Token received via JS bridge")
                if (token.isNotBlank()) deliverToken(token, "js-bridge")
            },
            JS_BRIDGE_NAME,
        )

        webView.webViewClient = object : WebViewClient() {
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                val uri = url.toUri()
                if (uri.scheme == "kizzy" && uri.host == "oauth2" && uri.path == "/callback") {
                    val intent = Intent().apply { data = uri }
                    setResult(Activity.RESULT_OK, intent)
                    finish()
                    return true
                }
                return false
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onReceivedError(
                view: WebView,
                errorCode: Int,
                description: String,
                failingUrl: String,
            ) {
                Log.e(TAG, "WebView error: $description (code=$errorCode, url=$failingUrl)")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                startPolling()
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    readTokenFromCookies()?.let {
                        deliverToken(it, "cookie-on-back")
                        return
                    }
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            },
        )

        val url = intent.getStringExtra("url") ?: "https://discord.com/login"
        lifecycleScope.launch {
            clearWebViewSessionState(webView)
            if (!isFinishing && !isDestroyed && ::webView.isInitialized) {
                webView.loadUrl(url)
                startPolling()
            }
        }
    }

    private fun startPolling() {
        if (polling || tokenResult != null || isFinishing || isDestroyed) return
        polling = true
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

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
        handler.removeCallbacksAndMessages(null)
        Log.d(TAG, "Token received via $source")
        val intent = Intent().apply { putExtra(EXTRA_DISCORD_TOKEN, tokenResult) }
        setResult(Activity.RESULT_OK, intent)
        finish()
    }

    override fun onDestroy() {
        polling = false
        handler.removeCallbacksAndMessages(null)

        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.clearHistory()
            webView.clearCache(true)
            webView.removeAllViews()
            webView.destroy()
        }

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
        fun createIntent(context: Context, url: String): Intent =
            Intent(context, WebViewActivity::class.java).apply { putExtra("url", url) }
    }
}

/**
 * Wipes shared WebView cookies, WebStorage, and per-instance cache/history/form state
 * before loading a login URL so prior session cookies or storage entries are not reused.
 */
suspend fun clearWebViewSessionState(webView: WebView? = null) {
    suspendCancellableCoroutine { cont ->
        val cookieManager = CookieManager.getInstance()
        cookieManager.removeAllCookies {
            cookieManager.flush()
            if (cont.isActive) cont.resume(Unit)
        }
    }

    WebStorage.getInstance().deleteAllData()

    webView?.apply {
        clearCache(true)
        clearHistory()
        clearFormData()
    }
}

/**
 * Configures a WebView instance for non-persistent login sessions while retaining DOM storage
 * needed by web login SPAs.
 */
// JavaScript is required for Discord's login SPA and its in-page token bridge;
// only trusted first-party login URLs are loaded by this ephemeral WebView.
@SuppressLint("SetJavaScriptEnabled")
@Suppress("DEPRECATION")
fun WebView.configureEphemeralLoginSettings() {
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        cacheMode = WebSettings.LOAD_NO_CACHE
        databaseEnabled = false
        saveFormData = false
        setSupportMultipleWindows(false)
    }
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
}