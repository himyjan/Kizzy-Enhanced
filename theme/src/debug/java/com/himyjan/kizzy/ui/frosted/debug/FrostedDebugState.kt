/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedDebugState.kt is part of Kizzy (debug-only)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.debug

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.himyjan.kizzy.ui.frosted.FrostedGlassSpec
import java.util.Locale

/** Mutable debug state for live on-device tuning of the three frosted-glass dials. */
@Stable
class FrostedDebugState(
    initialBlurRadiusPx: Float = 28f,
    initialSurfaceAlpha: Float = 0.58f,
    initialBorderAlpha: Float = 0.16f,
) {
    var blurRadiusPx by mutableFloatStateOf(initialBlurRadiusPx)
    var surfaceAlpha by mutableFloatStateOf(initialSurfaceAlpha)
    var borderAlpha by mutableFloatStateOf(initialBorderAlpha)

    fun reset(blur: Float = 28f, surface: Float = 0.58f, border: Float = 0.16f) {
        blurRadiusPx = blur
        surfaceAlpha = surface
        borderAlpha = border
    }

    /** Applies live values onto a base spec so one provider tunes every surface. */
    fun toSpec(baseSpec: FrostedGlassSpec): FrostedGlassSpec = baseSpec.copy(
        blurRadiusPx = blurRadiusPx,
        surfaceAlpha = surfaceAlpha,
        borderAlpha = borderAlpha,
    )

    /** Copy-friendly Kotlin snippet for pasting tuned values back into presets. */
    fun toKotlinSnippet(): String = String.format(
        Locale.US,
        "blurRadiusPx = %.1ff, surfaceAlpha = %.2ff, borderAlpha = %.2ff",
        blurRadiusPx,
        surfaceAlpha,
        borderAlpha,
    )
}

@Composable
fun rememberFrostedDebugState(
    initialBlurRadiusPx: Float = 28f,
    initialSurfaceAlpha: Float = 0.58f,
    initialBorderAlpha: Float = 0.16f,
): FrostedDebugState = remember {
    FrostedDebugState(initialBlurRadiusPx, initialSurfaceAlpha, initialBorderAlpha)
}
