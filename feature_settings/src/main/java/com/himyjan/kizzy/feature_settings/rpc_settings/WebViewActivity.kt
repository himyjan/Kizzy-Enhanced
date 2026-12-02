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
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import com.himyjan.kizzy.feature_settings.R

/**
 * WebViewActivity for gateway login.
 *
 * In some network environments, the system browser cannot access Discord OAuth pages.
 * This activity uses Android WebView to render Discord account authorization login.
 */
class WebViewActivity : ComponentActivity() {

    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        webView = findViewById(R.id.webview)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.javaScriptCanOpenWindowsAutomatically = true

        webView.webViewClient = object : WebViewClient() {
            @SuppressLint("NewApi")
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                android.util.Log.d("WebViewActivity", "Loading URL: $url")

                // When redirecting back to kizzy://oauth2/callback, login is complete
                if (url.startsWith("kizzy://oauth2/callback")) {
                    val intent = Intent()
                    intent.data = request.url
                    setResult(android.app.Activity.RESULT_OK, intent)
                    finish()
                    return true
                }

                // Allow loading other Discord-related pages
                return false
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                android.util.Log.e("WebViewActivity", "WebView error: ${error.description} (code=${error.errorCode})")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                android.util.Log.d("WebViewActivity", "Page loaded: $url")
            }
        }

        val url = intent.getStringExtra("url") ?: "https://discord.com/login"
        webView.loadUrl(url)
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
