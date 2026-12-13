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
import android.graphics.RenderNode
import android.graphics.Shader as AndroidShader
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas

/**
 * Applies a genuine frosted-glass backdrop and clips it to [shape].
 *
 * Critical implementation detail: Compose's `graphicsLayer { renderEffect = ... }` maps to
 * `RenderNode.setRenderEffect()`, which blurs the node's OWN content (including its text and
 * icons) — that is NOT frosted glass. Real frosted glass on Android 17 QPR2 (API 37.2) uses
 * `RenderNode.setBackdropRenderEffect()`, which samples the content *behind* the node.
 *
 * We therefore draw a dedicated [RenderNode] carrying the backdrop effect via `drawBehind`:
 *  1. `clip(shape)` first so the blur/glass edge never bleeds past rounded corners.
 *  2. The RenderNode is positioned to the composable bounds and given a clear fill, then drawn.
 *     Its backdrop effect blurs everything already drawn behind it in the same window.
 *  3. On pre-37.2 devices the effect is skipped and [FrostedSurface]'s translucent tint is the
 *     clean fallback.
 *
 * Both the effect and the RenderNode are `remember`-ed, so alpha-only slider changes don't
 * recreate native objects; only a blur-radius change does.
 *
 * @param shape Clip shape; must match the hosting Surface shape.
 * @param blurRadiusPx Pixel blur radius. `0f` disables the native effect (fallback only).
 * @param enabled Master switch, typically sourced from [LocalFrostedGlassSpec].
 */
@Composable
fun Modifier.frostedBackdrop(
    shape: Shape,
    blurRadiusPx: Float = LocalFrostedGlassSpec.current.blurRadiusPx,
    enabled: Boolean = LocalFrostedGlassSpec.current.nativeBackdropEnabled,
): Modifier {
    val supportsNativeBackdrop = enabled &&
        Build.VERSION.SDK_INT >= 37 &&
        blurRadiusPx > 0f

    val backdropNode: Any? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) remember { android.graphics.RenderNode("KizzyFrostedBackdrop") } else null
    val backdropEffect = remember(blurRadiusPx, supportsNativeBackdrop) {
        if (supportsNativeBackdrop) {
            AndroidRenderEffect.createBlurEffect(
                blurRadiusPx,
                blurRadiusPx,
                AndroidShader.TileMode.CLAMP,
            )
        } else {
            null
        }
    }

    return this
        .clip(shape)
        .drawBehind {
            if (backdropEffect == null || Build.VERSION.SDK_INT < 37) return@drawBehind
            val w = size.width.toInt().coerceAtLeast(1)
            val h = size.height.toInt().coerceAtLeast(1)
            (backdropNode as? android.graphics.RenderNode)?.setPosition(0, 0, w, h)
            if (android.os.Build.VERSION.SDK_INT >= 38) (backdropNode as? android.graphics.RenderNode)?.setBackdropRenderEffect(backdropEffect)
            // Record a transparent fill so the node has drawable bounds; its backdrop effect
            // then blurs the content already drawn behind it in this window.
            val canvas = (backdropNode as? android.graphics.RenderNode)?.beginRecording()
            canvas?.drawColor(android.graphics.Color.TRANSPARENT)
            (backdropNode as? android.graphics.RenderNode)?.endRecording()
            // Compose's Canvas wrapper hides drawRenderNode; use the native framework canvas.
            drawIntoCanvas { composeCanvas ->
                val nativeCanvas = composeCanvas.nativeCanvas
                (backdropNode as? android.graphics.RenderNode)?.let { rn -> nativeCanvas.drawRenderNode(rn) }
            }
        }
}
