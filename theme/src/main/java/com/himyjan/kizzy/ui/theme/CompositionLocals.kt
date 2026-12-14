/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * CompositionLocals.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

/**
 * source: https://github.com/JunkFood02/Seal
 */
package com.himyjan.kizzy.ui.theme

import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import android.graphics.Rect
import com.kyant.monet.LocalTonalPalettes
import com.kyant.monet.PaletteStyle
import com.kyant.monet.TonalPalettes.Companion.toTonalPalettes
import com.himyjan.kizzy.preference.AppSettingsStateFlow
import com.himyjan.kizzy.preference.DEFAULT_CUSTOM_PRIMARY_COLOR
import com.himyjan.kizzy.preference.DEFAULT_CUSTOM_SECONDARY_COLOR
import com.himyjan.kizzy.preference.DEFAULT_CUSTOM_TERTIARY_COLOR
import com.himyjan.kizzy.preference.DEFAULT_SEED_COLOR
import com.himyjan.kizzy.preference.DEFAULT_THEME_BACKGROUND_ALPHA
import com.himyjan.kizzy.preference.DarkThemePreference
import com.himyjan.kizzy.preference.ThemeStyle
import com.himyjan.kizzy.preference.palettesMap

val LocalDarkTheme = compositionLocalOf { DarkThemePreference() }
val LocalSeedColor = compositionLocalOf { DEFAULT_SEED_COLOR }
val LocalDynamicColorSwitch = compositionLocalOf { false }
/** True when frosted-glass surfaces are enabled app-wide (default on). */
val LocalFrostedGlassEnabled = compositionLocalOf { true }
val LocalWideGamutAccentsEnabled = compositionLocalOf { true }
/** Frosted-glass tint alpha (0.15f..0.90f), default 0.58f. */
val LocalFrostedGlassAlpha = compositionLocalOf { 0.58f }
val LocalThemeStyle = compositionLocalOf { ThemeStyle.KIZZY }
val LocalUseCustomThreeColors = compositionLocalOf { false }
val LocalCustomPrimaryColor = compositionLocalOf { DEFAULT_CUSTOM_PRIMARY_COLOR }
val LocalCustomSecondaryColor = compositionLocalOf { DEFAULT_CUSTOM_SECONDARY_COLOR }
val LocalCustomTertiaryColor = compositionLocalOf { DEFAULT_CUSTOM_TERTIARY_COLOR }
/** Lossless wide-gamut role colors; null means use the legacy sRGB Int above. */
val LocalCustomPrimaryWide = compositionLocalOf<com.himyjan.kizzy.preference.WideColor?> { null }
val LocalCustomSecondaryWide = compositionLocalOf<com.himyjan.kizzy.preference.WideColor?> { null }
val LocalCustomTertiaryWide = compositionLocalOf<com.himyjan.kizzy.preference.WideColor?> { null }
/** App-private path of the selected transparent background image, or null. */
val LocalThemeBackgroundPath = compositionLocalOf<String?> { null }
/** Opacity applied to the background image (0.05f..1f). */
val LocalThemeBackgroundAlpha = compositionLocalOf { DEFAULT_THEME_BACKGROUND_ALPHA }
/** True while a custom background image is selected — top bars must not cover it. */
val LocalHasThemeBackground = compositionLocalOf { false }
/** App-private path of a validated user-picked .ttf/.otf font, or null. */
val LocalCustomFontPath = compositionLocalOf<String?> { null }
val LocalWindowWidthState = staticCompositionLocalOf { WindowWidthSizeClass.Compact }

/**
 * Lightweight, immutable foldable posture state.
 *
 * All fields default to false/null so non-foldable devices and Compose Preview
 * render with zero cost. [hingeBoundsPx] is in screen pixels (android.graphics.Rect
 * coordinates) and should be converted to Dp via LocalDensity before use.
 */
data class FoldingUiState(
    val isBookPosture: Boolean = false,
    val isTabletopPosture: Boolean = false,
    val isSeparating: Boolean = false,
    val hingeBoundsPx: Rect? = null,
)

val LocalFoldingState = staticCompositionLocalOf { FoldingUiState() }
val LocalPaletteStyleIndex = compositionLocalOf { 0 }

@Composable
fun SettingsProvider(
    windowWidthSizeClass: WindowWidthSizeClass,
    foldingState: FoldingUiState = FoldingUiState(),
    content: @Composable () -> Unit,
) {
    val appSettingsState = AppSettingsStateFlow.collectAsState().value
    CompositionLocalProvider(
        LocalDarkTheme provides appSettingsState.darkTheme,
        LocalSeedColor provides appSettingsState.seedColor,
        LocalPaletteStyleIndex provides appSettingsState.paletteStyleIndex,
        LocalTonalPalettes provides Color(appSettingsState.seedColor).toTonalPalettes(
            palettesMap.getOrElse(appSettingsState.paletteStyleIndex) { PaletteStyle.TonalSpot }
        ),
        LocalWindowWidthState provides windowWidthSizeClass,
        LocalFoldingState provides foldingState,
        LocalDynamicColorSwitch provides appSettingsState.isDynamicColorEnabled,
        LocalFrostedGlassEnabled provides appSettingsState.isFrostedGlassEnabled,
        LocalWideGamutAccentsEnabled provides appSettingsState.isWideGamutAccentsEnabled,
        LocalFrostedGlassAlpha provides appSettingsState.frostedGlassAlpha,
        LocalThemeStyle provides appSettingsState.themeStyle,
        LocalUseCustomThreeColors provides appSettingsState.useCustomThreeColors,
        LocalCustomPrimaryColor provides appSettingsState.customPrimaryColor,
        LocalCustomSecondaryColor provides appSettingsState.customSecondaryColor,
        LocalCustomTertiaryColor provides appSettingsState.customTertiaryColor,
        LocalCustomPrimaryWide provides appSettingsState.customPrimaryWide,
        LocalCustomSecondaryWide provides appSettingsState.customSecondaryWide,
        LocalCustomTertiaryWide provides appSettingsState.customTertiaryWide,
        LocalThemeBackgroundPath provides appSettingsState.backgroundImagePath,
        LocalThemeBackgroundAlpha provides appSettingsState.backgroundAlpha,
        LocalHasThemeBackground provides (appSettingsState.backgroundImagePath != null),
        LocalCustomFontPath provides appSettingsState.customFontPath,
        content = content
    )
}