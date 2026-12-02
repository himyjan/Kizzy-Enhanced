package com.himyjan.kizzy.feature_startup

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.getSystemService
import com.himyjan.kizzy.resources.R

enum class BackgroundDataStatus {
    ALLOWED,
    RESTRICTED_BY_USER_OR_SAVER,
}

/**
 * Android does not let a third-party app flip the background-data switch.
 * Read the current restriction so the setup page can show an accurate badge.
 */
fun getBackgroundDataStatus(context: Context): BackgroundDataStatus {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return BackgroundDataStatus.ALLOWED
    val connectivityManager = context.getSystemService<ConnectivityManager>()
        ?: return BackgroundDataStatus.ALLOWED

    return when (connectivityManager.restrictBackgroundStatus) {
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED ->
            BackgroundDataStatus.RESTRICTED_BY_USER_OR_SAVER
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED,
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED,
        -> BackgroundDataStatus.ALLOWED
        else -> BackgroundDataStatus.ALLOWED
    }
}

sealed interface SettingsLaunchResult {
    data object OpenedAppDataUsage : SettingsLaunchResult
    data object OpenedAppDetailsFallback : SettingsLaunchResult
    data object Failed : SettingsLaunchResult
}

/**
 * Try public Settings actions in priority order. Custom ROMs can resolve an
 * intent but still throw when starting it, so each candidate is launched in a
 * try/catch and the next one is attempted on failure.
 */
fun launchBackgroundDataSettingsSafely(context: Context): SettingsLaunchResult {
    val packageUri = Uri.fromParts("package", context.packageName, null)

    val attempts: List<Pair<Intent, Boolean>> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            add(Intent(Settings.ACTION_DATA_USAGE_SETTINGS, packageUri) to true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            add(Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, packageUri) to true)
        }
        add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri) to false)
    }

    for ((intent, isDataSpecific) in attempts) {
        val candidate = Intent(intent).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (candidate.resolveActivity(context.packageManager) == null) continue

        val launched = runCatching { context.startActivity(candidate) }.isSuccess
        if (launched) {
            return if (isDataSpecific) {
                SettingsLaunchResult.OpenedAppDataUsage
            } else {
                SettingsLaunchResult.OpenedAppDetailsFallback
            }
        }
    }

    return SettingsLaunchResult.Failed
}

/** Shows a short guidance toast when the device only has the generic App info page. */
fun showBackgroundDataFallbackHint(context: Context) {
    Toast.makeText(
        context,
        R.string.background_data_fallback_hint,
        Toast.LENGTH_LONG,
    ).show()
}

fun showBackgroundDataLaunchError(context: Context) {
    Toast.makeText(
        context,
        R.string.background_data_settings_error,
        Toast.LENGTH_SHORT,
    ).show()
}
