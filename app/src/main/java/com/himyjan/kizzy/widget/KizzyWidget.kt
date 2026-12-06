package com.himyjan.kizzy.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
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
import com.himyjan.kizzy.MainActivity
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import com.himyjan.kizzy.resources.R
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Action parameter key identifying which RPC preset mode a widget button targets.
val RpcModeKey = ActionParameters.Key<String>("rpc_mode")

// Instance identifier for app-detection RPC when no dedicated constant is defined.
private const val RPC_INSTANCE_APP_DETECTION = "app_detection_rpc"

// Supported preset action keys passed via [RpcModeKey].
private const val PRESET_KEY_MEDIA = "MEDIA"
private const val PRESET_KEY_APP_DETECTION = "APP_DETECTION"
private const val PRESET_KEY_CUSTOM = "CUSTOM"

// Max pixel dimension for small widget icons to keep RemoteViews memory footprint low.
private const val WIDGET_ICON_MAX_PX = 128

/**
 * Resolves a preset key to its corresponding [RpcType] and default instance ID.
 * Returns null if the key is unrecognized so callers can safely no-op.
 */
private fun resolveRpcPreset(mode: String?): Pair<RpcType, String>? = when (mode) {
    PRESET_KEY_MEDIA -> RpcType.MediaRpc to RPC_INSTANCE_MEDIA
    PRESET_KEY_APP_DETECTION -> RpcType.AppDetectionRpc to RPC_INSTANCE_APP_DETECTION
    PRESET_KEY_CUSTOM -> RpcType.CustomRpc to RPC_INSTANCE_CUSTOM
    else -> null
}

/**
 * Home screen widget built with Jetpack Glance.
 *
 * Architecture & Android 14–18 best practices:
 * - Zero background polling: relies on reactive StateFlow collection inside [provideGlance]
 *   and explicit `update()` calls after user actions.
 * - Foreground service compliance: user-initiated [ActionCallback] triggers start/stop RPC
 *   immediately in response to an explicit widget interaction.
 * - Adaptive sizing: supports compact (2x1) and expanded (4x2) responsive breakpoints.
 */
class KizzyWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(
            DpSize(110.dp, 48.dp),  // Compact 2x1: status + global toggle
            DpSize(220.dp, 100.dp)  // Expanded 4x2: status + independent preset toggles
        )
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            // Collect live RPC state reactively from RpcManager without polling.
            val rpcManager = RpcManager.getInstance(context)
            val activeInstances by rpcManager.activeInstances.collectAsState()
            val activeRpcTypes by rpcManager.activeRpc.collectAsState()
            val presenceConfigs by rpcManager.presenceConfigs.collectAsState()

            val isRunning = activeInstances.isNotEmpty()
            // Join all active instances so multi-RPC states remain visible.
            val activeModeLabel = activeInstances.joinToString(separator = ", ")

            // Resolve the active Media RPC channel/profile icon URL when present.
            val mediaConfig = presenceConfigs.values.firstOrNull { it.type == RpcType.MediaRpc.name }
            val channelIconUrl = mediaConfig?.smallImage?.takeIf { it.isNotBlank() }
                ?: mediaConfig?.smallUrl?.takeIf { it.isNotBlank() }

            var channelBitmap by remember(channelIconUrl) { mutableStateOf<Bitmap?>(null) }

            // Decode remote or local URI icon on IO so Glance ImageProvider(bitmap) receives a valid Bitmap.
            LaunchedEffect(channelIconUrl) {
                val url = channelIconUrl?.trim()?.takeIf { it.isNotEmpty() }
                channelBitmap = if (url != null) {
                    loadWidgetIconBitmap(context = context, rawLocation = url)
                } else {
                    null
                }
            }

            GlanceTheme {
                KizzyWidgetContent(
                    context = context,
                    isRunning = isRunning,
                    activeModeLabel = activeModeLabel,
                    activeRpcTypes = activeRpcTypes,
                    channelBitmap = channelBitmap,
                )
            }
        }
    }
}

/**
 * Decodes a local URI (`content`, `file`, `android.resource`) or remote `http`/`https` image
 * into a size-capped [Bitmap] suitable for Glance [ImageProvider].
 */
private suspend fun loadWidgetIconBitmap(
    context: Context,
    rawLocation: String,
    maxSidePx: Int = WIDGET_ICON_MAX_PX,
): Bitmap? = withContext(Dispatchers.IO) {
    try {
        val uri = rawLocation.toUri()
        val bytes: ByteArray? = when (uri.scheme?.lowercase()) {
            "content", "file", "android.resource" ->
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }

            "http", "https" -> {
                val connection = (URL(rawLocation).openConnection() as? HttpURLConnection)?.apply {
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                connection?.use { conn ->
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.use { it.readBytes() }
                    } else {
                        null
                    }
                }
            }

            else -> null
        }

        if (bytes == null || bytes.isEmpty()) return@withContext null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxSidePx || bounds.outHeight / sampleSize > maxSidePx) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

private inline fun <T> HttpURLConnection.use(block: (HttpURLConnection) -> T): T {
    return try {
        block(this)
    } finally {
        disconnect()
    }
}

/**
 * Main Glance layout for [KizzyWidget], displaying RPC status, a global start/stop button,
 * and independent preset toggles for Media, App Detection, and Custom RPC.
 */
@Composable
private fun KizzyWidgetContent(
    context: Context,
    isRunning: Boolean,
    activeModeLabel: String,
    activeRpcTypes: Set<RpcType>,
    channelBitmap: Bitmap? = null,
) {
    // Build the status line safely so String.format never receives mismatched arguments
    // or leaves dangling separators when activeModeLabel is blank.
    val statusText = if (isRunning) {
        if (activeModeLabel.isNotBlank()) {
            context.getString(R.string.widget_active, activeModeLabel)
        } else {
            context.getString(R.string.widget_active, context.getString(R.string.widget_media))
        }
    } else {
        context.getString(R.string.widget_stopped)
    }

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(GlanceTheme.colors.widgetBackground)
            .cornerRadius(20.dp)
            .padding(12.dp)
            .clickable(actionStartActivity<MainActivity>()),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Top row: channel icon, app title, current status, and global toggle button.
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Render decoded channel avatar bitmap via Glance Image(provider = ImageProvider(bitmap)).
            if (channelBitmap != null) {
                Image(
                    provider = ImageProvider(channelBitmap),
                    contentDescription = "Channel icon",
                    modifier = GlanceModifier
                        .width(24.dp)
                        .height(24.dp)
                        .cornerRadius(12.dp),
                )
                Spacer(modifier = GlanceModifier.width(8.dp))
            }

            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = "Kizzy Enhanced RPC",
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurface,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                )
                Spacer(modifier = GlanceModifier.height(2.dp))
                Text(
                    text = statusText,
                    maxLines = 1,
                    style = TextStyle(
                        color = if (isRunning) {
                            GlanceTheme.colors.primary
                        } else {
                            GlanceTheme.colors.onSurfaceVariant
                        },
                        fontSize = 12.sp
                    )
                )
            }

            Spacer(modifier = GlanceModifier.width(8.dp))

            FilledButton(
                text = if (isRunning) {
                    context.getString(R.string.widget_stop)
                } else {
                    context.getString(R.string.widget_start)
                },
                onClick = actionRunCallback<ToggleRpcAction>()
            )
        }

        Spacer(modifier = GlanceModifier.height(10.dp))

        // Bottom row: independent preset pills distributed evenly with defaultWeight().
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PresetPill(
                label = context.getString(R.string.widget_media),
                isOn = RpcType.MediaRpc in activeRpcTypes,
                key = PRESET_KEY_MEDIA,
                modifier = GlanceModifier.defaultWeight()
            )
            Spacer(modifier = GlanceModifier.width(6.dp))
            PresetPill(
                label = context.getString(R.string.widget_apps),
                isOn = RpcType.AppDetectionRpc in activeRpcTypes,
                key = PRESET_KEY_APP_DETECTION,
                modifier = GlanceModifier.defaultWeight()
            )
            Spacer(modifier = GlanceModifier.width(6.dp))
            PresetPill(
                label = context.getString(R.string.widget_custom),
                isOn = RpcType.CustomRpc in activeRpcTypes,
                key = PRESET_KEY_CUSTOM,
                modifier = GlanceModifier.defaultWeight()
            )
        }
    }
}

/**
 * Toggleable preset button rendered as a [FilledButton] when active and an [OutlineButton]
 * when inactive.
 */
@Composable
private fun PresetPill(
    label: String,
    isOn: Boolean,
    key: String,
    modifier: GlanceModifier = GlanceModifier,
) {
    val action = actionRunCallback<TogglePresetAction>(
        actionParametersOf(RpcModeKey to key)
    )

    if (isOn) {
        FilledButton(
            text = label,
            modifier = modifier,
            onClick = action
        )
    } else {
        OutlineButton(
            text = label,
            contentColor = GlanceTheme.colors.primary,
            modifier = modifier,
            onClick = action
        )
    }
}

/**
 * Toggles all RPC services off when any instance is active, or starts the default
 * Media RPC instance when stopped, then immediately refreshes the widget glance state.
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
            rpcManager.switchToInstance(
                instanceId = RPC_INSTANCE_MEDIA,
                rpcType = RpcType.MediaRpc,
            )
        }
        KizzyWidget().update(context, glanceId)
    }
}

/**
 * Independently toggles a single [RpcType] preset on or off from a widget pill click.
 */
class TogglePresetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        val (rpcType, defaultInstanceId) = resolveRpcPreset(parameters[RpcModeKey]) ?: return
        val rpcManager = RpcManager.getInstance(context)

        if (rpcType in rpcManager.activeRpc.value) {
            // Stop all active instances of this type while leaving other RPC types running.
            rpcManager.stopAllInstancesOfType(rpcType)
        } else {
            // Start the default instance for this preset type.
            rpcManager.switchToInstance(
                instanceId = defaultInstanceId,
                rpcType = rpcType,
            )
        }

        // Push an immediate widget refresh so button and status states stay in sync.
        KizzyWidget().update(context, glanceId)
    }
}