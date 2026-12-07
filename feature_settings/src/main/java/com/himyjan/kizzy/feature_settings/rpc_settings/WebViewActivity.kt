/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  *  * WebViewActivity.kt is part of Kizzy
 *  *  *  *  and can not be copied and/or distributed without the express
 *  *  *  * permission of yzziK(Vaibhav)
 *  *  * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_settings.rpc_settings

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import com.himyjan.kizzy.feature_settings.R

/**
 * WebViewActivity for gateway login.
 *
 * Loads Discord's login page in a WebView. After the user logs in, uses JS hooks
 * to extract Discord's session token from localStorage/cookies (no OAuth2 flow).
 * Returns the token via activity result.
 *
 * Android 18 (API 38) compatibility:
 *   - WebSettings.getAllowContentAccess() defaults to false for apps targeting API 38+,
 *     blocking content:// URIs in WebView. This activity only loads
 *     https://discord.com/login (https scheme), so it is NOT affected by this change.
 *   - No content:// URIs are loaded into this WebView; no setAllowContentAccess(true) is needed.
 */
class WebViewActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var tokenResult: String? = null

    /**
     * LEGACY / UNSUPPORTED BY DISCORD: receives a raw *user account token* extracted
     * from discord.com. This is NOT OAuth2 and is not a PKCE flow.
     *
     * Best-practice note kept deliberately in code: using user tokens to automate a
     * client (self-bot) violates Discord's Terms of Service and risks account
     * termination. This path is preserved because existing users rely on it for
     * Gateway v10 + platform-spoofed presence. Never expose this bridge to any
     * origin other than Discord, and never log the token itself.
     */
    private class TokenBridge(private val callback: (String) -> Unit) {
        @JavascriptInterface
        fun onTokenReceived(token: String) {
            callback(token)
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        webView = findViewById(R.id.webview)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.javaScriptCanOpenWindowsAutomatically = true

        // Register JS bridge so Discord's page can send the extracted token back to Android
        webView.addJavascriptInterface(TokenBridge { token ->
            // Never log credential values — only the fact that a token was delivered.
            Log.d("WebViewActivity", "Token received via JS bridge")
            tokenResult = token.takeIf { it.isNotBlank() }
            if (tokenResult != null) {
                val intent = Intent()
                intent.putExtra("discord_token", tokenResult)
                setResult(android.app.Activity.RESULT_OK, intent)
                finish()
            }
        }, "Android")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                Log.d("WebViewActivity", "Loading URL: $url")

                // OAuth2 callback redirect — exact scheme/host/path match (OAuth 2.1).
                val uri = android.net.Uri.parse(url)
                if (uri.scheme == "kizzy" && uri.host == "oauth2" && uri.path == "/callback") {
                    val intent = Intent()
                    intent.data = android.net.Uri.parse(url)
                    setResult(android.app.Activity.RESULT_OK, intent)
                    finish()
                    return true
                }

                // Allow loading other Discord-related pages
                return false
            }

            override fun onReceivedError(view: WebView, errorCode: Int, description: String, failingUrl: String) {
                Log.e("WebViewActivity", "WebView error: $description (code=$errorCode, url=$failingUrl)")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                Log.d("WebViewActivity", "Page loaded: $url")
                // After login, Discord redirects away from /login. Inject JS to extract the token.
                url?.let { pageUrl ->
                    if (pageUrl.contains("discord.com") && !pageUrl.contains("/login") && !pageUrl.contains("/logout")) {
                        injectTokenExtractor(view)
                    }
                }
            }
        }

        val url = intent.getStringExtra("url") ?: "https://discord.com/login"
        Log.d("WebViewActivity", "Loading: $url")
        webView.loadUrl(url)
    }

    /**
     * Injects JavaScript into the WebView to read Discord's session token from
     * localStorage and send it back to Android via the JS bridge.
     */
    private fun injectTokenExtractor(view: WebView?) {
        view ?: return
        // Avoid injecting multiple times
        if (tokenResult != null) return

        val js = """
            (function() {
                try {
                    var token = localStorage.getItem('token');
                    if (token && token.startsWith('MFA.')) {
                        // MFA token, not the main session token
                        return;
                    }
                    if (token) {
                        Android.onTokenReceived(token);
                        return;
                    }
                    // Fallback: try reading from Discord's webpack chunks or cookie
                    var cookieToken = document.cookie.match(/token=([^;]+)/);
                    if (cookieToken) {
                        Android.onTokenReceived(cookieToken[1]);
                    }
                } catch (e) {
                    console.error("Token extraction failed:", e);
                }
            })();
        """.trimIndent()

        view.evaluateJavascript(js) { result ->
            Log.d("WebViewActivity", "JS token extraction result: $result")
        }
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        fun createIntent(context: android.content.Context, url: String): Intent {
            return Intent(context, WebViewActivity::class.java).apply {
                putExtra("url", url)
            }
        }
    }
}
