/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * BottomSheet.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_custom_rpc.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.feature_custom_rpc.UiEvent
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.SheetItem
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.frosted.FrostedGlassSpec
import com.himyjan.kizzy.ui.frosted.FrostedSurface
import com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec
import com.himyjan.kizzy.ui.theme.LocalFrostedGlassEnabled
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BottomSheet(
    onEvent: (UiEvent.SheetEvent) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val state = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    val frostedEnabled = LocalFrostedGlassEnabled.current
    val frostedSpec = LocalFrostedGlassSpec.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        containerColor = if (frostedEnabled) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerLow,
        scrimColor = if (frostedEnabled) Color.Black.copy(alpha = 0.18f) else BottomSheetDefaults.ScrimColor,
    ) {
        if (frostedEnabled) {
            FrostedSurface(
                shape = RoundedCornerShape(topStart = frostedSpec.cornerRadius, topEnd = frostedSpec.cornerRadius),
                blurRadiusPx = frostedSpec.blurRadiusPx,
                surfaceAlpha = frostedSpec.surfaceAlpha,
                borderAlpha = frostedSpec.borderAlpha,
            ) {
                BottomSheetContent(frostedSpec, state, scope, onDismiss, onEvent)
            }
        } else {
            BottomSheetContent(frostedSpec, state, scope, onDismiss, onEvent)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BottomSheetContent(
    spec: FrostedGlassSpec,
    state: SheetState,
    scope: CoroutineScope,
    onDismiss: () -> Unit,
    onEvent: (UiEvent.SheetEvent) -> Unit,
) {
    fun dismissAndRun(action: () -> Unit) {
        scope.launch {
            state.hide()
        }.invokeOnCompletion {
            if (!state.isVisible) {
                onDismiss()
                action()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SheetItem(
            title = stringResource(id = R.string.load_config),
            icon = ImageVector.vectorResource(R.drawable.ic_edit),
            onClick = { dismissAndRun { onEvent(UiEvent.SheetEvent.TriggerLoadDialog) } },
        )
        SheetItem(
            title = stringResource(id = R.string.save_config),
            icon = ImageVector.vectorResource(R.drawable.ic_check),
            onClick = { dismissAndRun { onEvent(UiEvent.SheetEvent.TriggerSaveDialog) } },
        )
        SheetItem(
            title = stringResource(id = R.string.delete_configs),
            icon = ImageVector.vectorResource(R.drawable.ic_delete_forever),
            onClick = { dismissAndRun { onEvent(UiEvent.SheetEvent.TriggerDeleteDialog) } },
        )
    }
}
