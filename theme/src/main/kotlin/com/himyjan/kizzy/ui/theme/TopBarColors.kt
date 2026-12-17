package com.himyjan.kizzy.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Top app bars default to opaque `surface`/`surfaceContainer`, which hides a custom
 * background image. Use this for screen-level bars so they become transparent when
 * a background is active and keep the normal Material 3 colors otherwise.
 * Dialogs and popups should not use it — they stay opaque by design.
 */
@Composable
fun screenTopAppBarColors(): TopAppBarColors {
    val transparent = LocalHasThemeBackground.current
    return TopAppBarDefaults.topAppBarColors(
        containerColor = if (transparent) Color.Transparent else MaterialTheme.colorScheme.surface,
        scrolledContainerColor = if (transparent) {
            Color.Transparent
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
    )
}
