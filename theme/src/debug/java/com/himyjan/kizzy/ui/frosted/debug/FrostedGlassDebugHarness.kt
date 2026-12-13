/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedGlassDebugHarness.kt is part of Kizzy (debug-only)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.ui.frosted.FrostedSurface
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassEnabled
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec
import com.himyjan.kizzy.ui.frosted.components.FrostedTopBanner

/**
 * Debug harness: high-contrast scrolling gradient cards under a frosted banner and a
 * floating live tuner. Scroll while dragging sliders to evaluate GPU cost and contrast.
 */
@Composable
fun FrostedGlassDebugHarness(
    modifier: Modifier = Modifier,
    debugState: FrostedDebugState = rememberFrostedDebugState(),
) {
    val frostedEnabled = LocalFrostedGlassEnabled.current
    val baseSpec = LocalFrostedGlassSpec.current
    val sampleGradients = remember {
        listOf(
            listOf(Color(0xFF1D4ED8), Color(0xFF06B6D4)),
            listOf(Color(0xFF9333EA), Color(0xFFEC4899)),
            listOf(Color(0xFFEA580C), Color(0xFFFACC15)),
            listOf(Color(0xFF059669), Color(0xFF34D399)),
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 92.dp, bottom = 260.dp, start = 16.dp, end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(20, key = { it }) { index ->
                val colors = sampleGradients[index % sampleGradients.size]
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(96.dp)
                        .background(brush = Brush.horizontalGradient(colors), shape = RoundedCornerShape(18.dp))
                        .padding(16.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(text = "Backdrop Sample #$index", style = MaterialTheme.typography.titleMedium, color = Color.White)
                }
            }
        }
        FrostedTopBanner(
            title = "Frosted Glass Debug Harness",
            subtitle = if (frostedEnabled) "Live tuning active" else "Fallback surface active",
            modifier = Modifier.align(Alignment.TopCenter),
        )
        FrostedSurface(
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp),
            shape = RoundedCornerShape(baseSpec.cornerRadius),
            blurRadiusPx = debugState.blurRadiusPx,
            surfaceAlpha = debugState.surfaceAlpha,
            borderAlpha = debugState.borderAlpha,
            enabled = frostedEnabled,
        ) {
            FrostedDebugControlPanel(state = debugState)
        }
    }
}
