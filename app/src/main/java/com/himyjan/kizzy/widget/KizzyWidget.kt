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
import androidx.glance.LocalContext
import androidx.glance.LocalSize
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
import androidx.compose.ui.res.stringResource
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
            val isRunning = activeInstances.isNotEmpty()
            val activeModeLabel = activeInstances.firstOrNull() ?: ""

            GlanceTheme {
                KizzyWidgetContent(
                    isRunning = isRunning,
                    activeModeLabel = activeModeLabel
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
    isRunning: Boolean,
    activeModeLabel: String
) {
    val context = LocalContext.current
    val size = LocalSize.current
    val isExpanded = size.width >= 200.dp && size.height >= 90.dp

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
                    text = "Kizzy RPC",
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurface,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                )
                Text(
                    text = if (isRunning) stringResource(R.string.widget_active, activeModeLabel) else stringResource(R.string.widget_stopped),
                    style = TextStyle(
                        color = if (isRunning) GlanceTheme.colors.primary else GlanceTheme.colors.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                )
            }

            FilledButton(
                text = if (isRunning) stringResource(R.string.widget_stop) else stringResource(R.string.widget_start),
                onClick = actionRunCallback<ToggleRpcAction>()
            )
        }

        // Expanded View: Quick Preset Pills (earns home screen space over Quick Settings Tile)
        if (isExpanded) {
            Spacer(modifier = GlanceModifier.height(10.dp))
            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                OutlineButton(
                    text = stringResource(R.string.widget_media),
                    contentColor = GlanceTheme.colors.primary,
                    modifier = GlanceModifier.defaultWeight(),
                    onClick = actionRunCallback<SwitchPresetAction>(
                        actionParametersOf(RpcModeKey to "MEDIA")
                    )
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                OutlineButton(
                    text = stringResource(R.string.widget_apps),
                    contentColor = GlanceTheme.colors.primary,
                    modifier = GlanceModifier.defaultWeight(),
                    onClick = actionRunCallback<SwitchPresetAction>(
                        actionParametersOf(RpcModeKey to "APP_DETECTION")
                    )
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                OutlineButton(
                    text = stringResource(R.string.widget_custom),
                    contentColor = GlanceTheme.colors.primary,
                    modifier = GlanceModifier.defaultWeight(),
                    onClick = actionRunCallback<SwitchPresetAction>(
                        actionParametersOf(RpcModeKey to "CUSTOM")
                    )
                )
            }
        }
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
