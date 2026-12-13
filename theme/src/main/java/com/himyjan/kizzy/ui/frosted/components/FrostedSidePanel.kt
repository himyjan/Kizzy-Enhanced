/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedSidePanel.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.ui.frosted.FrostedSurface
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassEnabled
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec

/**
 * Frosted-glass side panel / navigation drawer / side sheet.
 *
 * Large-area panels keep a lower blur radius for smooth slide animations, and content is
 * inset by both status- and navigation-bar insets so glass spans the edge while interactive
 * content stays clear of system chrome.
 */
@Composable
fun FrostedSidePanel(
    modifier: Modifier = Modifier,
    width: Dp = 300.dp,
    shape: Shape = RoundedCornerShape(
        topEnd = LocalFrostedGlassSpec.current.cornerRadius,
        bottomEnd = LocalFrostedGlassSpec.current.cornerRadius,
    ),
    containerColor: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    content: @Composable () -> Unit,
) {
    val frostedEnabled = LocalFrostedGlassEnabled.current
    val spec = LocalFrostedGlassSpec.current

    FrostedSurface(
        modifier = modifier.fillMaxHeight().width(width),
        shape = shape,
        blurRadiusPx = spec.blurRadiusPx,
        surfaceAlpha = spec.surfaceAlpha,
        borderAlpha = spec.borderAlpha,
        containerColor = containerColor,
        contentColor = contentColor,
        enabled = frostedEnabled,
    ) {
        Box(
            modifier = Modifier
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(16.dp),
        ) {
            content()
        }
    }
}
