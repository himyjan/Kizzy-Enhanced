/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ThemePrefs.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.preference

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.kyant.monet.PaletteStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.himyjan.kizzy.resources.R

const val DEFAULT_SEED_COLOR = 0xFFBF1527.toInt()

/** Defaults for the three independently selectable Material 3 role colors. */
const val DEFAULT_CUSTOM_PRIMARY_COLOR = 0xFF6750A4.toInt()
const val DEFAULT_CUSTOM_SECONDARY_COLOR = 0xFF006874.toInt()
const val DEFAULT_CUSTOM_TERTIARY_COLOR = 0xFF984061.toInt()

/** Default opacity of the transparent background image over system bars/content. */
const val DEFAULT_THEME_BACKGROUND_ALPHA = 0.25f
const val MIN_THEME_BACKGROUND_ALPHA = 0.05f
const val MAX_THEME_BACKGROUND_ALPHA = 1f

/** Bounds for the frosted-glass surface tint alpha. */
const val MIN_FROSTED_GLASS_ALPHA = 0.15f
const val MAX_FROSTED_GLASS_ALPHA = 0.90f

/**
 * Single canonical theme state. Every change is persisted immediately by the
 * `modifyTheme*` helpers, so there is no separate "Save" tap.
 */
data class AppSettings(
    val darkTheme: DarkThemePreference = DarkThemePreference(),
    val isDynamicColorEnabled: Boolean = false,
    /** Frosted-glass surfaces enabled app-wide; defaults to true. */
    val isFrostedGlassEnabled: Boolean = true,
    val isWideGamutAccentsEnabled: Boolean = true,
    /** Frosted-glass surface tint alpha (0.15f..0.90f); defaults to 0.58f. */
    val frostedGlassAlpha: Float = 0.58f,
    val seedColor: Int = DEFAULT_SEED_COLOR,
    val paletteStyleIndex: Int = 0,
    val themeStyle: Int = ThemeStyle.KIZZY,
    /** Overrides primary/secondary/tertiary roles when enabled, regardless of seed color. */
    val useCustomThreeColors: Boolean = false,
    val customPrimaryColor: Int = DEFAULT_CUSTOM_PRIMARY_COLOR,
    val customSecondaryColor: Int = DEFAULT_CUSTOM_SECONDARY_COLOR,
    val customTertiaryColor: Int = DEFAULT_CUSTOM_TERTIARY_COLOR,
    /**
     * Lossless wide-gamut colors for the three roles, or null when the role still uses
     * its legacy 8-bit sRGB Int above. Display/persistence are separate layers: these
     * carry the explicit ColorSpace + float channels so a P3/Extended-sRGB/HLG pick is
     * never clipped before it reaches the screen or the picker.
     */
    val customPrimaryWide: WideColor? = null,
    val customSecondaryWide: WideColor? = null,
    val customTertiaryWide: WideColor? = null,
    /** Absolute path in app-private filesDir of a user-picked .ttf/.otf, or null. */
    val customFontPath: String? = null,
    /** Absolute path in app-private filesDir, or null when no background is selected. */
    val backgroundImagePath: String? = null,
    val backgroundAlpha: Float = DEFAULT_THEME_BACKGROUND_ALPHA,
)

/** Which design system the app renders with. */
object ThemeStyle {
    const val KIZZY = 0
    const val DISCORD_DARK = 1
    const val DISCORD_LIGHT = 2
}
val palettesMap = mapOf(
    0 to PaletteStyle.TonalSpot,
    1 to PaletteStyle.Spritz,
    2 to PaletteStyle.FruitSalad,
    3 to PaletteStyle.Vibrant,
)

private var _mutableAppSettingsStateFlow: MutableStateFlow<AppSettings>? = null

val mutableAppSettingsStateFlow: MutableStateFlow<AppSettings>
    get() = _mutableAppSettingsStateFlow ?: error(
        "ThemePrefs not initialized. Call PreferenceConfig.apply(context) before accessing ThemePrefs."
    )

val AppSettingsStateFlow: kotlinx.coroutines.flow.StateFlow<AppSettings>
    get() = mutableAppSettingsStateFlow.asStateFlow()

suspend fun initializeThemePrefs() {
    if (_mutableAppSettingsStateFlow == null) {
        // Wait for DataStore to finish loading so persisted theme values are present
        // in [_prefsState] before we read them. Otherwise we hydrate the flow with
        // defaults on every launch and the user's theme pick resets.
        Prefs.awaitInitialized()
        _mutableAppSettingsStateFlow = MutableStateFlow(
            AppSettings(
                DarkThemePreference(
                    darkThemeValue = Prefs[Prefs.DARK_THEME, DarkThemePreference.FOLLOW_SYSTEM],
                    isHighContrastModeEnabled = Prefs[Prefs.HIGH_CONTRAST, false]
                ),
                isDynamicColorEnabled = Prefs[Prefs.DYNAMIC_COLOR, false],
                isFrostedGlassEnabled = Prefs[Prefs.FROSTED_GLASS, true],
                isWideGamutAccentsEnabled = Prefs[Prefs.WIDE_GAMUT_ACCENTS, true],
                frostedGlassAlpha = Prefs[Prefs.FROSTED_GLASS_ALPHA, 0.58f]
                    .coerceIn(MIN_FROSTED_GLASS_ALPHA, MAX_FROSTED_GLASS_ALPHA),
                seedColor = Prefs[Prefs.THEME_COLOR, DEFAULT_SEED_COLOR],
                paletteStyleIndex = Prefs[Prefs.PALETTE_STYLE, 0],
                themeStyle = Prefs[Prefs.THEME_STYLE, ThemeStyle.KIZZY],
                useCustomThreeColors = Prefs[Prefs.USE_CUSTOM_THREE_COLORS, false],
                customPrimaryColor = Prefs[Prefs.CUSTOM_PRIMARY_COLOR, DEFAULT_CUSTOM_PRIMARY_COLOR],
                customSecondaryColor = Prefs[Prefs.CUSTOM_SECONDARY_COLOR, DEFAULT_CUSTOM_SECONDARY_COLOR],
                customTertiaryColor = Prefs[Prefs.CUSTOM_TERTIARY_COLOR, DEFAULT_CUSTOM_TERTIARY_COLOR],
                customPrimaryWide = WideColor.parse(Prefs[Prefs.CUSTOM_PRIMARY_WIDE, ""]),
                customSecondaryWide = WideColor.parse(Prefs[Prefs.CUSTOM_SECONDARY_WIDE, ""]),
                customTertiaryWide = WideColor.parse(Prefs[Prefs.CUSTOM_TERTIARY_WIDE, ""]),
                customFontPath = Prefs[Prefs.CUSTOM_FONT_PATH, ""].trim().ifEmpty { null },
                backgroundImagePath = Prefs[Prefs.THEME_BACKGROUND_IMAGE_PATH, ""]
                    .trim().ifEmpty { null },
                backgroundAlpha = Prefs[Prefs.THEME_BACKGROUND_ALPHA, DEFAULT_THEME_BACKGROUND_ALPHA]
                    .coerceIn(MIN_THEME_BACKGROUND_ALPHA, MAX_THEME_BACKGROUND_ALPHA),
            )
        )
    }
}
fun modifyDarkThemePreference(
    darkThemeValue: Int = AppSettingsStateFlow.value.darkTheme.darkThemeValue,
    isHighContrastModeEnabled: Boolean = AppSettingsStateFlow.value.darkTheme.isHighContrastModeEnabled
) {
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        mutableAppSettingsStateFlow.update {
            it.copy(
                darkTheme = AppSettingsStateFlow.value.darkTheme.copy(
                    darkThemeValue = darkThemeValue,
                    isHighContrastModeEnabled = isHighContrastModeEnabled
                )
            )
        }
        Prefs[Prefs.DARK_THEME] = darkThemeValue
        Prefs[Prefs.HIGH_CONTRAST] = isHighContrastModeEnabled
    }
}

fun modifyThemeSeedColor(colorArgb: Int, paletteStyleIndex: Int) {
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        mutableAppSettingsStateFlow.update {
            it.copy(seedColor = colorArgb,
            paletteStyleIndex = paletteStyleIndex)
        }
        Prefs[Prefs.THEME_COLOR] = colorArgb
        Prefs[Prefs.PALETTE_STYLE] = paletteStyleIndex
    }
}

fun switchDynamicColor(enabled: Boolean = !mutableAppSettingsStateFlow.value.isDynamicColorEnabled) {
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        mutableAppSettingsStateFlow.update {
            it.copy(isDynamicColorEnabled = enabled)
        }
        Prefs[Prefs.DYNAMIC_COLOR] = enabled
    }
}

/** Toggles frosted-glass surfaces app-wide. Defaults to true. */
fun switchFrostedGlass(enabled: Boolean = !mutableAppSettingsStateFlow.value.isFrostedGlassEnabled) {
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        mutableAppSettingsStateFlow.update {
            it.copy(isFrostedGlassEnabled = enabled)
        }
        Prefs[Prefs.FROSTED_GLASS] = enabled
    }
}

/** Toggles wide-gamut Display P3 / extended color accents app-wide. */
fun switchWideGamutAccents(enabled: Boolean = !mutableAppSettingsStateFlow.value.isWideGamutAccentsEnabled) {
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        mutableAppSettingsStateFlow.update {
            it.copy(isWideGamutAccentsEnabled = enabled)
        }
        Prefs[Prefs.WIDE_GAMUT_ACCENTS] = enabled
    }
}

/** Sets the frosted-glass tint alpha, clamped to [MIN_FROSTED_GLASS_ALPHA..MAX_FROSTED_GLASS_ALPHA]. */
fun modifyFrostedGlassAlpha(alpha: Float) {
    val safe = alpha.coerceIn(MIN_FROSTED_GLASS_ALPHA, MAX_FROSTED_GLASS_ALPHA)
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        mutableAppSettingsStateFlow.update {
            it.copy(frostedGlassAlpha = safe)
        }
        Prefs[Prefs.FROSTED_GLASS_ALPHA] = safe
    }
}

/**
 * Switches the design system: Kizzy's seeded Material You theme, Discord's
 * dark theme or Discord's light theme.
 */
fun modifyThemeStyle(style: Int) {
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        mutableAppSettingsStateFlow.update { it.copy(themeStyle = style) }
        Prefs[Prefs.THEME_STYLE] = style
    }
}

/**
 * Auto-saves one or all of the three custom role colors. The canonical state is
 * updated synchronously (instant recompose) and DataStore is written on IO.
 *
 * Int overload: kept for legacy callers. The value is an 8-bit sRGB ARGB, so the
 * lossless wide fields for the touched slots are cleared (they no longer describe
 * the persisted color).
 */
fun modifyCustomThreeColors(
    primaryArgb: Int? = null,
    secondaryArgb: Int? = null,
    tertiaryArgb: Int? = null,
    enabled: Boolean = true,
) {
    val current = mutableAppSettingsStateFlow.value
    val p = primaryArgb ?: current.customPrimaryColor
    val s = secondaryArgb ?: current.customSecondaryColor
    val t = tertiaryArgb ?: current.customTertiaryColor
    mutableAppSettingsStateFlow.update {
        it.copy(
            useCustomThreeColors = enabled,
            customPrimaryColor = p,
            customSecondaryColor = s,
            customTertiaryColor = t,
            customPrimaryWide = if (primaryArgb != null) null else it.customPrimaryWide,
            customSecondaryWide = if (secondaryArgb != null) null else it.customSecondaryWide,
            customTertiaryWide = if (tertiaryArgb != null) null else it.customTertiaryWide,
        )
    }
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        Prefs[Prefs.USE_CUSTOM_THREE_COLORS] = enabled
        if (primaryArgb != null) {
            Prefs[Prefs.CUSTOM_PRIMARY_COLOR] = p
            Prefs[Prefs.CUSTOM_PRIMARY_WIDE] = ""
        }
        if (secondaryArgb != null) {
            Prefs[Prefs.CUSTOM_SECONDARY_COLOR] = s
            Prefs[Prefs.CUSTOM_SECONDARY_WIDE] = ""
        }
        if (tertiaryArgb != null) {
            Prefs[Prefs.CUSTOM_TERTIARY_COLOR] = t
            Prefs[Prefs.CUSTOM_TERTIARY_WIDE] = ""
        }
    }
}

/**
 * Lossless variant used by the color picker. Each provided [WideColor] is persisted in
 * its own color space (CSS `color(...)` / `#RRGGBB` string) alongside a clamped Int ARGB
 * fallback for legacy consumers. A null argument leaves that slot unchanged.
 */
fun modifyCustomThreeWideColors(
    primary: WideColor? = null,
    secondary: WideColor? = null,
    tertiary: WideColor? = null,
    enabled: Boolean = true,
) {
    val current = mutableAppSettingsStateFlow.value
    val p = primary ?: current.customPrimaryWide ?: WideColor.fromArgb(current.customPrimaryColor)
    val s = secondary ?: current.customSecondaryWide ?: WideColor.fromArgb(current.customSecondaryColor)
    val t = tertiary ?: current.customTertiaryWide ?: WideColor.fromArgb(current.customTertiaryColor)
    mutableAppSettingsStateFlow.update {
        it.copy(
            useCustomThreeColors = enabled,
            customPrimaryColor = p.toArgb(),
            customSecondaryColor = s.toArgb(),
            customTertiaryColor = t.toArgb(),
            customPrimaryWide = p,
            customSecondaryWide = s,
            customTertiaryWide = t,
        )
    }
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        Prefs[Prefs.USE_CUSTOM_THREE_COLORS] = enabled
        if (primary != null) {
            Prefs[Prefs.CUSTOM_PRIMARY_COLOR] = p.toArgb()
            Prefs[Prefs.CUSTOM_PRIMARY_WIDE] = p.serialize()
        }
        if (secondary != null) {
            Prefs[Prefs.CUSTOM_SECONDARY_COLOR] = s.toArgb()
            Prefs[Prefs.CUSTOM_SECONDARY_WIDE] = s.serialize()
        }
        if (tertiary != null) {
            Prefs[Prefs.CUSTOM_TERTIARY_COLOR] = t.toArgb()
            Prefs[Prefs.CUSTOM_TERTIARY_WIDE] = t.serialize()
        }
    }
}

/** Auto-saves the app-private path of a validated user-picked font. */
fun modifyCustomFontPath(path: String?) {
    val normalized = path?.takeIf { it.isNotBlank() }
    mutableAppSettingsStateFlow.update { it.copy(customFontPath = normalized) }
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        Prefs[Prefs.CUSTOM_FONT_PATH] = normalized.orEmpty()
    }
}

/**
 * Auto-saves the transparent background selection/opacity. The in-memory canonical
 * state is updated synchronously so the UI recomposes on the same frame, while the
 * DataStore write happens on IO.
 */
fun modifyThemeBackground(
    imagePath: String?,
    alpha: Float = mutableAppSettingsStateFlow.value.backgroundAlpha,
) {
    val clampedAlpha = alpha.coerceIn(MIN_THEME_BACKGROUND_ALPHA, MAX_THEME_BACKGROUND_ALPHA)
    mutableAppSettingsStateFlow.update {
        it.copy(backgroundImagePath = imagePath?.takeIf { it.isNotBlank() }, backgroundAlpha = clampedAlpha)
    }
    PreferenceConfig.applicationScope.launch(Dispatchers.IO) {
        Prefs[Prefs.THEME_BACKGROUND_IMAGE_PATH] = imagePath.orEmpty()
        Prefs[Prefs.THEME_BACKGROUND_ALPHA] = clampedAlpha
    }
}

data class DarkThemePreference(
    val darkThemeValue: Int = FOLLOW_SYSTEM,
    val isHighContrastModeEnabled: Boolean = false
) {
    companion object {
        const val FOLLOW_SYSTEM = 1
        const val ON = 2
        const val OFF = 3
    }

    @Composable
    fun isDarkTheme(): Boolean {
        return if (darkThemeValue == FOLLOW_SYSTEM)
            isSystemInDarkTheme()
        else darkThemeValue == ON
    }

    @Composable
    fun getDarkThemeDesc(): String {
        return when (darkThemeValue) {
            FOLLOW_SYSTEM -> stringResource(R.string.follow_system)
            ON -> stringResource(id = R.string.state_on)
            else -> stringResource(id = R.string.state_off)
        }
    }
}