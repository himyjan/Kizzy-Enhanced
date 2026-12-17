package com.himyjan.kizzy.feature_settings.rpc_settings

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.activity.result.ActivityResultLauncher
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import com.himyjan.kizzy.domain.interfaces.LogTags

const val LISTENBRAINZ_PROFILE_URL = "https://listenbrainz.org/profile/"

/**
 * Opens the ListenBrainz profile page in a browser tab so the user can copy their user token.
 *
 * Prefers [AuthTabIntent] when a browser supporting Auth Tabs is available and [context] is an
 * [Activity], falling back to [CustomTabsIntent]. Preserves cookies so existing MusicBrainz /
 * ListenBrainz sessions remain signed in.
 *
 * @return `true` if a browser tab intent was dispatched, `false` if no handler was available.
 */
fun openListenBrainzProfile(
    launcher: ActivityResultLauncher<Intent>,
    context: Context,
    url: String = LISTENBRAINZ_PROFILE_URL,
): Boolean {
    val uri = url.toUri()
    val browserPackage = CustomTabsClient.getPackageName(context, null)
    val activity = context as? Activity
    val authTabSupported = activity != null &&
        browserPackage != null &&
        CustomTabsClient.isAuthTabSupported(activity, browserPackage)

    return try {
        if (authTabSupported) {
            val authTabIntent = AuthTabIntent.Builder().build()
            authTabIntent.launch(launcher, uri, "https")
        } else {
            val customTabsIntent = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .setUrlBarHidingEnabled(true)
                .build()
            customTabsIntent.launchUrl(context, uri)
        }
        true
    } catch (e: ActivityNotFoundException) {
        Log.w(LogTags.SETTINGS, "No browser available to open ListenBrainz profile", e)
        false
    } catch (e: SecurityException) {
        Log.w(LogTags.SETTINGS, "Security exception opening ListenBrainz profile", e)
        false
    }
}