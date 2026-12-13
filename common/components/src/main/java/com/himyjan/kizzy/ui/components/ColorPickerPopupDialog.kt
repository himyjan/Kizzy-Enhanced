/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ColorPickerPopupDialog.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.preference.WideColor
import com.himyjan.kizzy.resources.R

/**
 * A popup color picker built around an interactive HSV color [ColorWheelPie].
 *
 * Every interaction (tap/drag on the wheel, brightness slider, preset swatch, or pasted
 * color string) updates [color] live and invokes [onColorChanged], so callers can
 * auto-save immediately to the active Primary / Secondary / Tertiary slot — there is no
 * separate "Save" step. Pressing Apply/Cancel simply closes the dialog.
 *
 * @param show whether the dialog is visible.
 * @param onDismissRequest called when the user dismisses the dialog.
 * @param initialColor the current color of the active slot (used to position the thumb).
 * @param onColorChanged invoked immediately whenever the user picks a new color.
 */
@Composable
fun ColorPickerPopupDialog(
    show: Boolean,
    onDismissRequest: () -> Unit,
    initialColor: Color,
    onColorChanged: (Color) -> Unit,
) {
    val clipboardManager = LocalClipboardManager.current
    val swatches = remember {
        listOf(
            Color(0xFF6750A4),
            Color(0xFF006874),
            Color(0xFF984061),
            Color(0xFF2B6C3B),
            Color(0xFF885200),
            Color(0xFF1E5EB3),
            Color(0xFFBF1527),
            Color(0xFF5865F2),
            Color(0xFFFFFFFF),
            Color(0xFF000000),
        )
    }

    // Local working color, seeded from the active slot's current color. Reset whenever
    // the dialog reopens for a (possibly different) slot.
    var color by remember(initialColor) { mutableStateOf(initialColor) }
    LaunchedEffect(initialColor) {
        color = initialColor
    }

    fun pick(newColor: Color) {
        color = newColor
        onColorChanged(newColor)
    }

    if (show) {
        FrostedAlertDialog(
            onDismissRequest = onDismissRequest,
            confirmButton = {
                TextButton(onClick = onDismissRequest) {
                    Text(text = stringResource(R.string.color_picker_apply))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissRequest) {
                    Text(text = stringResource(R.string.color_picker_cancel))
                }
            },
            title = { Text(text = stringResource(R.string.color_picker_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // --- Interactive hue + saturation pie + brightness slider ---
                    ColorWheelPie(
                        selectedColor = color,
                        onColorChanged = ::pick,
                        wheelSize = 220.dp,
                    )

                    // --- Preset swatches ---
                    Text(
                        text = stringResource(R.string.color_picker_swatches),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        swatches.forEach { swatch ->
                            val isSelected = swatch.toArgb() == color.toArgb()
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(swatch)
                                    .border(
                                        width = if (isSelected) 3.dp else 1.dp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        shape = CircleShape,
                                    )
                                    .clickable { pick(swatch) },
                            )
                        }
                    }

                    // --- Paste Display P3 / Extended sRGB / BT.2020 HLG / sRGB / CMYK / Pantone ---
                    PasteColorInputSection(
                        onColorParsedAndAutoSave = { parsedColor, _ ->
                            // Keep the parsed wide color lossless; HSV math in the wheel
                            // converts to sRGB before touching 8-bit channels.
                            pick(parsedColor)
                        },
                        currentColor = WideColor.from(color),
                        onCopySerialized = {
                            clipboardManager.setText(AnnotatedString(WideColor.from(color).serialize()))
                        },
                    )
                }
            },
        )
    }
}
