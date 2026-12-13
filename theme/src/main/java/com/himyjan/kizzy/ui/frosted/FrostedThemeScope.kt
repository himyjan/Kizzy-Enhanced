/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedThemeScope.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider

/**
 * Provides a role-specific spec to a subtree so every descendant frosted surface reads the
 * right dials directly from [LocalFrostedGlassSpec]. Wrap a drawer, dialog, or sheet in this
 * scope when you want the role preset without passing explicit parameters everywhere.
 */
@Composable
fun FrostedRoleScope(
    role: FrostedRole,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val roleSpec = frostedSpecForRole(role = role, darkTheme = darkTheme)
    CompositionLocalProvider(
        LocalFrostedGlassSpec provides roleSpec,
        content = content,
    )
}

/**
 * Optional master toggle scope. Used primarily by debug/test hosts to flip frosted glass
 * without touching persistence; production provides this once at the app root.
 */
@Composable
fun FrostedEnabledScope(
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalFrostedGlassEnabled provides enabled,
        content = content,
    )
}
