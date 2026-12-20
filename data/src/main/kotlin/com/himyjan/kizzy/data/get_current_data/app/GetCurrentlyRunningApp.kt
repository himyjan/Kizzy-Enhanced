/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * GetAppsUseCase.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  ******************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.get_current_data.app

import android.annotation.SuppressLint
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.domain.interfaces.LogTags
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject

/**
 * Resolves the currently active foreground application via [UsageStatsManager] and builds a
 * [CommonRpc] payload with its friendly application label and icon.
 */
class GetCurrentlyRunningApp @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val usageStatsManager: UsageStatsManager? by lazy {
        context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
    }

    // Deduplicates repeated empty/excluded foreground package logs across unchanged poll cycles.
    private var lastLoggedEmptyPackage: String? = null

    /**
     * Returns a [CommonRpc] representing the active foreground app within [lookBackMs],
     * or an empty [CommonRpc] if no eligible foreground package is found.
     */
    operator fun invoke(lookBackMs: Long = DEFAULT_LOOK_BACK_MS): CommonRpc {
        if (!BuildConfig.ENABLE_APP_DETECTION) {
            Log.d(LogTags.APP_DETECTION, "GetCurrentlyRunningApp: app detection disabled (Play flavor)")
            return CommonRpc()
        }
        val safeLookBackMs = lookBackMs.coerceAtLeast(MIN_LOOK_BACK_MS)
        val manager = usageStatsManager
        if (manager == null) {
            Log.w(LogTags.APP_DETECTION, "GetCurrentlyRunningApp: UsageStatsManager unavailable")
            return CommonRpc()
        }

        val now = System.currentTimeMillis()
        val scanResult = queryForegroundEvents(
            manager = manager,
            beginTimeMs = (now - safeLookBackMs).coerceAtLeast(0L),
            endTimeMs = now,
        )

        val packageName = scanResult.activeForegroundPackage
            ?: scanResult.latestPackage
            ?: queryFallbackUsageStats(manager, now)

        if (packageName.isNullOrBlank() || packageName in EXCLUDED_PACKAGES) {
            if (lastLoggedEmptyPackage != packageName) {
                lastLoggedEmptyPackage = packageName
                Log.d(
                    LogTags.APP_DETECTION,
                    "GetCurrentlyRunningApp queryEvents: eventCount=${scanResult.eventCount} " +
                        "latestPackage=${scanResult.latestPackage} latestTimestamp=${scanResult.latestTimestamp} " +
                        "lookBackMs=$safeLookBackMs; returning empty ($packageName)",
                )
            }
            return CommonRpc()
        }

        lastLoggedEmptyPackage = null
        val appLabel = resolveApplicationLabel(packageName)
        Log.d(LogTags.APP_DETECTION, "GetCurrentlyRunningApp: returning app=$packageName ($appLabel)")

        return CommonRpc(
            name = appLabel,
            largeImage = RpcImage.ApplicationIcon(packageName, context),
            packageName = packageName,
        )
    }

    private fun resolveApplicationLabel(packageName: String): String =
        try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString().trim().takeIf { it.isNotEmpty() } ?: packageName
        } catch (_: Exception) {
            packageName
        }

    private fun queryFallbackUsageStats(manager: UsageStatsManager, nowMs: Long): String? {
        val statsBegin = (nowMs - STATS_LOOKBACK_MS).coerceAtLeast(0L)
        val stats = try {
            @SuppressLint("MissingPermission")
            manager.queryUsageStats(UsageStatsManager.INTERVAL_BEST, statsBegin, nowMs)
        } catch (e: Exception) {
            Log.w(LogTags.APP_DETECTION, "GetCurrentlyRunningApp: queryUsageStats fallback failed", e)
            null
        }.orEmpty()

        val fallbackPkg = stats
            .filter { stat ->
                val pkg = stat.packageName?.takeIf { it.isNotBlank() } ?: return@filter false
                pkg != context.packageName && pkg !in EXCLUDED_PACKAGES && pkg !in SYSTEM_PACKAGES && stat.lastTimeUsed > 0L
            }
            .maxByOrNull { it.lastTimeUsed }
            ?.packageName

        if (fallbackPkg != null) {
            Log.d(LogTags.APP_DETECTION, "GetCurrentlyRunningApp: fallback package=$fallbackPkg")
        }
        return fallbackPkg
    }

    internal data class EventScanResult(
        val eventCount: Int,
        val latestPackage: String?,
        val latestTimestamp: Long,
        val activeForegroundPackage: String?,
    )

    internal companion object {
        const val MIN_LOOK_BACK_MS = 1_000L
        const val DEFAULT_LOOK_BACK_MS = 10 * 60_000L
        private const val STATS_LOOKBACK_MS = 24 * 60 * 60_000L

        val EXCLUDED_PACKAGES = setOf(
            // Kizzy itself is intentionally NOT excluded: the known-good 972bd49 build showed
            // "Playing Kizzy Enhanced" while Kizzy was foreground. Excluding self made the
            // detector fall through to the launcher and clear the App Detection presence.
            "com.discord",
        )

        private val SYSTEM_PACKAGES = setOf(
            "android",
            "com.android.systemui",
        )

        internal fun queryForegroundEvents(
            manager: UsageStatsManager,
            beginTimeMs: Long,
            endTimeMs: Long,
        ): EventScanResult {
            val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                UsageEvents.Event.ACTIVITY_RESUMED
            } else {
                @Suppress("DEPRECATION")
                UsageEvents.Event.MOVE_TO_FOREGROUND
            }
            val backgroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                UsageEvents.Event.ACTIVITY_PAUSED
            } else {
                @Suppress("DEPRECATION")
                UsageEvents.Event.MOVE_TO_BACKGROUND
            }

            var eventCount = 0
            var latestPackage: String? = null
            var latestTimestamp = 0L
            var activeForegroundPackage: String? = null
            var activeForegroundTimestamp = 0L

            try {
                @SuppressLint("MissingPermission")
                val events = manager.queryEvents(beginTimeMs, endTimeMs)
                val event = UsageEvents.Event()
                while (events != null && events.hasNextEvent()) {
                    events.getNextEvent(event)
                    eventCount++

                    val pkg = event.packageName?.takeIf { it.isNotBlank() } ?: continue
                    if (pkg in SYSTEM_PACKAGES || pkg in EXCLUDED_PACKAGES) continue

                    when (event.eventType) {
                        // foregroundType already maps to ACTIVITY_RESUMED on Q+ and MOVE_TO_FOREGROUND below Q.
                        foregroundType -> {
                            if (event.timeStamp >= latestTimestamp) {
                                latestTimestamp = event.timeStamp
                                latestPackage = pkg
                            }
                            if (event.timeStamp >= activeForegroundTimestamp) {
                                activeForegroundTimestamp = event.timeStamp
                                activeForegroundPackage = pkg
                            }
                        }
                        // backgroundType already maps to ACTIVITY_PAUSED on Q+ and MOVE_TO_BACKGROUND below Q.
                        backgroundType,
                        UsageEvents.Event.ACTIVITY_STOPPED -> {
                            // Clear active foreground only if the currently tracked foreground app exited.
                            if (pkg == activeForegroundPackage && event.timeStamp >= activeForegroundTimestamp) {
                                activeForegroundPackage = null
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(LogTags.APP_DETECTION, "Failed to query usage events", e)
            }

            return EventScanResult(
                eventCount = eventCount,
                latestPackage = latestPackage,
                latestTimestamp = latestTimestamp,
                activeForegroundPackage = activeForegroundPackage,
            )
        }
    }
}