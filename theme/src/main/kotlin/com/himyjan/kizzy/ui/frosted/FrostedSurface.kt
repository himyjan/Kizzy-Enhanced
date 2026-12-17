/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedSurface.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The single shared frosted-glass surface used by every popup, dialog, sheet, panel and banner.
 *
 * Combines three layers so text always stays legible:
 *  1. Native/legacy backdrop blur via [Modifier.frostedBackdrop].
 *  2. A translucent surface tint (the fallback on pre-37.2 devices).
 *  3. A 1.dp hairline rim that reads as a caught-light glass edge.
 *
 * Derived [Color] and [BorderStroke] values are memoized so live debug slider drags do not
 * reallocate objects on every frame.
 */
@Composable
fun FrostedSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(LocalFrostedGlassSpec.current.cornerRadius),
    blurRadiusPx: Float = LocalFrostedGlassSpec.current.blurRadiusPx,
    surfaceAlpha: Float = LocalFrostedGlassSpec.current.surfaceAlpha,
    borderAlpha: Float = LocalFrostedGlassSpec.current.borderAlpha,
    borderWidth: Dp = LocalFrostedGlassSpec.current.borderWidth,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = LocalFrostedGlassEnabled.current,
    content: @Composable () -> Unit,
) {
    // When disabled use a nearly-opaque tint so surfaces stay fully legible without blur.
    val safeSurfaceAlpha = if (enabled) surfaceAlpha.coerceIn(0.15f, 0.9f) else 0.96f
    val safeBorderAlpha = borderAlpha.coerceIn(0.05f, 0.4f)

    val glassColor = remember(containerColor, safeSurfaceAlpha) {
        containerColor.copy(alpha = safeSurfaceAlpha)
    }
    val glassBorder = remember(contentColor, safeBorderAlpha, borderWidth) {
        BorderStroke(borderWidth, contentColor.copy(alpha = safeBorderAlpha))
    }

    Surface(
        modifier = modifier.frostedBackdrop(
            shape = shape,
            blurRadiusPx = blurRadiusPx,
            enabled = enabled,
        ),
        shape = shape,
        color = glassColor,
        contentColor = contentColor,
        border = glassBorder,
        content = content,
    )
}

/**
 * Explicitly memoized variant of [FrostedSurface] for high-frequency tuning surfaces
 * (e.g. the live debug control panel). Behaviour is identical; kept as a named alias so
 * call sites that care about allocation cost document their intent.
 */
@Composable
fun MemoizedFrostedSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(LocalFrostedGlassSpec.current.cornerRadius),
    blurRadiusPx: Float = LocalFrostedGlassSpec.current.blurRadiusPx,
    surfaceAlpha: Float = LocalFrostedGlassSpec.current.surfaceAlpha,
    borderAlpha: Float = LocalFrostedGlassSpec.current.borderAlpha,
    borderWidth: Dp = LocalFrostedGlassSpec.current.borderWidth,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = LocalFrostedGlassEnabled.current,
    content: @Composable () -> Unit,
) = FrostedSurface(
    modifier = modifier,
    shape = shape,
    blurRadiusPx = blurRadiusPx,
    surfaceAlpha = surfaceAlpha,
    borderAlpha = borderAlpha,
    borderWidth = borderWidth,
    containerColor = containerColor,
    contentColor = contentColor,
    enabled = enabled,
    content = content,
)
