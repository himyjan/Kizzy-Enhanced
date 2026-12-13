/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedDialog.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.components

import android.view.Window
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.himyjan.kizzy.ui.frosted.FrostedSurface
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassEnabled
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec

/** Host [Window] of a Compose Dialog, used to keep window chrome transparent. */
@Composable
private fun rememberHostingWindow(): Window? {
    val view = LocalView.current
    return (view.parent as? DialogWindowProvider)?.window
}

/**
 * Frosted-glass Material 3 Dialog in its own window.
 *
 * A separate window cannot sample the host activity's RenderNode tree, so the default solid
 * background is cleared in a [SideEffect] and only [FrostedSurface] defines the glass edge.
 * When frosted glass is disabled we restore a normal dim so the dialog still reads clearly.
 */
@Composable
fun FrostedDialog(
    onDismissRequest: () -> Unit,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    confirmText: String = "Confirm",
    dismissText: String = "Cancel",
    onConfirm: () -> Unit,
) {
    val frostedEnabled = LocalFrostedGlassEnabled.current
    val spec = LocalFrostedGlassSpec.current

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        val window = rememberHostingWindow()
        SideEffect {
            window?.apply {
                if (frostedEnabled) {
                    setBackgroundDrawableResource(android.R.color.transparent)
                    setDimAmount(0.20f)
                } else {
                    setDimAmount(0.45f)
                }
            }
        }
        FrostedSurface(
            modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp),
            shape = RoundedCornerShape(spec.cornerRadius),
            blurRadiusPx = spec.blurRadiusPx,
            surfaceAlpha = spec.surfaceAlpha,
            borderAlpha = spec.borderAlpha,
            enabled = frostedEnabled,
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text(text = title, style = MaterialTheme.typography.titleLarge)
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 12.dp, bottom = 20.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    OutlinedButton(onClick = onDismissRequest) { Text(dismissText) }
                    Spacer(modifier = Modifier.width(12.dp))
                    Button(onClick = onConfirm) { Text(confirmText) }
                }
            }
        }
    }
}
