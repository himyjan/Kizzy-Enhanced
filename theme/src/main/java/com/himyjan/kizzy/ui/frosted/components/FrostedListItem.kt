/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedListItem.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.ui.frosted.FrostedSurface
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassEnabled

/**
 * Frosted-glass row/card for LazyColumn/LazyRow items.
 *
 * Performance: each frosted row adds backdrop sampling during flings, so reserve this for
 * featured/selected/key cards rather than every plain row in a long feed. Blur defaults to a
 * modest 20f and derived colors are memoized inside [FrostedSurface] to avoid per-frame
 * allocations. Pass only the item's own data + explicit `selected` flag so recomposition
 * stays scoped to the toggled row.
 */
@Composable
fun FrostedListItem(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    selected: Boolean = false,
    shape: Shape = RoundedCornerShape(16.dp),
    blurRadiusPx: Float = 20f,
    surfaceAlpha: Float = if (selected) 0.68f else 0.54f,
    borderAlpha: Float = if (selected) 0.28f else 0.14f,
    borderWidth: Dp = if (selected) 1.5.dp else 1.dp,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    contentAlignment: Alignment = Alignment.CenterStart,
    content: @Composable BoxScope.() -> Unit,
) {
    val frostedEnabled = LocalFrostedGlassEnabled.current
    val clickModifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier

    FrostedSurface(
        modifier = modifier.fillMaxWidth().then(clickModifier),
        shape = shape,
        blurRadiusPx = blurRadiusPx,
        surfaceAlpha = surfaceAlpha,
        borderAlpha = borderAlpha,
        borderWidth = borderWidth,
        containerColor = containerColor,
        contentColor = contentColor,
        enabled = frostedEnabled,
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = contentAlignment,
            content = content,
        )
    }
}
