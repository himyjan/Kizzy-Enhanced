package com.himyjan.kizzy.feature_rpc_base.services

import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * Content intent shared by every ongoing RPC notification so tapping the
 * notification always brings Kizzy back to the foreground.
 *
 * Best practice notes:
 * - Resolve the launcher activity through [android.content.pm.PackageManager.getLaunchIntentForPackage]
 *   instead of hardcoding an Activity class. This keeps working across flavors
 *   (GitHub/Play) and cloned installs, whose entry activity can differ.
 * - [Intent.FLAG_ACTIVITY_NEW_TASK] is required when starting an Activity from a
 *   Service/notification (outside an existing task). CLEAR_TOP + SINGLE_TOP reuse
 *   the existing task instead of stacking a duplicate copy of the app.
 * - [PendingIntent.FLAG_IMMUTABLE] is mandatory on Android 12+ and is safe here
 *   because we never let the notification fill in extras.
 * - UPDATE_CURRENT keeps the token stable across notification refreshes, so a
 *   already-scheduled tap is not invalidated on every presence tick.
 */
internal fun Context.appLaunchPendingIntent(requestCode: Int = 0): PendingIntent {
    val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        ?: Intent(Intent.ACTION_MAIN).setPackage(packageName).addCategory(Intent.CATEGORY_LAUNCHER)

    launchIntent.addFlags(
        Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP,
    )

    return PendingIntent.getActivity(
        this,
        requestCode,
        launchIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
