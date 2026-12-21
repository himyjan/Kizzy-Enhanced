/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * FeaturesProvider.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.feature_rpc_base.services.ManualRpcService
import com.himyjan.kizzy.navigation.AppRoute
import com.himyjan.kizzy.preference.BUILT_IN_INSTANCES
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RpcInstance
import com.himyjan.kizzy.preference.displayLabel
import com.himyjan.kizzy.resources.R
import kotlinx.coroutines.launch

/**
 * Static metadata describing how a persisted [RpcInstance.type] behaves on the Home screen.
 */
private data class RpcTypeSpec(
    val rpcType: RpcType?,
    val routeFactory: (String) -> AppRoute?,
    @param:DrawableRes val iconRes: Int,
    @param:StringRes val tooltipRes: Int?,
    val docsLink: String,
)

/**
 * Maps an [RpcInstance.type] identifier to its runtime [RpcType], destination route, icon,
 * tooltip string resource, and documentation URL.
 */
private fun resolveRpcTypeSpec(type: String): RpcTypeSpec = when (type) {
    "media_rpc" -> RpcTypeSpec(
        rpcType = RpcType.MediaRpc,
        routeFactory = { id -> AppRoute.MediaRpc(instanceId = id) },
        iconRes = R.drawable.ic_media_rpc,
        tooltipRes = R.string.media_rpc_details,
        docsLink = ToolTipContent.MEDIA_RPC_DOCS_LINK,
    )

    "manual_rpc" -> RpcTypeSpec(
        rpcType = RpcType.ManualRpc,
        routeFactory = { id -> AppRoute.ManualRpc(instanceId = id) },
        iconRes = R.drawable.ic_manual_rpc,
        tooltipRes = R.string.manual_rpc_details,
        docsLink = ToolTipContent.MANUAL_RPC_DOCS_LINK,
    )

    "custom_rpc" -> RpcTypeSpec(
        rpcType = RpcType.CustomRpc,
        routeFactory = { id -> AppRoute.CustomRpc(instanceId = id) },
        iconRes = R.drawable.ic_custom_rpc,
        tooltipRes = R.string.custom_rpc_details,
        docsLink = ToolTipContent.CUSTOM_RPC_DOCS_LINK,
    )

    "app_detection_rpc" -> RpcTypeSpec(
        rpcType = RpcType.AppDetectionRpc,
        routeFactory = { AppRoute.AppsDetection },
        iconRes = R.drawable.ic_app_detection,
        tooltipRes = R.string.app_detection_rpc_details,
        docsLink = ToolTipContent.APP_DETECTION_DOCS_LINK,
    )

    else -> RpcTypeSpec(
        rpcType = null,
        routeFactory = { null },
        iconRes = R.drawable.ic_media_rpc,
        tooltipRes = null,
        docsLink = "",
    )
}

/**
 * Opens Usage Access settings safely, adding `FLAG_ACTIVITY_NEW_TASK` when outside an [Activity].
 */
private fun Context.launchUsageAccessSettings() {
    val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
        if (this@launchUsageAccessSettings !is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    try {
        startActivity(intent)
    } catch (_: Throwable) {
    }
}

/**
 * Builds [HomeFeature] cards from persisted RPC instances and live [RpcManager] state.
 */
@Composable
fun homeFeaturesProvider(
    prefsMap: Map<String, Any?>,
    navigateTo: (AppRoute) -> Unit,
    hasUsageAccess: State<Boolean>,
    hasNotificationAccess: State<Boolean>,
    enableUsageAccess: Boolean = false,
    userVerified: Boolean,
    onAddInstance: (RpcInstance) -> Unit = {},
    onDeleteInstance: (String) -> Unit = {},
    onReorder: (List<RpcInstance>) -> Unit = {},
): List<HomeFeature> {
    val context: Context = LocalContext.current
    // Configuration-aware resource lookup: labels must follow locale changes.
    val resources = LocalResources.current
    val rpcManager = remember(context) { RpcManager.getInstance(context) }
    val scope = rememberCoroutineScope()

    // Collect running instance IDs and recompute persisted instances when prefsMap updates.
    val activeInstances by rpcManager.activeInstances.collectAsState()
    // Track instances undergoing start/stop transitions to disable toggles during races.
    val switchingInstances by rpcManager.switchingInstances.collectAsState()
    val instances: List<RpcInstance> = remember(prefsMap) { Prefs.getHomeRpcInstances() }
    val builtInIds: Set<String> = remember { BUILT_IN_INSTANCES.mapTo(hashSetOf()) { it.id } }

    // Resolve localized strings at composition scope so event lambdas remain pure Kotlin.
    val usageAccessRequiredText = stringResource(R.string.usage_access_required_for_app_detection_rpc)
    val mediaRpcTooltip = stringResource(R.string.media_rpc_details)
    val manualRpcTooltip = stringResource(R.string.manual_rpc_details)
    val customRpcTooltip = stringResource(R.string.custom_rpc_details)
    val appDetectionTooltip = stringResource(R.string.app_detection_rpc_details)

    // Keep latest callback and state values accessible inside async event handlers.
    val latestNavigateTo by rememberUpdatedState(navigateTo)
    val latestOnDeleteInstance by rememberUpdatedState(onDeleteInstance)
    val latestActiveInstances by rememberUpdatedState(activeInstances)

    // Sync background service state once on entry.
    LaunchedEffect(rpcManager) {
        rpcManager.refreshFromServices()
    }

    // Home screen shows only the two unified entry points:
    //   - Manual RPC (can add more instances, with a per-instance media-data toggle)
    //   - App Detection RPC
    // Media RPC and Custom RPC built-ins/clones remain in code and services but are
    // hidden from the home UI; their capabilities are reachable via Manual RPC overrides.
    val visibleTypes = setOf("manual_rpc", "app_detection_rpc")
    val visibleInstances = instances.filter { it.type in visibleTypes }

    return visibleInstances.map { instance ->
        val isClone = instance.id !in builtInIds
        val isRunning = instance.id in activeInstances
        val spec = resolveRpcTypeSpec(instance.type)
        val requiresUsageAccess = spec.rpcType == RpcType.AppDetectionRpc
        // Per-instance media-data toggle (Manual RPC only). ON = live media session data;
        // OFF = static custom config from the editor. Scoped by instance id so each
        // Manual RPC card can be toggled independently.
        val isManual = instance.type == "manual_rpc"
        val mediaDataKey = Prefs.scopedKey(Prefs.MANUAL_RPC_USE_MEDIA_RPC, instance.id)
        val mediaDataEnabled = prefsMap[mediaDataKey] as? Boolean ?: true

        val tooltipText = when (spec.tooltipRes) {
            R.string.media_rpc_details -> mediaRpcTooltip
            R.string.manual_rpc_details -> manualRpcTooltip
            R.string.custom_rpc_details -> customRpcTooltip
            R.string.app_detection_rpc_details -> appDetectionTooltip
            else -> ""
        }

        HomeFeature(
            title = instance.displayLabel(context),
            icon = spec.iconRes,
            route = spec.routeFactory(instance.id),
            instanceId = instance.id,
            isChecked = isRunning,
            isDeletable = isClone,
            isSwitching = instance.id in switchingInstances,
            onClick = { destination -> latestNavigateTo(destination) },
            onCheckedChange = { enabled ->
                // Ignore toggle while a transition is in progress for this instance.
                if (instance.id in switchingInstances) return@HomeFeature

                val targetRpcType = spec.rpcType ?: return@HomeFeature

                // Require Usage Access before starting App Detection RPC.
                // Play flavor does not declare PACKAGE_USAGE_STATS
                // (enableUsageAccess = false), so App Detection RPC cannot function
                // there — block enabling it entirely. Github flavor requires a
                // granted Usage Access permission before enabling.
                if (enabled && requiresUsageAccess) {
                    if (!enableUsageAccess) {
                        return@HomeFeature
                    }
                    if (!hasUsageAccess.value) {
                        Toast.makeText(context, usageAccessRequiredText, Toast.LENGTH_LONG).show()
                        context.launchUsageAccessSettings()
                        return@HomeFeature
                    }
                }

                scope.launch {
                    if (enabled) {
                        val configString = when (instance.type) {
                            "custom_rpc" -> instance.config.takeIf { it.isNotBlank() }
                                ?: Prefs.getCustomRpcConfig(instance.id.takeIf { isClone })
                            else -> ""
                        }
                        rpcManager.switchToInstance(
                            instanceId = instance.id,
                            rpcType = targetRpcType,
                            oauthIndex = instance.oauthIndex,
                            config = configString.takeIf { it.isNotBlank() },
                        )
                    } else {
                        rpcManager.stopInstance(instance.id, targetRpcType)
                    }
                }
            },
            showSwitch = true,
            // Per-instance media-data toggle on Manual RPC cards only.
            showSecondarySwitch = isManual,
            isSecondaryChecked = mediaDataEnabled,
            secondaryLabel = if (isManual) resources.getString(R.string.home_manual_rpc_media_data) else "",
            onSecondaryCheckedChange = { newEnabled ->
                if (isManual) {
                    Prefs[Prefs.scopedKey(Prefs.MANUAL_RPC_USE_MEDIA_RPC, instance.id)] = newEnabled
                    // Apply immediately: the service re-evaluates this instance's dedup state
                    // and publishes either live media or the static override config. Without
                    // this, the toggle only took effect on the next media event.
                    if (isRunning) {
                        try {
                            context.startService(
                                Intent(context, ManualRpcService::class.java).apply {
                                    action = ManualRpcService.ACTION_RESTART_SERVICE
                                    putExtra(ManualRpcService.EXTRA_INSTANCE_ID, instance.id)
                                },
                            )
                        } catch (_: Throwable) {
                        }
                    }
                }
            },
            tooltipText = tooltipText,
            featureDocsLink = spec.docsLink,
            onDelete = {
                scope.launch {
                    val targetRpcType = spec.rpcType
                    if (targetRpcType != null && instance.id in latestActiveInstances) {
                        rpcManager.stopInstance(instance.id, targetRpcType)
                    }
                    latestOnDeleteInstance(instance.id)
                }
            },
        )
    }
}