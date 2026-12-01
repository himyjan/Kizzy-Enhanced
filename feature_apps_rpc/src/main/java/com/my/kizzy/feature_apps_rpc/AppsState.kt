package com.my.kizzy.feature_apps_rpc

import androidx.compose.runtime.Immutable
import com.my.kizzy.data.utils.AppsInfo

/**
 * Immutable UI state for the Apps RPC configuration screen.
 *
 * @property apps Installed application entries available for foreground detection.
 * @property enabledApps Map of package name to enabled state for quick lookup.
 * @property isLoading True while the initial installed application list is loading.
 */
@Immutable
data class AppsState(
    val apps: List<AppsInfo> = emptyList(),
    val enabledApps: Map<String, Boolean> = emptyMap(),
    val isLoading: Boolean = true,
)