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

    // App Detection RPC override settings (parallel to Manual RPC override solution).
    val templateName: String = "",
    val templateDetails: String = "",
    val templateState: String = "",
    val enableTimestamps: Boolean = true,
    val showAppIcon: Boolean = false,
    val useButtons: Boolean = false,
    val button1Text: String = "",
    val button1Url: String = "",
    val button2Text: String = "",
    val button2Url: String = "",
    val useCustomAppId: Boolean = false,
    val customAppId: String = "",
    val status: String = "",
    val largeImage: String = "",
    val smallImage: String = "",
    val largeText: String = "",
    val smallText: String = "",
    val streamUrl: String = "",
    val detailsUrl: String = "",
    val stateUrl: String = "",
    val largeUrl: String = "",
    val smallUrl: String = "",
    val partyId: String = "",
    val partyCurrentSize: String = "",
    val partyMaxSize: String = "",
    val secretsJoin: String = "",
    val secretsSpectate: String = "",
    val secretsMatch: String = "",
    val flags: String = "",
    val timestampCustomStart: String = "",
    val timestampCustomEnd: String = "",
    val activityTypeStr: String = "",
    val platform: String = "",
    val isActivityTypeExpanded: Boolean = false,
    val isStatusExpanded: Boolean = false,
    val isPlatformExpanded: Boolean = false,
)