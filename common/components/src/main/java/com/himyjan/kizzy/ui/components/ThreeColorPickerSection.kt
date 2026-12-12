package com.himyjan.kizzy.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.preference.AppSettingsStateFlow
import com.himyjan.kizzy.preference.modifyCustomThreeColors
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.theme.ParsedColorResult
import com.himyjan.kizzy.ui.theme.parseColorInput

private enum class ColorSlot(val labelRes: Int) {
    PRIMARY(R.string.color_primary),
    SECONDARY(R.string.color_secondary),
    TERTIARY(R.string.color_tertiary),
}

/**
 * Picks the three Material 3 role colors independently. Every swatch/slider/switch
 * change auto-saves through ThemePrefs — there is no separate Save action.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ThreeColorPickerSection(modifier: Modifier = Modifier) {
    val settings by AppSettingsStateFlow.collectAsState()
    var activeSlot by remember { mutableIntStateOf(0) }
    var showColorPickerDialog by remember { mutableStateOf(false) }
    val selectedSlot = ColorSlot.entries[activeSlot]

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
        )
    }

    val activeColorInt = when (selectedSlot) {
        ColorSlot.PRIMARY -> settings.customPrimaryColor
        ColorSlot.SECONDARY -> settings.customSecondaryColor
        ColorSlot.TERTIARY -> settings.customTertiaryColor
    }
    val hsv = remember(activeColorInt) {
        FloatArray(3).also { android.graphics.Color.colorToHSV(activeColorInt, it) }
    }

    fun updateActiveSlotColor(newColor: Color) {
        val argb = newColor.toArgb()
        when (selectedSlot) {
            ColorSlot.PRIMARY -> modifyCustomThreeColors(primaryArgb = argb)
            ColorSlot.SECONDARY -> modifyCustomThreeColors(secondaryArgb = argb)
            ColorSlot.TERTIARY -> modifyCustomThreeColors(tertiaryArgb = argb)
        }
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.custom_three_colors),
                    style = MaterialTheme.typography.titleMedium,
                )
                Switch(
                    checked = settings.useCustomThreeColors,
                    onCheckedChange = { enabled -> modifyCustomThreeColors(enabled = enabled) },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ColorSlot.entries.forEachIndexed { index, slot ->
                    val slotColor = when (slot) {
                        ColorSlot.PRIMARY -> Color(settings.customPrimaryColor)
                        ColorSlot.SECONDARY -> Color(settings.customSecondaryColor)
                        ColorSlot.TERTIARY -> Color(settings.customTertiaryColor)
                    }
                    FilterChip(
                        selected = activeSlot == index,
                        onClick = { activeSlot = index },
                        label = { Text(stringResource(slot.labelRes)) },
                        leadingIcon = {
                            Box(
                                modifier = Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(slotColor),
                            )
                        },
                    )
                }
            }

            OutlinedButton(
                onClick = { showColorPickerDialog = true }
            ) {
                Text(text = stringResource(R.string.color_picker_open_wheel))
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                swatches.forEach { swatch ->
                    val isSelected = swatch.toArgb() == activeColorInt
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(swatch)
                            .border(
                                width = if (isSelected) 3.dp else 1.dp,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                                shape = CircleShape,
                            )
                            .clickable { updateActiveSlotColor(swatch) },
                    )
                }
            }

            Text(
                text = "${stringResource(selectedSlot.labelRes)} Hue (${hsv[0].toInt()}°)",
                style = MaterialTheme.typography.labelLarge,
            )
            Slider(
                value = hsv[0],
                onValueChange = { newHue ->
                    val sat = hsv[1].coerceIn(0.25f, 0.95f)
                    val value = hsv[2].coerceIn(0.25f, 0.95f)
                    updateActiveSlotColor(Color.hsv(newHue, sat, value))
                },
                valueRange = 0f..360f,
            )

            Text(
                text = "${stringResource(selectedSlot.labelRes)} Saturation (${(hsv[1] * 100).toInt()}%)",
                style = MaterialTheme.typography.labelLarge,
            )
            Slider(
                value = hsv[1].coerceIn(0.25f, 0.95f),
                onValueChange = { newSat ->
                    val value = hsv[2].coerceIn(0.25f, 0.95f)
                    updateActiveSlotColor(Color.hsv(hsv[0], newSat, value))
                },
                valueRange = 0.25f..0.95f,
            )

            PasteColorInputSection(
                onColorParsedAndAutoSave = { color, _ ->
                    updateActiveSlotColor(color)
                },
            )

            ColorPickerPopupDialog(
                show = showColorPickerDialog,
                onDismissRequest = { showColorPickerDialog = false },
                initialColor = Color(activeColorInt),
                onColorChanged = ::updateActiveSlotColor,
            )
        }
    }
}

/**
 * Lets the user type or paste an sRGB, CMYK, or Pantone color string. Every valid
 * paste is immediately applied to the active color slot via [onColorParsedAndAutoSave]
 * (which auto-saves to Prefs and AppSettingsStateFlow) and shown with a status hint.
 *
 * On Android 13+ the Paste button reads [LocalClipboardManager] without showing a
 * duplicate system toast; malformed/empty input is validated cleanly and never crashes.
 */
@Composable
fun PasteColorInputSection(
    onColorParsedAndAutoSave: (Color, ParsedColorResult) -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboardManager = LocalClipboardManager.current
    var text by remember { mutableStateOf<String>("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf<Boolean>(false) }

    fun applyText(raw: String) {
        text = raw
        if (raw.isBlank()) {
            statusMessage = null
            isError = false
            return
        }
        val parsed = parseColorInput(raw)
        if (parsed != null) {
            isError = false
            statusMessage = parsed.note?.let { "${parsed.formatLabel} • $it" }
                ?: "Applied ${parsed.formatLabel} (auto-saved)"
            onColorParsedAndAutoSave(parsed.color, parsed)
        } else {
            isError = true
            statusMessage = "Unsupported format. Try #RRGGBB, rgb(...), cmyk(C,M,Y,K), or PANTONE 185 C"
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { applyText(it) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                isError = isError,
                label = { Text(stringResource(R.string.paste_color_input_label)) },
                placeholder = { Text(stringResource(R.string.paste_color_input_hint)) },
            )
            OutlinedButton(
                onClick = {
                    val clip = clipboardManager.getText()?.text.orEmpty()
                    applyText(clip)
                },
            ) {
                Text(stringResource(R.string.paste))
            }
        }

        statusMessage?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}
