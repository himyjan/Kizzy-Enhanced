package com.himyjan.kizzy.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.components.FilledButton
import androidx.glance.appwidget.components.OutlineButton
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import com.himyjan.kizzy.resources.R

// Parameter key for switching specific RPC modes from the widget.
val RpcModeKey = ActionParameters.Key<String>("rpc_mode")

/**
 * Home screen widget built with Jetpack Glance 1.2.0+.
 *
 * Design principles (Android 14–18 best practices):
 * - Zero background polling: updatePeriodMillis="0" in widget metadata; updates are pushed
 *   reactively from RpcManager whenever RPC state changes.
 * - Event-driven: [provideGlance] collects [RpcManager.activeInstances] via collectAsState(),
 *   so the widget recomposes on every state change without polling.
 * - [ActionCallback] retained for cross-process foreground-service toggling
 *   (Android 14–18 AppWidget FGS exemption).
 * - Material You theming via GlanceTheme with dynamic colors.
 * - Adaptive SizeMode.Responsive: compact (2×1) and expanded (4×2) layouts.
 */
class KizzyWidget : GlanceAppWidget() {

    override val sizeMode = SizeMode.Responsive(
        setOf(
            DpSize(110.dp, 48.dp),  // Compact 2×1: Status + Quick Toggle
            DpSize(220.dp, 100.dp)  // Expanded 4×2: Status + Multi-Preset Switcher
        )
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            // Observe live RpcManager state — no polling, recomposes on state change.
            val rpcManager = RpcManager.getInstance(context)
            val activeInstances by rpcManager.activeInstances.collectAsState()
            val activeRpcTypes by rpcManager.activeRpc.collectAsState()
            val isRunning = activeInstances.isNotEmpty()
            // Show ALL active RPC instances, not just the first one.
            val activeModeLabel = activeInstances.joinToString(", ")

            GlanceTheme {
                KizzyWidgetContent(
                    context = context,
                    isRunning = isRunning,
                    activeModeLabel = activeModeLabel,
                    activeRpcTypes = activeRpcTypes,
                )
            }
        }
    }
}

/**
 * Widget content composable. Renders differently based on available widget size.
 */
@Composable
private fun KizzyWidgetContent(
    context: Context,
    isRunning: Boolean,
    activeModeLabel: String,
    activeRpcTypes: Set<RpcManager.RpcType>,
) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(GlanceTheme.colors.widgetBackground)
            .cornerRadius(20.dp)
            .padding(12.dp)
            .clickable(actionStartActivity<com.himyjan.kizzy.MainActivity>()),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Header Row: Status + Global Power Toggle
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = "Kizzy Enhanced RPC",
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurface,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                )
                Text(
                    text = if (isRunning) context.getString(R.string.widget_active, activeModeLabel) else context.getString(R.string.widget_stopped),
                    style = TextStyle(
                        color = if (isRunning) GlanceTheme.colors.primary else GlanceTheme.colors.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                )
            }

            FilledButton(
                text = if (isRunning) context.getString(R.string.widget_stop) else context.getString(R.string.widget_start),
                onClick = actionRunCallback<ToggleRpcAction>()
            )
        }

        // Quick Preset Pills (Media / Apps / Custom) — each independently toggleable
        Spacer(modifier = GlanceModifier.height(10.dp))
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val isMediaOn = RpcManager.RpcType.MediaRpc in activeRpcTypes
            val isAppsOn = RpcManager.RpcType.AppDetectionRpc in activeRpcTypes
            val isCustomOn = RpcManager.RpcType.CustomRpc in activeRpcTypes

            PresetPill(
                context = context,
                label = context.getString(R.string.widget_media),
                type = RpcManager.RpcType.MediaRpc,
                isOn = isMediaOn,
                key = "MEDIA",
            )
            Spacer(modifier = GlanceModifier.width(6.dp))
            PresetPill(
                context = context,
                label = context.getString(R.string.widget_apps),
                type = RpcManager.RpcType.AppDetectionRpc,
                isOn = isAppsOn,
                key = "APP_DETECTION",
            )
            Spacer(modifier = GlanceModifier.width(6.dp))
            PresetPill(
                context = context,
                label = context.getString(R.string.widget_custom),
                type = RpcManager.RpcType.CustomRpc,
                isOn = isCustomOn,
                key = "CUSTOM",
            )
        }
    }
}

/**
 * A single preset pill that toggles its RPC type on/off independently.
 * Shows FilledButton when active, OutlineButton when inactive.
 */
@Composable
private fun PresetPill(
    context: Context,
    label: String,
    type: RpcManager.RpcType,
    isOn: Boolean,
    key: String,
) {
    if (isOn) {
        FilledButton(
            text = label,
            modifier = GlanceModifier.fillMaxWidth(),
            onClick = actionRunCallback<TogglePresetAction>(
                actionParametersOf(RpcModeKey to key)
            )
        )
    } else {
        OutlineButton(
            text = label,
            contentColor = GlanceTheme.colors.primary,
            modifier = GlanceModifier.fillMaxWidth(),
            onClick = actionRunCallback<TogglePresetAction>(
                actionParametersOf(RpcModeKey to key)
            )
        )
    }
}

/**
 * Safely toggles RPC service from widget BroadcastReceiver context.
 *
 * Android 14–18 foreground-service exemption: starting a foreground service directly from an
 * explicit user widget tap is permitted. [ToggleRpcAction] calls stopAllRpcServices() or
 * switchToInstance() immediately, satisfying the system timeout requirement.
 */
class ToggleRpcAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        val rpcManager = RpcManager.getInstance(context)
        if (rpcManager.activeInstances.value.isNotEmpty()) {
            rpcManager.stopAllRpcServices()
        } else {
            // Resume Media RPC as default when nothing is running.
            rpcManager.switchToInstance(
                instanceId = RPC_INSTANCE_MEDIA,
                rpcType = RpcType.MediaRpc,
            )
        }
        // Push update so widget reflects new state immediately.
        KizzyWidget().update(context, glanceId)
    }
}

/**
 * Switches to a specific RPC preset from the widget (Media / Apps / Custom).
 */
class SwitchPresetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        val rpcManager = RpcManager.getInstance(context)
        val mode = parameters[RpcModeKey] ?: return

        val (instanceId, rpcType) = when (mode) {
            "MEDIA" -> RPC_INSTANCE_MEDIA to RpcType.MediaRpc
            "APP_DETECTION" -> "app_detection_rpc" to RpcType.AppDetectionRpc
            "CUSTOM" -> RPC_INSTANCE_CUSTOM to RpcType.CustomRpc
            else -> return
        }

        rpcManager.switchToInstance(
            instanceId = instanceId,
            rpcType = rpcType,
        )
        KizzyWidget().update(context, glanceId)
    }
}

/**
 * Toggles a specific RPC type on/off independently from the widget preset pills.
 * If the type is already active, stops all instances of that type.
 * If inactive, switches to the default instance for that type.
 */
class TogglePresetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        val rpcManager = RpcManager.getInstance(context)
        val mode = parameters[RpcModeKey] ?: return

        val rpcType = when (mode) {
            "MEDIA" -> RpcType.MediaRpc
            "APP_DETECTION" -> RpcType.AppDetectionRpc
            "CUSTOM" -> RpcType.CustomRpc
            else -> return
        }

        if (rpcManager.activeRpc.value.contains(rpcType)) {
            // Already active: stop all instances of this type independently.
            rpcManager.stopAllInstancesOfType(rpcType)
        } else {
            // Inactive: switch to the default instance for this type.
            val instanceId = when (rpcType) {
                RpcType.MediaRpc -> RPC_INSTANCE_MEDIA
                RpcType.AppDetectionRpc -> "app_detection_rpc"
                RpcType.CustomRpc -> RPC_INSTANCE_CUSTOM
                else -> return
            }
            rpcManager.switchToInstance(
                instanceId = instanceId,
                rpcType = rpcType,
            )
        }
        // Push update so widget reflects new state immediately.
        KizzyWidget().update(context, glanceId)
    }
}
