package com.himyjan.kizzy.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.preference.WideColorSpaceKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.round

private const val D65_WHITE_X = 0.3127f
private const val D65_WHITE_Y = 0.3290f
private const val CHROMATICITY_AXIS_MAX = 0.90f
private const val HORSESHOE_PLOT_PADDING_FRACTION = 0.06f
private const val HORSESHOE_BITMAP_RES = 104
private const val LUMINANCE_QUANTUM_STEP = 0.02f
private const val MIN_LUMINANCE = 0.05f
private const val MAX_LUMINANCE = 1.0f

// CIE 1931 (x, y) chromaticity coordinate.
private data class ChromaticityPoint(val x: Float, val y: Float)

// RGB primary chromaticities defining a target color space.
private data class SpacePrimaries(val r: ChromaticityPoint, val g: ChromaticityPoint, val b: ChromaticityPoint)

private val SrgbPrimaries = SpacePrimaries(ChromaticityPoint(0.6400f, 0.3300f), ChromaticityPoint(0.3000f, 0.6000f), ChromaticityPoint(0.1500f, 0.0600f))

private val DisplayP3Primaries = SpacePrimaries(ChromaticityPoint(0.6800f, 0.3200f), ChromaticityPoint(0.2650f, 0.6900f), ChromaticityPoint(0.1500f, 0.0600f))

private val Bt2020Primaries = SpacePrimaries(ChromaticityPoint(0.7080f, 0.2920f), ChromaticityPoint(0.1700f, 0.7970f), ChromaticityPoint(0.1310f, 0.0460f))

// Monotonic CIE 1931 spectral locus anchors so the left edge curves smoothly without kinks.
private val BaseSpectralLocus = listOf(
    ChromaticityPoint(0.1741f, 0.0050f), ChromaticityPoint(0.1650f, 0.0120f), ChromaticityPoint(0.1520f, 0.0320f),
    ChromaticityPoint(0.1340f, 0.0720f), ChromaticityPoint(0.1120f, 0.1250f), ChromaticityPoint(0.0860f, 0.1950f),
    ChromaticityPoint(0.0580f, 0.2850f), ChromaticityPoint(0.0320f, 0.3950f), ChromaticityPoint(0.0140f, 0.5150f),
    ChromaticityPoint(0.0045f, 0.6350f), ChromaticityPoint(0.0080f, 0.7350f), ChromaticityPoint(0.0280f, 0.8020f),
    ChromaticityPoint(0.0650f, 0.8320f), ChromaticityPoint(0.1100f, 0.8250f), ChromaticityPoint(0.1547f, 0.8059f),
    ChromaticityPoint(0.2296f, 0.7391f), ChromaticityPoint(0.2870f, 0.6955f), ChromaticityPoint(0.3558f, 0.6352f),
    ChromaticityPoint(0.4193f, 0.5795f), ChromaticityPoint(0.4681f, 0.5313f), ChromaticityPoint(0.5125f, 0.4866f),
    ChromaticityPoint(0.5508f, 0.4483f), ChromaticityPoint(0.5851f, 0.4142f), ChromaticityPoint(0.6013f, 0.3981f),
    ChromaticityPoint(0.6161f, 0.3835f), ChromaticityPoint(0.6296f, 0.3701f), ChromaticityPoint(0.6440f, 0.3558f),
    ChromaticityPoint(0.6566f, 0.3432f), ChromaticityPoint(0.6681f, 0.3318f), ChromaticityPoint(0.6783f, 0.3216f),
    ChromaticityPoint(0.6870f, 0.3129f), ChromaticityPoint(0.6984f, 0.3015f), ChromaticityPoint(0.7079f, 0.2920f),
    ChromaticityPoint(0.7140f, 0.2859f), ChromaticityPoint(0.7190f, 0.2810f), ChromaticityPoint(0.7243f, 0.2757f),
    ChromaticityPoint(0.7299f, 0.2701f), ChromaticityPoint(0.7347f, 0.2653f),
)

private fun evalQuadBezier(p0: ChromaticityPoint, p1: ChromaticityPoint, p2: ChromaticityPoint, t: Float): ChromaticityPoint {
    val u = 1f - t
    return ChromaticityPoint(u * u * p0.x + 2f * u * t * p1.x + t * t * p2.x, u * u * p0.y + 2f * u * t * p1.y + t * t * p2.y)
}

// Densified horseshoe outline shared across rendering, clipping, and hit-testing so visuals and input stay 1:1.
private val SmoothHorseshoeCurve: List<ChromaticityPoint> = buildList {
    if (BaseSpectralLocus.size < 3) { addAll(BaseSpectralLocus); return@buildList }
    add(BaseSpectralLocus.first())
    val steps = 10
    for (i in 1 until BaseSpectralLocus.lastIndex) {
        val prev = BaseSpectralLocus[i - 1]
        val ctrl = BaseSpectralLocus[i]
        val next = BaseSpectralLocus[i + 1]
        val startPt = if (i == 1) prev else ChromaticityPoint((prev.x + ctrl.x) * 0.5f, (prev.y + ctrl.y) * 0.5f)
        val endPt = if (i == BaseSpectralLocus.lastIndex - 1) next else ChromaticityPoint((ctrl.x + next.x) * 0.5f, (ctrl.y + next.y) * 0.5f)
        for (s in 1..steps) { add(evalQuadBezier(startPt, ctrl, endPt, s.toFloat() / steps)) }
    }
}

private fun ColorSpace.toPickerSpaceKey(): WideColorSpaceKey = when (this) {
    ColorSpaces.DisplayP3 -> WideColorSpaceKey.DISPLAY_P3
    ColorSpaces.ExtendedSrgb -> WideColorSpaceKey.EXTENDED_SRGB
    ColorSpaces.Bt2020Hlg -> WideColorSpaceKey.BT2020_HLG
    else -> WideColorSpaceKey.SRGB
}

// Extended sRGB can exceed sRGB primaries, so show BT.2020 as a wide reference gamut.
private fun WideColorSpaceKey.gamutRegion(): Pair<SpacePrimaries, Color> = when (this) {
    WideColorSpaceKey.SRGB -> SrgbPrimaries to Color(0xFF4FC3F7)
    WideColorSpaceKey.EXTENDED_SRGB -> Bt2020Primaries to Color(0xFFFFB74D)
    WideColorSpaceKey.DISPLAY_P3 -> DisplayP3Primaries to Color(0xFF81C784)
    WideColorSpaceKey.BT2020_HLG -> Bt2020Primaries to Color(0xFFE57373)
}

// Map x and y onto identical 0..0.90 square bounds so aspect ratio stays 1:1.
private fun xyToSquareOffset(xy: ChromaticityPoint, sidePx: Float): Offset {
    val pad = sidePx * HORSESHOE_PLOT_PADDING_FRACTION
    val plotSide = (sidePx - pad * 2f).coerceAtLeast(1f)
    val nx = (xy.x / CHROMATICITY_AXIS_MAX).coerceIn(0f, 1f)
    val ny = (xy.y / CHROMATICITY_AXIS_MAX).coerceIn(0f, 1f)
    return Offset(pad + nx * plotSide, sidePx - pad - ny * plotSide)
}

private fun squareOffsetToXy(pos: Offset, sidePx: Float): ChromaticityPoint {
    val pad = sidePx * HORSESHOE_PLOT_PADDING_FRACTION
    val plotSide = (sidePx - pad * 2f).coerceAtLeast(1f)
    val x = (((pos.x - pad) / plotSide) * CHROMATICITY_AXIS_MAX).coerceIn(0.002f, 0.898f)
    val y = (((sidePx - pad - pos.y) / plotSide) * CHROMATICITY_AXIS_MAX).coerceIn(0.002f, 0.898f)
    return ChromaticityPoint(x, y)
}

// Ray-casting point-in-polygon check against the horseshoe locus.
private fun isInsideHorseshoe(pt: ChromaticityPoint): Boolean {
    var inside = false
    var j = SmoothHorseshoeCurve.lastIndex
    for (i in SmoothHorseshoeCurve.indices) {
        val xi = SmoothHorseshoeCurve[i].x; val yi = SmoothHorseshoeCurve[i].y
        val xj = SmoothHorseshoeCurve[j].x; val yj = SmoothHorseshoeCurve[j].y
        val dy = yj - yi
        val safeDy = if (abs(dy) > 1e-6f) dy else 1e-6f
        if (((yi > pt.y) != (yj > pt.y)) && (pt.x < (xj - xi) * (pt.y - yi) / safeDy + xi)) inside = !inside
        j = i
    }
    return inside
}

private fun buildHorseshoePath(sidePx: Float): Path = Path().apply {
    SmoothHorseshoeCurve.forEachIndexed { idx, pt ->
        val p = xyToSquareOffset(pt, sidePx)
        if (idx == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
    }
    close()
}

private fun buildPrimariesPath(primaries: SpacePrimaries, sidePx: Float): Path = Path().apply {
    val pR = xyToSquareOffset(primaries.r, sidePx)
    val pG = xyToSquareOffset(primaries.g, sidePx)
    val pB = xyToSquareOffset(primaries.b, sidePx)
    moveTo(pR.x, pR.y); lineTo(pG.x, pG.y); lineTo(pB.x, pB.y); close()
}

// Converts (x, y, luminance) via CIE XYZ to target ColorSpace, allowing extended channels on Extended sRGB.
private fun xyLuminanceToColor(x: Float, y: Float, luminance: Float, spaceKey: WideColorSpaceKey, alpha: Float): Color {
    val safeY = y.coerceAtLeast(0.01f)
    val bigX = (x * luminance) / safeY
    val bigZ = ((1f - x - y).coerceAtLeast(0f) * luminance) / safeY
    val allowExtended = spaceKey == WideColorSpaceKey.EXTENDED_SRGB
    val minCh = if (allowExtended) -0.25f else 0f
    val maxCh = if (allowExtended) 1.5f else 1f
    val converted = Color(bigX, luminance, bigZ, alpha, ColorSpaces.CieXyz).convert(spaceKey.composeColorSpace)
    return Color(converted.red.coerceIn(minCh, maxCh), converted.green.coerceIn(minCh, maxCh), converted.blue.coerceIn(minCh, maxCh), alpha, spaceKey.composeColorSpace)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorWheelPie(selectedColor: Color, onColorChanged: (Color) -> Unit, modifier: Modifier = Modifier, wheelSize: Dp = 220.dp) {
    var activeSpace by remember { mutableStateOf(selectedColor.colorSpace.toPickerSpaceKey()) }
    // Guard LaunchedEffect so incoming colors in the same picker space do not re-run space synchronization.
    LaunchedEffect(selectedColor.colorSpace) { val mapped = selectedColor.colorSpace.toPickerSpaceKey(); if (mapped != activeSpace) activeSpace = mapped }
    // Keep chromX, chromY, and luminance independent of activeSpace so switching spaces (e.g. Display P3 -> Extended sRGB) preserves thumb coordinates.
    var chromX by remember { mutableFloatStateOf(D65_WHITE_X) }
    var chromY by remember { mutableFloatStateOf(D65_WHITE_Y) }
    var luminance by remember { mutableFloatStateOf(0.75f) }
    // Quantize luminance to 0.02 steps so slider drags reuse bitmaps instead of thrashing coroutines.
    val quantizedLum = remember(luminance) { (round(luminance / LUMINANCE_QUANTUM_STEP) * LUMINANCE_QUANTUM_STEP).coerceIn(MIN_LUMINANCE, MAX_LUMINANCE) }
    // Capture dynamic values through rememberUpdatedState so the long-lived awaitEachGesture loop never sees stale state.
    val latestLuminance by rememberUpdatedState(luminance)
    val latestOnColorChanged by rememberUpdatedState(onColorChanged)
    val latestSpace by rememberUpdatedState(activeSpace)
    val latestAlpha by rememberUpdatedState(selectedColor.alpha)
    fun emitInSpace(spaceKey: WideColorSpaceKey, x: Float, y: Float, lum: Float) {
        latestOnColorChanged(xyLuminanceToColor(x, y, lum, spaceKey, latestAlpha))
    }
    val horseshoeBitmap: ImageBitmap? by produceState<ImageBitmap?>(initialValue = null, activeSpace, quantizedLum) {
        value = withContext(Dispatchers.Default) {
            val res = HORSESHOE_BITMAP_RES
            val bmp = androidx.core.graphics.createBitmap(res, res, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(res * res)
            for (py in 0 until res) {
                for (px in 0 until res) {
                    val pt = squareOffsetToXy(Offset(px + 0.5f, py + 0.5f), res.toFloat())
                    if (isInsideHorseshoe(pt)) {
                        val c = xyLuminanceToColor(pt.x, pt.y, quantizedLum, activeSpace, 1f).convert(ColorSpaces.Srgb)
                        pixels[py * res + px] = (0xFF shl 24) or ((c.red.coerceIn(0f, 1f) * 255f).toInt() shl 16) or ((c.green.coerceIn(0f, 1f) * 255f).toInt() shl 8) or (c.blue.coerceIn(0f, 1f) * 255f).toInt()
                    }
                }
            }
            bmp.setPixels(pixels, 0, res, 0, 0, res, res)
            bmp.asImageBitmap()
        }
    }
    Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            WideColorSpaceKey.entries.forEach { spaceKey ->
                FilterChip(selected = activeSpace == spaceKey, onClick = { activeSpace = spaceKey; emitInSpace(spaceKey, chromX, chromY, luminance) }, label = { Text(spaceKey.label) })
            }
        }
        Canvas(modifier = Modifier.size(wheelSize).aspectRatio(1f).pointerInput(Unit) {
            fun handlePoint(pos: Offset) {
                val side = minOf(size.width.toFloat(), size.height.toFloat())
                val pt = squareOffsetToXy(pos, side)
                if (isInsideHorseshoe(pt)) { chromX = pt.x; chromY = pt.y; emitInSpace(latestSpace, chromX, chromY, latestLuminance) }
            }
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                handlePoint(down.position)
                var activeId = down.id
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == activeId } ?: event.changes.firstOrNull { it.pressed } ?: break
                    activeId = change.id
                    if (!change.pressed) break
                    if (change.positionChanged() || change.position != change.previousPosition) { change.consume(); handlePoint(change.position) }
                }
            }
        }) {
            val side = minOf(size.width, size.height)
            val horseshoePath = buildHorseshoePath(side)
            clipPath(horseshoePath) {
                horseshoeBitmap?.let { bmp -> drawImage(image = bmp, dstSize = IntSize(side.toInt().coerceAtLeast(1), side.toInt().coerceAtLeast(1)), filterQuality = FilterQuality.Medium) }
                val (primaries, accentColor) = activeSpace.gamutRegion()
                val gamutPath = buildPrimariesPath(primaries, side)
                drawPath(path = gamutPath, color = accentColor.copy(alpha = 0.16f))
                drawPath(path = gamutPath, color = accentColor.copy(alpha = 0.92f), style = Stroke(width = 2.dp.toPx()))
            }
            drawPath(path = horseshoePath, color = Color.White.copy(alpha = 0.75f), style = Stroke(width = 1.5.dp.toPx()))
            val d65 = xyToSquareOffset(ChromaticityPoint(D65_WHITE_X, D65_WHITE_Y), side)
            drawCircle(color = Color.White.copy(alpha = 0.85f), radius = 3.5.dp.toPx(), center = d65)
            val thumb = xyToSquareOffset(ChromaticityPoint(chromX, chromY), side)
            drawCircle(color = selectedColor, radius = 11.dp.toPx(), center = thumb)
            drawCircle(color = Color.White, radius = 11.dp.toPx(), center = thumb, style = Stroke(width = 2.5.dp.toPx()))
        }
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(text = "Luminance (${(luminance * 100).toInt()}%) · x=${"%.3f".format(chromX)} y=${"%.3f".format(chromY)}", style = MaterialTheme.typography.labelLarge)
            @OptIn(ExperimentalMaterial3Api::class)
            val lumSlider = rememberSliderState(luminance, 0, MIN_LUMINANCE..MAX_LUMINANCE)
            androidx.compose.runtime.LaunchedEffect(luminance) { lumSlider.value = luminance }
            @OptIn(ExperimentalMaterial3Api::class)
            Slider(state = lumSlider, onValueChange = { nextLum -> lumSlider.value = nextLum; luminance = nextLum; emitInSpace(activeSpace, chromX, chromY, nextLum) })
        }
    }
}
