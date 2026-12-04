/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * GetForegroundPackage.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  ******************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.get_current_data.app

import android.app.usage.UsageStatsManager
import android.content.Context
import android.util.Log
import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.domain.interfaces.LogTags
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject

/**
 * Returns the package name of the app currently in the foreground via [UsageStatsManager][cite: 17].
 *
 * Uses [GetCurrentlyRunningApp.queryForegroundEvents] so foreground transitions and
 * background exits are tracked consistently without duplicating event-query logic[cite: 16, 17].
 */
class GetForegroundPackage @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val usageStatsManager: UsageStatsManager? by lazy {
        context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
    }

    /**
     * Returns the current foreground package name within [lookBackMs], or `null` if none is
     * active or Usage Access is unavailable[cite: 17].
     */
    operator fun invoke(lookBackMs: Long = DEFAULT_LOOK_BACK_MS): String? {
        if (!BuildConfig.ENABLE_APP_DETECTION) {
            Log.d(LogTags.APP_DETECTION, "GetForegroundPackage: app detection disabled (Play flavor)")
            return null
        }
        val safeLookBackMs = lookBackMs.coerceAtLeast(MIN_LOOK_BACK_MS)
        val manager = usageStatsManager ?: return null

        return try {
            val now = System.currentTimeMillis()
            val scanResult = GetCurrentlyRunningApp.queryForegroundEvents(
                manager = manager,
                beginTimeMs = (now - safeLookBackMs).coerceAtLeast(0L),
                endTimeMs = now,
            )
            scanResult.activeForegroundPackage ?: scanResult.latestPackage
        } catch (e: Exception) {
            Log.w(LogTags.APP_DETECTION, "GetForegroundPackage: failed to resolve package", e)
            null
        }
    }

    private companion object {
        const val MIN_LOOK_BACK_MS = 1_000L
        const val DEFAULT_LOOK_BACK_MS = 10 * 60_000L
    }
}