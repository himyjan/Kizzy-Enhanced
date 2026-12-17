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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.rememberSliderState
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
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.preference.AppSettingsStateFlow
import com.himyjan.kizzy.preference.WideColor
import com.himyjan.kizzy.preference.modifyCustomThreeColors
import com.himyjan.kizzy.preference.modifyCustomThreeWideColors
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
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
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

    // Lossless active color. Prefer the wide-gamut value so a P3 / Extended-sRGB / HLG
    // pick survives in the picker; fall back to the Int ARGB for legacy values.
    val activeWide = when (selectedSlot) {
        ColorSlot.PRIMARY -> settings.customPrimaryWide
        ColorSlot.SECONDARY -> settings.customSecondaryWide
        ColorSlot.TERTIARY -> settings.customTertiaryWide
    } ?: WideColor.fromArgb(
        when (selectedSlot) {
            ColorSlot.PRIMARY -> settings.customPrimaryColor
            ColorSlot.SECONDARY -> settings.customSecondaryColor
            ColorSlot.TERTIARY -> settings.customTertiaryColor
        }
    )
    val activeColor = activeWide.toComposeColor()

    // HSV math needs 8-bit sRGB channels; convert wide-gamut colors into sRGB first so
    // out-of-gamut P3/HLG channels never feed colorToHSV incorrectly.
    val hsv = remember(activeWide) {
        FloatArray(3).also {
            android.graphics.Color.colorToHSV(activeColor.convert(ColorSpaces.Srgb).toArgb(), it)
        }
    }

    fun updateActiveSlotColor(newColor: Color) {
        val wide = WideColor.from(newColor)
        when (selectedSlot) {
            ColorSlot.PRIMARY -> modifyCustomThreeWideColors(primary = wide)
            ColorSlot.SECONDARY -> modifyCustomThreeWideColors(secondary = wide)
            ColorSlot.TERTIARY -> modifyCustomThreeWideColors(tertiary = wide)
        }
    }

    fun updateActiveSlotWide(wide: WideColor) {
        when (selectedSlot) {
            ColorSlot.PRIMARY -> modifyCustomThreeWideColors(primary = wide)
            ColorSlot.SECONDARY -> modifyCustomThreeWideColors(secondary = wide)
            ColorSlot.TERTIARY -> modifyCustomThreeWideColors(tertiary = wide)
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
                    val slotWide = when (slot) {
                        ColorSlot.PRIMARY -> settings.customPrimaryWide
                        ColorSlot.SECONDARY -> settings.customSecondaryWide
                        ColorSlot.TERTIARY -> settings.customTertiaryWide
                    }
                    val slotColor = slotWide?.toComposeColor() ?: Color(
                        when (slot) {
                            ColorSlot.PRIMARY -> settings.customPrimaryColor
                            ColorSlot.SECONDARY -> settings.customSecondaryColor
                            ColorSlot.TERTIARY -> settings.customTertiaryColor
                        }
                    )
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
                    val isSelected = swatch.toArgb() == activeWide.toArgb()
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
                text = "${stringResource(selectedSlot.labelRes)} ${stringResource(R.string.color_hue)} (${hsv[0].toInt()}°)",
                style = MaterialTheme.typography.labelLarge,
            )
            @OptIn(ExperimentalMaterial3Api::class)
            val hueSlider = rememberSliderState(hsv[0], 0, 0f..360f)
            androidx.compose.runtime.LaunchedEffect(hsv[0]) { hueSlider.value = hsv[0] }
            @OptIn(ExperimentalMaterial3Api::class)
            Slider(
                state = hueSlider,
                onValueChange = { newHue ->
                    hueSlider.value = newHue
                    val sat = hsv[1].coerceIn(0.25f, 0.95f)
                    val value = hsv[2].coerceIn(0.25f, 0.95f)
                    updateActiveSlotColor(Color.hsv(newHue, sat, value).convert(activeWide.space.composeColorSpace).copy(alpha = activeWide.alpha))
                },
            )

            Text(
                text = "${stringResource(selectedSlot.labelRes)} ${stringResource(R.string.color_saturation)} (${(hsv[1] * 100).toInt()}%)",
                style = MaterialTheme.typography.labelLarge,
            )
            @OptIn(ExperimentalMaterial3Api::class)
            val clampedSat = hsv[1].coerceIn(0.25f, 0.95f)
            @OptIn(ExperimentalMaterial3Api::class)
            val satSlider = rememberSliderState(clampedSat, 0, 0.25f..0.95f)
            androidx.compose.runtime.LaunchedEffect(clampedSat) { satSlider.value = clampedSat }
            @OptIn(ExperimentalMaterial3Api::class)
            Slider(
                state = satSlider,
                onValueChange = { newSat ->
                    satSlider.value = newSat
                    val value = hsv[2].coerceIn(0.25f, 0.95f)
                    updateActiveSlotColor(Color.hsv(hsv[0], newSat, value).convert(activeWide.space.composeColorSpace).copy(alpha = activeWide.alpha))
                },
            )

            PasteColorInputSection(
                onColorParsedAndAutoSave = { _, parsed ->
                    // Persist the lossless wide color (space + channels), not toArgb(),
                    // so a P3/Extended-sRGB/HLG paste renders in-gamut immediately.
                    updateActiveSlotWide(parsed.wide)
                },
                currentColor = activeWide,
                onCopySerialized = { clipboardManager.setText(AnnotatedString(activeWide.serialize())) },
            )

            ColorPickerPopupDialog(
                show = showColorPickerDialog,
                onDismissRequest = { showColorPickerDialog = false },
                initialColor = activeColor,
                // Commit only when Apply is clicked so Cancel or dismissal discards draft edits.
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
    currentColor: WideColor? = null,
    onCopySerialized: (() -> Unit)? = null,
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    @Suppress("DEPRECATION")
    var text by remember { mutableStateOf<String>("") }
    var parsedResult by remember { mutableStateOf<ParsedColorResult?>(null) }
    var isError by remember { mutableStateOf<Boolean>(false) }

    fun applyText(raw: String) {
        text = raw
        if (raw.isBlank()) {
            parsedResult = null
            isError = false
            return
        }
        val parsed = parseColorInput(raw)
        if (parsed != null) {
            isError = false
            parsedResult = parsed
            onColorParsedAndAutoSave(parsed.color, parsed)
        } else {
            isError = true
            parsedResult = null
        }
    }

    // Build status in composable context so stringResource is legal.
    val statusMessage: String? = if (isError) {
        stringResource(R.string.color_unsupported_format)
    } else parsedResult?.let { parsed ->
        val gamutNote = if (parsed.outOfGamutForSrgb) {
            " · ${stringResource(R.string.color_out_of_gamut_notice)}"
        } else ""
        "${parsed.formatLabel} · ${parsed.colorSpaceLabel}$gamutNote" +
            (parsed.note?.let { " · $it" } ?: "")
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
            @Suppress("DEPRECATION")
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
            if (onCopySerialized != null) {
                OutlinedButton(onClick = onCopySerialized) {
                    Text(stringResource(R.string.color_copy_value))
                }
            }
        }

        // Active color space + clamping notice (best practice for wide-gamut pickers).
        currentColor?.let { wide ->
            Text(
                text = stringResource(R.string.color_active_space) +
                    if (wide.isOutOfSrgbGamut) " · ${stringResource(R.string.color_out_of_gamut_notice)}" else "",
                style = MaterialTheme.typography.bodySmall,
                color = if (wide.isOutOfSrgbGamut) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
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
