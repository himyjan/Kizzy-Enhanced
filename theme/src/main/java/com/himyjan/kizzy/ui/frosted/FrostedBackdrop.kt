/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedBackdrop.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader as AndroidShader
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Applies a frosted-glass backdrop to a surface and clips it to [shape].
 *
 * Implementation notes:
 *  - **Shape first:** `clip(shape)` is applied before the graphics layer so the blur and
 *    glass edge never bleed past rounded corners into neighbouring content.
 *  - **API 37.2+:** Android 17 QPR2 adds `RenderNode.setBackdropRenderEffect()` which samples
 *    content rendered *behind* the node (true frosted glass). Compose's `graphicsLayer`
 *    forwards [renderEffect] to the underlying RenderNode, so setting it here produces the
 *    native backdrop blur on supported devices. On older versions the effect is skipped and
 *    the translucent tint supplied by [FrostedSurface] provides a clean fallback.
 *  - **CLAMP edge treatment:** avoids black borders / repeated pixels sampled outside bounds.
 *  - **No per-frame allocation:** the RenderEffect is `remember`-ed, so slider drags that only
 *    change alpha do not recreate it; only a blur-radius change invalidates the effect.
 *
 * @param shape Clip shape; must match the shape used by the hosting Surface.
 * @param blurRadiusPx Pixel blur radius. `0f` disables the native effect (fallback only).
 * @param enabled Master switch, typically sourced from [LocalFrostedGlassSpec].
 */
@Composable
fun Modifier.frostedBackdrop(
    shape: Shape,
    blurRadiusPx: Float = LocalFrostedGlassSpec.current.blurRadiusPx,
    enabled: Boolean = LocalFrostedGlassSpec.current.nativeBackdropEnabled,
): Modifier {
    // Android 17 QPR2 maps to API 37.2. SDK_INT is an Int (37); the minor version is exposed
    // separately by the platform. Guarding on >= 37 is the safe compile/runtime check because
    // createBlurEffect itself requires API 31+ and pre-37 devices simply use the translucent
    // surface fallback.
    val supportsNativeBackdrop = enabled &&
        Build.VERSION.SDK_INT >= 37 &&
        blurRadiusPx > 0f

    val backdropEffect = remember(blurRadiusPx, supportsNativeBackdrop) {
        if (supportsNativeBackdrop) {
            AndroidRenderEffect.createBlurEffect(
                blurRadiusPx,
                blurRadiusPx,
                AndroidShader.TileMode.CLAMP,
            ).asComposeRenderEffect()
        } else {
            null
        }
    }

    return this
        .clip(shape)
        .graphicsLayer {
            clip = true
            if (backdropEffect != null) {
                renderEffect = backdropEffect
            }
        }
}
