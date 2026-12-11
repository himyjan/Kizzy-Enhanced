package com.himyjan.kizzy.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontFamily
import com.himyjan.kizzy.preference.CustomFontStore

/**
 * Applies [customFontFamily] to every M3 text style in [base]. Material 3 Typography
 * has no single `defaultFontFamily` slot, so each style must be copied explicitly.
 * Returns [base] unchanged when no valid font is available.
 */
fun Typography.withCustomFontFamily(customFontFamily: FontFamily?): Typography {
    if (customFontFamily == null) return this
    return copy(
        displayLarge = displayLarge.copy(fontFamily = customFontFamily),
        displayMedium = displayMedium.copy(fontFamily = customFontFamily),
        displaySmall = displaySmall.copy(fontFamily = customFontFamily),
        headlineLarge = headlineLarge.copy(fontFamily = customFontFamily),
        headlineMedium = headlineMedium.copy(fontFamily = customFontFamily),
        headlineSmall = headlineSmall.copy(fontFamily = customFontFamily),
        titleLarge = titleLarge.copy(fontFamily = customFontFamily),
        titleMedium = titleMedium.copy(fontFamily = customFontFamily),
        titleSmall = titleSmall.copy(fontFamily = customFontFamily),
        bodyLarge = bodyLarge.copy(fontFamily = customFontFamily),
        bodyMedium = bodyMedium.copy(fontFamily = customFontFamily),
        bodySmall = bodySmall.copy(fontFamily = customFontFamily),
        labelLarge = labelLarge.copy(fontFamily = customFontFamily),
        labelMedium = labelMedium.copy(fontFamily = customFontFamily),
        labelSmall = labelSmall.copy(fontFamily = customFontFamily),
    )
}

/** Parses a validated local font path into a Compose FontFamily (call on IO). */
fun resolveActiveFontFamily(customFontPath: String?): FontFamily? =
    CustomFontStore.loadComposeFontFamily(customFontPath)
