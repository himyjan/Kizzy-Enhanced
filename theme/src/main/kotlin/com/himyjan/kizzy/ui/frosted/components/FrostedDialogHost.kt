/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedDialogHost.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted.components

import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.himyjan.kizzy.ui.frosted.FrostedSurface
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassEnabled
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec

/** Returns the hosting [Window] of a Compose Dialog, or null outside a dialog. */
@Composable
private fun dialogWindow(): Window? {
    val view = LocalView.current
    return (view.parent as? DialogWindowProvider)?.window
}

/**
 * Frosted drop-in for a plain Compose [Dialog]. Clears the dialog window background when
 * frosted glass is enabled so the glass surface is the only visible boundary, and wraps
 * content in [FrostedSurface]. Falls back to a plain Dialog with transparent window when off.
 */
@Composable
fun FrostedDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    properties: DialogProperties = DialogProperties(usePlatformDefaultWidth = false),
    shape: Shape? = null,
    content: @Composable () -> Unit,
) {
    val frostedEnabled = LocalFrostedGlassEnabled.current
    val spec = LocalFrostedGlassSpec.current
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        val window = dialogWindow()
        SideEffect {
            window?.setBackgroundDrawableResource(android.R.color.transparent)
        }
        if (shape != null && frostedEnabled) {
            FrostedSurface(modifier = modifier, shape = shape, content = content)
        } else {
            content()
        }
    }
}
