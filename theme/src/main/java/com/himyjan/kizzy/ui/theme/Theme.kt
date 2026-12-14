/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Theme.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.view.Window
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.google.android.material.color.DynamicColors
import com.kyant.monet.dynamicColorScheme
import com.himyjan.kizzy.preference.ThemeStyle
import com.himyjan.kizzy.preference.WideColor
import com.himyjan.kizzy.preference.WideColorSpaceKey
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private tailrec fun Context.findWindow(): Window? =
    when (this) {
        is Activity -> window
        is ContextWrapper -> baseContext.findWindow()
        else -> null
    }

// ---------------------------------------------------------------------------
// Discord theme schemes - values mirror Discord's own dark and light UI
// (see discord.com/branding and the shipped DISCORD_* tokens).
// Built on the M3 base schemes so fixed/tonal slots get sane defaults.
// ---------------------------------------------------------------------------
private val DiscordDark = darkColorScheme(
    primary = DISCORD_BLURPLE,
    onPrimary = Color.White,
    primaryContainer = DISCORD_BLURPLE,
    onPrimaryContainer = Color.White,
    secondary = DISCORD_BLURPLE,
    onSecondary = Color.White,
    secondaryContainer = DISCORD_CARD,
    onSecondaryContainer = DISCORD_TEXT,
    tertiary = DISCORD_GREEN,
    onTertiary = Color(0xFF0B3D1E),
    tertiaryContainer = DISCORD_CARD,
    onTertiaryContainer = DISCORD_GREEN,
    error = DISCORD_RED,
    onError = Color.White,
    errorContainer = DISCORD_RED,
    onErrorContainer = Color.White,
    background = Color.Black,
    onBackground = DISCORD_TEXT,
    surface = Color.Black,
    onSurface = DISCORD_TEXT,
    surfaceVariant = DISCORD_CARD,
    onSurfaceVariant = DISCORD_SUBTEXT,
    surfaceTint = DISCORD_BLURPLE,
    inverseSurface = DISCORD_TEXT,
    inverseOnSurface = DISCORD_BG,
    outline = DISCORD_TRACK_COLOR,
    outlineVariant = DISCORD_CARD,
    scrim = Color.Black,
    surfaceBright = DISCORD_BG,
    surfaceDim = Color.Black,
    surfaceContainer = DISCORD_CARD,
    surfaceContainerHigh = DISCORD_CARD,
    surfaceContainerHighest = DISCORD_LIGHT_DARK,
    surfaceContainerLow = DISCORD_BG,
    surfaceContainerLowest = Color.Black,
)

private val DiscordLight = lightColorScheme(
    primary = DISCORD_BLURPLE,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0E3FF),
    onPrimaryContainer = Color(0xFF1E1F4B),
    secondary = DISCORD_BLURPLE,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFFFFF),
    onSecondaryContainer = Color(0xFF060607),
    tertiary = Color(0xFF23A55A),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD3F5DF),
    onTertiaryContainer = Color(0xFF0B3D1E),
    error = DISCORD_RED,
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF2F3F5),
    onBackground = Color(0xFF060607),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF060607),
    surfaceVariant = Color(0xFFFFFFFF),
    onSurfaceVariant = Color(0xFF4E5058),
    surfaceTint = DISCORD_BLURPLE,
    inverseSurface = Color(0xFF2F3033),
    inverseOnSurface = Color(0xFFF2F3F5),
    outline = Color(0xFFC4C6CE),
    outlineVariant = Color(0xFFE3E5E8),
    scrim = Color.Black,
    surfaceBright = Color.White,
    surfaceDim = Color(0xFFDADCE0),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFF2F3F5),
    surfaceContainerHighest = Color(0xFFE3E5E8),
    surfaceContainerLow = Color(0xFFF8F9FB),
    surfaceContainerLowest = Color.White,
)

/**
 * Dark text on light swatches, white text on dark ones — keeps role text readable.
 *
 * Convert to sRGB before measuring luminance: wide-gamut channels (P3 / Extended sRGB /
 * HLG) are not comparable to the 0..1 luminance thresholds otherwise, so an in-gamut
 * accent could get the wrong on* role.
 */
// Picks dark or light ink from linear luminance so wide-gamut accent roles stay legible.
private fun readableOnColor(role: Color): Color =
    if (role.convert(ColorSpaces.LinearSrgb).luminance() > 0.5f) Color(0xFF1B1B1F) else Color.White

/**
 * Decodes the background image off the main thread. ImageDecoder preserves PNG/WebP
 * transparency on API 28+; BitmapFactory is the pre-P fallback.
 */
private suspend fun decodeBackgroundBitmap(path: String): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching {
        val file = File(path)
        if (!file.exists() || !file.isFile || file.length() <= 0L) return@runCatching null
        val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(file)
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            @Suppress("DEPRECATION")
            BitmapFactory.decodeFile(file.absolutePath)
        }
        bitmap?.asImageBitmap()
    }.getOrNull()
}

fun resolveCustomRoleColor(
    wide: WideColor?,
    fallbackArgb: Int,
    useWideGamut: Boolean,
    isWideGamutDisplay: Boolean,
    allowHlg: Boolean = false,
): Color {
    if (!useWideGamut || !isWideGamutDisplay || wide == null) {
        return Color(fallbackArgb)
    }
    return when (wide.space) {
        WideColorSpaceKey.BT2020_HLG -> if (allowHlg) {
            wide.toComposeColor()
        } else {
            wide.toComposeColor().convert(ColorSpaces.DisplayP3)
        }
        WideColorSpaceKey.DISPLAY_P3,
        WideColorSpaceKey.EXTENDED_SRGB,
        WideColorSpaceKey.SRGB -> wide.toComposeColor()
    }
}

@Composable
fun getColorScheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    isHighContrastModeEnabled: Boolean = false,
    isDynamicColorEnabled: Boolean = LocalDynamicColorSwitch.current,
    themeStyle: Int = LocalThemeStyle.current,
    useCustomThreeColors: Boolean = LocalUseCustomThreeColors.current,
    customPrimary: Color = run {
        val isWideDisplay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            LocalConfiguration.current.isScreenWideColorGamut
        resolveCustomRoleColor(
            wide = LocalCustomPrimaryWide.current,
            fallbackArgb = LocalCustomPrimaryColor.current,
            useWideGamut = LocalWideGamutAccentsEnabled.current,
            isWideGamutDisplay = isWideDisplay,
        )
    },
    customSecondary: Color = run {
        val isWideDisplay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            LocalConfiguration.current.isScreenWideColorGamut
        resolveCustomRoleColor(
            wide = LocalCustomSecondaryWide.current,
            fallbackArgb = LocalCustomSecondaryColor.current,
            useWideGamut = LocalWideGamutAccentsEnabled.current,
            isWideGamutDisplay = isWideDisplay,
        )
    },
    customTertiary: Color = run {
        val isWideDisplay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            LocalConfiguration.current.isScreenWideColorGamut
        resolveCustomRoleColor(
            wide = LocalCustomTertiaryWide.current,
            fallbackArgb = LocalCustomTertiaryColor.current,
            useWideGamut = LocalWideGamutAccentsEnabled.current,
            isWideGamutDisplay = isWideDisplay,
        )
    },
): ColorScheme {
    val colorScheme = when (themeStyle) {
        // The Discord styles ignore seed/dynamic color and dark-mode: the
        // palette itself decides whether the app is dark or light.
        ThemeStyle.DISCORD_DARK -> DiscordDark
        ThemeStyle.DISCORD_LIGHT -> DiscordLight
        else -> when {
            DynamicColors.isDynamicColorAvailable() && isDynamicColorEnabled -> {
                val context = LocalContext.current
                if (darkTheme) {
                    dynamicDarkColorScheme(context)
                } else {
                    dynamicLightColorScheme(context)
                }
            }
            else -> dynamicColorScheme(!darkTheme)
        }.run {
            if (isHighContrastModeEnabled && darkTheme) copy(
                surface = Color.Black,
                background = Color.Black,
            )
            else this
        }
    }
    // Three-color override intentionally does not apply to the fixed Discord palettes,
    // which mirror Discord's own branding. on* roles are recomputed so text stays legible.
    return if (useCustomThreeColors && themeStyle != ThemeStyle.DISCORD_DARK &&
        themeStyle != ThemeStyle.DISCORD_LIGHT
    ) {
        colorScheme.copy(
            primary = customPrimary,
            surfaceTint = customPrimary,
            onPrimary = readableOnColor(customPrimary),
            secondary = customSecondary,
            onSecondary = readableOnColor(customSecondary),
            tertiary = customTertiary,
            onTertiary = readableOnColor(customTertiary),
        )
    } else {
        colorScheme
    }
}

@Composable
fun KizzyTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    isHighContrastModeEnabled: Boolean = false,
    isDynamicColorEnabled: Boolean,
    content: @Composable () -> Unit,
) {
    val colorScheme = getColorScheme(
        darkTheme,
        isHighContrastModeEnabled,
        isDynamicColorEnabled,
    )
    val backgroundPath = LocalThemeBackgroundPath.current
    val backgroundAlpha = LocalThemeBackgroundAlpha.current
    // Decoded on IO; no Coil dependency required. Keyed on the path so a new selection
    // drops the previous bitmap and reloads.
    val backgroundBitmap by produceState<ImageBitmap?>(initialValue = null, key1 = backgroundPath) {
        value = if (backgroundPath != null) decodeBackgroundBitmap(backgroundPath) else null
    }
    // Scaffolds use colorScheme.background as their default container color. Making it
    // transparent only once the bitmap is ready avoids a blank transparent flash while
    // decoding, while surfaceContainer* roles stay opaque for readable cards/overlays.
    val effectiveColorScheme = if (backgroundBitmap != null) {
        colorScheme.copy(background = Color.Transparent)
    } else {
        colorScheme
    }
    val window = LocalView.current.context.findWindow()
    val view = LocalView.current
    val themeStyle = LocalThemeStyle.current
    val isLightMode = themeStyle == ThemeStyle.DISCORD_LIGHT || (!darkTheme && themeStyle != ThemeStyle.DISCORD_DARK)

    // Modern native edge-to-edge layout: transparent status/navigation bars
    // Icon appearance (light/dark) controlled via WindowInsetsControllerCompat
    if (!view.isInEditMode) {
        LaunchedEffect(darkTheme, themeStyle) {
            window?.let {
                val controller = WindowCompat.getInsetsController(it, view)
                controller.isAppearanceLightStatusBars = isLightMode
                controller.isAppearanceLightNavigationBars = isLightMode
            }
        }
    }

    val isDiscordStyle = themeStyle == ThemeStyle.DISCORD_DARK ||
        themeStyle == ThemeStyle.DISCORD_LIGHT
    val customFontPath = LocalCustomFontPath.current
    // File system access + font parsing happen on IO; corrupt fonts resolve to null
    // and the base typography is used unchanged.
    val customFontFamily by produceState<FontFamily?>(initialValue = null, key1 = customFontPath) {
        value = withContext(Dispatchers.IO) { resolveActiveFontFamily(customFontPath) }
    }
    // Discord styles keep their own palette typography; custom fonts apply to Kizzy.
    val typography = if (isDiscordStyle) {
        DiscordTypography
    } else {
        AppTypography.withCustomFontFamily(customFontFamily)
    }

    // Provide the frosted-glass spec once at the app root so every popup/dialog/sheet/banner
    // inherits theme-matched dials. The preference toggle (default ON) can disable the
    // native backdrop effect globally without touching any call site.
    val frostedSpec = com.himyjan.kizzy.ui.frosted.FrostedGlassSpec(
        blurRadiusPx = 28f,
        // User-controlled intensity from settings (default 0.58f). The theme adds a small
        // dark-mode offset so dark surfaces stay legible over bright highlights.
        surfaceAlpha = (LocalFrostedGlassAlpha.current + if (darkTheme) 0.02f else 0f).coerceIn(0.15f, 0.90f),
        borderAlpha = if (darkTheme) 0.20f else 0.16f,
        cornerRadius = 24.dp,
        borderWidth = 1.dp,
        nativeBackdropEnabled = LocalFrostedGlassEnabled.current,
    )

    MaterialTheme(
        colorScheme = effectiveColorScheme,
        typography = typography,
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec provides frostedSpec,
        ) {
        val bitmap = backgroundBitmap
        if (bitmap != null) {
            // Edge-to-edge is already enabled in the Activity; this Box covers the full
            // window including system-bar insets.
            Box(modifier = Modifier.fillMaxSize()) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = backgroundAlpha },
                )
                content()
            }
        } else {
            content()
        }
        }
    }
}