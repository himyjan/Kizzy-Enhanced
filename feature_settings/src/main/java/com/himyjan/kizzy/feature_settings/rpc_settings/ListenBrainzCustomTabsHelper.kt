package com.himyjan.kizzy.feature_settings.rpc_settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent

const val LISTENBRAINZ_PROFILE_URL = "https://listenbrainz.org/profile/"

/**
 * Opens the ListenBrainz profile page so the user can copy their user token.
 *
 * Prefers [AuthTabIntent] when the device browser supports it (provides
 * ActivityResultLauncher integration for the OAuth-compatible browser session).
 * Falls back to a regular [CustomTabsIntent] when AuthTabIntent is unavailable.
 *
 * Uses a non-ephemeral browsing session so the user's existing MusicBrainz
 * login cookies are preserved — they should already be signed in to
 * listenbrainz.org and can copy their token without re-entering credentials.
 *
 * @param launcher ActivityResultLauncher registered by the host Activity/Composable.
 * @param context Android Context for fallback CustomTabsIntent launch.
 * @param url Profile page URL (default: https://listenbrainz.org/profile/).
 */
fun openListenBrainzProfile(
    launcher: ActivityResultLauncher<Intent>,
    context: Context,
    url: String = LISTENBRAINZ_PROFILE_URL,
) {
    val uri = Uri.parse(url)

    // Prefer AuthTabIntent when supported by the browser.
    val browserPackage = CustomTabsClient.getPackageName(context, null)
    val activity = context as? Activity
    val authTabSupported = activity != null &&
        browserPackage != null &&
        CustomTabsClient.isAuthTabSupported(activity, browserPackage)

    if (authTabSupported) {
        val authTabIntent = AuthTabIntent.Builder().build()
        authTabIntent.launch(launcher, uri, "https")
    } else {
        // Fallback to regular CustomTabsIntent.
        val customTabsIntent = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setUrlBarHidingEnabled(true)
            .build()
        customTabsIntent.launchUrl(context, uri)
    }
}
