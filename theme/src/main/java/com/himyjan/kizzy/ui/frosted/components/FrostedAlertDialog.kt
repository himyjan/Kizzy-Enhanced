/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedAlertDialog.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassEnabled
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec

/**
 * Drop-in frosted replacement for Material3 [AlertDialog] with a matching signature, so
 * existing call sites only need an import change.
 *
 * When frosted glass is enabled (from [LocalFrostedGlassEnabled]) the container uses a
 * translucent tint with zero tonal elevation and a subtle caught-light glass rim. When off,
 * it delegates to the standard Material3 dialog with default container/elevation unchanged.
 */
@Composable
fun FrostedAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
    iconContentColor: Color = AlertDialogDefaults.iconContentColor,
    titleContentColor: Color = AlertDialogDefaults.titleContentColor,
    textContentColor: Color = AlertDialogDefaults.textContentColor,
    tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    properties: DialogProperties = DialogProperties(),
    frostedEnabled: Boolean = LocalFrostedGlassEnabled.current,
    frostedAlpha: Float = LocalFrostedGlassSpec.current.surfaceAlpha,
) {
    val effectiveContainerColor = if (frostedEnabled) {
        containerColor.copy(alpha = frostedAlpha.coerceIn(0.15f, 0.98f))
    } else {
        containerColor
    }
    val effectiveTonalElevation = if (frostedEnabled) 0.dp else tonalElevation

    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier
            .clip(shape)
            .then(
                if (frostedEnabled) {
                    Modifier.border(
                        width = 1.dp,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.24f),
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                            ),
                        ),
                        shape = shape,
                    )
                } else {
                    Modifier
                },
            ),
        dismissButton = dismissButton,
        icon = icon,
        title = title,
        text = text?.let { innerText ->
            {
                if (frostedEnabled) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.35f))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        innerText()
                    }
                } else {
                    innerText()
                }
            }
        },
        shape = shape,
        containerColor = effectiveContainerColor,
        iconContentColor = iconContentColor,
        titleContentColor = titleContentColor,
        textContentColor = textContentColor,
        tonalElevation = effectiveTonalElevation,
        properties = properties,
    )
}
