package com.himyjan.kizzy.feature_apps_rpc

import androidx.compose.runtime.Immutable
import com.himyjan.kizzy.data.utils.AppsInfo

/**
 * Immutable UI state for the Apps RPC configuration screen.
 *
 * @property apps Installed application entries available for foreground detection.
 * @property enabledApps Map of package name to enabled state for quick lookup.
 * @property activityTypes Map of package name to user-selected activity type override.
 * @property activityType Default activity type applied when no per-app override exists.
 * @property isLoading True while the initial installed application list is loading.
 */
@Immutable
data class AppsState(
    val apps: List<AppsInfo> = emptyList(),
    val enabledApps: Map<String, Boolean> = emptyMap(),
    val activityTypes: Map<String, Int> = emptyMap(),
    val activityType: Int = -1,
    val isLoading: Boolean = true,
)