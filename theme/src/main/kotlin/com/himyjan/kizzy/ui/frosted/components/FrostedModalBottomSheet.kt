/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedModalBottomSheet.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.ui.frosted.FrostedSurface
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassEnabled
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec

/**
 * Frosted-glass Material 3 ModalBottomSheet.
 *
 * ModalBottomSheet renders in its own window with a solid container color. When frosted glass
 * is enabled we set that to [Color.Transparent] so only [FrostedSurface] paints the glass, and
 * lower the scrim so scrolling content stays visible behind the blur. Disabled falls back to
 * the standard Material surface and scrim.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FrostedModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    @Suppress("DEPRECATION")
    sheetState: SheetState = rememberModalBottomSheetState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val frostedEnabled = LocalFrostedGlassEnabled.current
    val spec = LocalFrostedGlassSpec.current
    val sheetShape = RoundedCornerShape(topStart = spec.cornerRadius, topEnd = spec.cornerRadius)

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
        shape = sheetShape,
        containerColor = if (frostedEnabled) Color.Transparent else MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        scrimColor = if (frostedEnabled) {
            Color.Black.copy(alpha = 0.18f)
        } else {
            MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f)
        },
        dragHandle = { FrostedSheetDragHandle() },
    ) {
        FrostedSurface(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
            shape = sheetShape,
            blurRadiusPx = spec.blurRadiusPx,
            surfaceAlpha = spec.surfaceAlpha,
            borderAlpha = spec.borderAlpha,
            enabled = frostedEnabled,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun FrostedSheetDragHandle() {
    Box(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 36.dp, height = 4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f)),
        )
    }
}
