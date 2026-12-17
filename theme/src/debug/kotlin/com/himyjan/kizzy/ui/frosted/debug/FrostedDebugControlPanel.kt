/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedDebugControlPanel.kt is part of Kizzy (debug-only)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.debug

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.ui.frosted.FrostedSurface
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassEnabled
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Live slider panel rendered inside a [FrostedSurface] so you can watch the glass change
 * while dragging its own blur/alpha/border. Debug-only: this source set is excluded from
 * release builds.
 */
@Composable
fun FrostedDebugControlPanel(
    state: FrostedDebugState,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    val frostedEnabled = LocalFrostedGlassEnabled.current
    val baseSpec = LocalFrostedGlassSpec.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current

    FrostedSurface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(baseSpec.cornerRadius),
        blurRadiusPx = state.blurRadiusPx,
        surfaceAlpha = state.surfaceAlpha,
        borderAlpha = state.borderAlpha,
        enabled = frostedEnabled,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (frostedEnabled) "Frosted Glass Tuner" else "Frosted Glass Tuner (Disabled)",
                    style = MaterialTheme.typography.titleMedium,
                )
                Row {
                    TextButton(onClick = { state.reset() }) { Text("Reset") }
                    TextButton(onClick = { clipboardManager.setText(AnnotatedString(state.toKotlinSnippet())) }) {
                        Text("Copy")
                    }
                    if (onDismiss != null) {
                        TextButton(onClick = onDismiss) { Text("Hide") }
                    }
                }
            }
            DebugSliderRow(
                label = "blurRadiusPx",
                value = state.blurRadiusPx,
                valueRange = 0f..64f,
                formattedValue = "${state.blurRadiusPx.roundToInt()}f",
                onValueChange = { state.blurRadiusPx = it },
            )
            DebugSliderRow(
                label = "surfaceAlpha",
                value = state.surfaceAlpha,
                valueRange = 0.10f..0.90f,
                formattedValue = String.format(Locale.US, "%.2ff", state.surfaceAlpha),
                onValueChange = { state.surfaceAlpha = it },
            )
            DebugSliderRow(
                label = "borderAlpha",
                value = state.borderAlpha,
                valueRange = 0.00f..0.40f,
                formattedValue = String.format(Locale.US, "%.2ff", state.borderAlpha),
                onValueChange = { state.borderAlpha = it },
            )
            Text(
                text = state.toKotlinSnippet(),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DebugSliderRow(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    formattedValue: String,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(text = label, style = MaterialTheme.typography.labelLarge)
            Text(
                text = formattedValue,
                style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
            )
        }
        @OptIn(ExperimentalMaterial3Api::class)
        val dbgSlider = rememberSliderState(value, 0, valueRange)
        androidx.compose.runtime.LaunchedEffect(value, valueRange) { dbgSlider.value = value }
        @OptIn(ExperimentalMaterial3Api::class)
        Slider(state = dbgSlider, onValueChange = { dbgSlider.value = it; onValueChange(it) })
    }
}
