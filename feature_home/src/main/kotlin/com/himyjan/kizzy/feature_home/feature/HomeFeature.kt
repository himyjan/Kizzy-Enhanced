/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * HomeFeature.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *****************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature

import androidx.annotation.DrawableRes
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.navigation.AppRoute

/**
 * Immutable UI model representing a single RPC card or action item on the Home screen.
 *
 * Marked [@Immutable] so Compose can skip recomposing unchanged cards when sibling
 * instances update or reorder.
 */
@Immutable
data class HomeFeature(
    val title: String,
    @param:DrawableRes val icon: Int,
    val route: AppRoute? = null,
    val isChecked: Boolean = false,
    val onClick: (AppRoute) -> Unit = {},
    val onCheckedChange: (Boolean) -> Unit = {},
    val showSwitch: Boolean = true,
    val shape: RoundedCornerShape = RoundedCornerShape(0.dp),
    val tooltipText: String = "",
    val featureDocsLink: String = "",
    val instanceId: String = "",
    val isDeletable: Boolean = false,
    val onDelete: () -> Unit = {},
    val isAddButton: Boolean = false,
    /** True while an RPC start/stop transition is in progress for this instance. */
    val isSwitching: Boolean = false,
)