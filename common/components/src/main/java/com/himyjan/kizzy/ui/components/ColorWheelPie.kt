/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ColorWheelPie.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Interactive HSV color pie/wheel supporting both single tap (click) and continuous drag.
 *
 * Center = low saturation (white/gray at current brightness), outer rim = 100% saturation.
 *
 * @param selectedColor the currently selected color (its hue/saturation position is shown
 *        with a thumb; its brightness drives the dimming overlay).
 * @param onColorChanged invoked immediately on tap or drag so callers can auto-save.
 * @param wheelSize diameter of the pie.
 */
@Composable
fun ColorWheelPie(
    selectedColor: Color,
    onColorChanged: (Color) -> Unit,
    modifier: Modifier = Modifier,
    wheelSize: Dp = 210.dp,
) {
    // colorToHSV expects standard 8-bit sRGB channels. Convert wide-gamut selections
    // (P3 / Extended sRGB / HLG) into sRGB first so the wheel thumb is positioned right.
    val hsv = remember(selectedColor) {
        FloatArray(3).also {
            android.graphics.Color.colorToHSV(selectedColor.convert(ColorSpaces.Srgb).toArgb(), it)
        }
    }
    val hue = hsv[0]
    val saturation = hsv[1].coerceIn(0f, 1f)
    val value = hsv[2].coerceIn(0.15f, 1f)

    val hueColors = remember {
        listOf(
            Color(0xFFFF0000), // 0° Red
            Color(0xFFFFFF00), // 60° Yellow
            Color(0xFF00FF00), // 120° Green
            Color(0xFF00FFFF), // 180° Cyan
            Color(0xFF0000FF), // 240° Blue
            Color(0xFFFF00FF), // 300° Magenta
            Color(0xFFFF0000), // 360° Red
        )
    }

    fun pickAtOffset(offset: Offset, width: Float, height: Float) {
        val centerX = width / 2f
        val centerY = height / 2f
        val radius = minOf(centerX, centerY)
        if (radius <= 0f) return

        val dx = offset.x - centerX
        val dy = offset.y - centerY
        val dist = hypot(dx, dy)

        val angleDeg = ((Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 360.0) % 360.0).toFloat()
        val sat = (dist / radius).coerceIn(0f, 1f)

        onColorChanged(Color.hsv(angleDeg, sat, value))
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Canvas(
            modifier = Modifier
                .size(wheelSize)
                .pointerInput(value) {
                    detectTapGestures { offset ->
                        pickAtOffset(offset, size.width.toFloat(), size.height.toFloat())
                    }
                    detectDragGestures { change, _ ->
                        change.consume()
                        pickAtOffset(change.position, size.width.toFloat(), size.height.toFloat())
                    }
                },
        ) {
            val radius = size.minDimension / 2f
            val center = Offset(size.width / 2f, size.height / 2f)

            // 1. Angular sweep gradient for Hue (0°..360°)
            drawCircle(
                brush = Brush.sweepGradient(colors = hueColors, center = center),
                radius = radius,
                center = center,
            )

            // 2. Radial gradient from white center to transparent rim for Saturation
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color.White, Color.Transparent),
                    center = center,
                    radius = radius,
                ),
                radius = radius,
                center = center,
            )

            // 3. Brightness (Value) dimming overlay
            if (value < 1f) {
                drawCircle(
                    color = Color.Black.copy(alpha = (1f - value).coerceIn(0f, 0.85f)),
                    radius = radius,
                    center = center,
                )
            }

            // 4. Outer border ring
            drawCircle(
                color = Color.White.copy(alpha = 0.35f),
                radius = radius,
                center = center,
                style = Stroke(width = 1.5.dp.toPx()),
            )

            // 5. Selector thumb at current (hue, saturation)
            val rad = Math.toRadians(hue.toDouble())
            val thumbX = center.x + (cos(rad) * saturation * radius).toFloat()
            val thumbY = center.y + (sin(rad) * saturation * radius).toFloat()
            val thumbCenter = Offset(thumbX, thumbY)

            drawCircle(
                color = selectedColor,
                radius = 11.dp.toPx(),
                center = thumbCenter,
            )
            drawCircle(
                color = Color.White,
                radius = 11.dp.toPx(),
                center = thumbCenter,
                style = Stroke(width = 2.5.dp.toPx()),
            )
            drawCircle(
                color = Color.Black.copy(alpha = 0.45f),
                radius = 12.5.dp.toPx(),
                center = thumbCenter,
                style = Stroke(width = 1.dp.toPx()),
            )
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Brightness (${(value * 100).toInt()}%)",
                style = MaterialTheme.typography.labelLarge,
            )
            Slider(
                value = value,
                onValueChange = { newValue ->
                    onColorChanged(Color.hsv(hue, saturation, newValue))
                },
                valueRange = 0.15f..1f,
            )
        }
    }
}
