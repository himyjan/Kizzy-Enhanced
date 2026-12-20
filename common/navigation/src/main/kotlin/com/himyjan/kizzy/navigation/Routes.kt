package com.himyjan.kizzy.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/**
 * Navigation 3 destination keys for Kizzy.
 *
 * Best practices applied:
 * - Every key implements [NavKey] and is [@Serializable] so [rememberNavBackStack]
 *   can save and restore the back stack across configuration changes and process death.
 * - Route keys are grouped by feature area below. When adding a new feature,
 *   consider moving its route keys into that feature module and assembling them
 *   here in [entryProvider] (see Kizzy.kt) to keep module coupling low.
 * - [contentKey] is derived automatically from `key.toString() + key::class.toString()`.
 *   Avoid giving two routes the same simple name in different packages to prevent
 *   contentKey collisions.
 *
 * Route ownership guide:
 *   Setup, Home                    -> :app (core app flow)
 *   MediaRpc, ManualRpc, CustomRpc -> :feature_media_rpc / :feature_manual_rpc / :feature_custom_rpc
 *   AppsDetection                  -> :feature_apps_rpc
 *   Profile, RpcPreview            -> :feature_profile
 *   StyleAndAppearance, Languages, About, RpcSettings, LogsScreen,
 *   DarkTheme, ProfileWidgetBoard, Leaderboard, Credits -> :feature_settings
 */
@Serializable
sealed interface AppRoute : NavKey {

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Core app flow — owned by :app                                           │
    // └─────────────────────────────────────────────────────────────────────────┘
    @Serializable
    object Setup : AppRoute

    @Serializable
    object Home : AppRoute

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Feature: Local AI Assistant — owned by :app                             │
    // │ Voice-to-RPC + model manager (LiteRT-LM / Gemma 4 E2B)                   │
    // └─────────────────────────────────────────────────────────────────────────┘
    @Serializable
    object Assistant : AppRoute

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Feature: Media RPC — owned by :feature_media_rpc                        │
    // └─────────────────────────────────────────────────────────────────────────┘
    @Serializable
    data class MediaRpc(val instanceId: String? = null) : AppRoute

    @Serializable
    data class MediaRpcInstance(val instanceId: String) : AppRoute

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Feature: Manual RPC — owned by :feature_manual_rpc                      │
    // └─────────────────────────────────────────────────────────────────────────┘
    @Serializable
    data class ManualRpc(val instanceId: String? = null) : AppRoute

    @Serializable
    data class ManualRpcInstance(val instanceId: String) : AppRoute

    @Serializable
    data class ManualRpcApps(val instanceId: String? = null) : AppRoute

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Feature: Custom RPC — owned by :feature_custom_rpc                      │
    // └─────────────────────────────────────────────────────────────────────────┘
    @Serializable
    data class CustomRpc(val instanceId: String? = null) : AppRoute

    @Serializable
    data class CustomRpcInstance(val instanceId: String) : AppRoute

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Feature: App Detection — owned by :feature_apps_rpc                     │
    // └─────────────────────────────────────────────────────────────────────────┘
    @Serializable
    object AppsDetection : AppRoute

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Feature: Profile & Account — owned by :feature_profile                  │
    // └─────────────────────────────────────────────────────────────────────────┘
    @Serializable
    object Profile : AppRoute

    @Serializable
    data class RpcPreview(
        val userId: String,
        val avatarUrl: String,
        val instanceId: String? = null,
    ) : AppRoute

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Feature: Settings — owned by :feature_settings                          │
    // └─────────────────────────────────────────────────────────────────────────┘
    @Serializable
    object StyleAndAppearance : AppRoute

    @Serializable
    object Languages : AppRoute

    @Serializable
    object About : AppRoute

    @Serializable
    object RpcSettings : AppRoute

    @Serializable
    object LogsScreen : AppRoute

    @Serializable
    object DarkTheme : AppRoute

    @Serializable
    object ProfileWidgetBoard : AppRoute

    @Serializable
    object Leaderboard : AppRoute

    @Serializable
    object Credits : AppRoute
}
