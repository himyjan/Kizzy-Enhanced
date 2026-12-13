/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * PreviewDialog.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_custom_rpc.components.sheet
import androidx.compose.ui.graphics.vector.ImageVector
import com.himyjan.kizzy.resources.R
import androidx.compose.ui.res.vectorResource

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.ui.frosted.components.FrostedDialog
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.domain.model.user.User
import com.himyjan.kizzy.feature_profile.ui.component.ProfileCard

@Composable
fun PreviewDialog(
    user: User,
    rpc: RpcConfig? = null,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    FrostedDialog(onDismissRequest = {
        onDismiss()
    }) {
        ProfileCard(
            user = user,
            padding = 0.dp,
            rpcConfigs = rpc?.let { listOf(it) } ?: emptyList(),
            type = rpc?.type.getType(rpc?.name),
            showTs = !rpc?.timestampsStart.isNullOrEmpty() || !rpc?.timestampsStop.isNullOrEmpty(),
        )
    }
}

@Composable
private fun String?.getType(name: String?): String {
    val type: Int = try {
        if (!this.isNullOrEmpty()) this.toDouble().toInt()
        else 0
    } catch (ex: NumberFormatException) {
        0
    }
    return when (type) {
        1 -> stringResource(R.string.activity_streaming_title, name.orEmpty())
        2 -> stringResource(R.string.activity_listening_title, name.orEmpty())
        3 -> stringResource(R.string.activity_watching_title, name.orEmpty())
        4 -> ""
        5 -> stringResource(R.string.activity_competiting_title, name.orEmpty())
        else -> stringResource(R.string.activity_playing_title)
    }
}
