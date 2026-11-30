package com.my.kizzy.feature_settings.rpc_settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import kotlin.Result

const val LISTENBRAINZ_PROFILE_URL = "https://listenbrainz.org/profile/"

/**
 * Opens the ListenBrainz profile page in Custom Tabs so the user can copy their user token.
 * Falls back to a standard [Intent.ACTION_VIEW] if no Custom Tabs provider is installed.
 *
 * Use a standard (non-ephemeral) CustomTabsIntent so the user's existing browser login
 * session on listenbrainz.org is already active when the page loads.
 */
fun openListenBrainzProfileInCustomTab(
    context: Context,
    url: String = LISTENBRAINZ_PROFILE_URL,
): Result<Unit> = Result.runCatching {
    val uri = Uri.parse(url)
    try {
        val customTabsIntent = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setUrlBarHidingEnabled(true)
            .build()
        customTabsIntent.launchUrl(context, uri)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    }
}
