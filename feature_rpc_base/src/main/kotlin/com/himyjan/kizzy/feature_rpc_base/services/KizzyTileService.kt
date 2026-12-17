/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * KizzyTileService.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_rpc_base.services

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R

class KizzyTileService : TileService() {

    private val rpcManager: RpcManager by lazy { RpcManager.getInstance(this) }

    private fun startRpcService(serviceClass: Class<*>) {
        val intent = Intent(this, serviceClass)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    override fun onClick() {
        super.onClick()
        val ctx = this
        when (qsTile.state) {
            Tile.STATE_ACTIVE -> {
                // Stop all RPC instances via RpcManager (single source of truth).
                rpcManager.stopAllRpcServices()
                Toast.makeText(ctx, getString(R.string.stop_rpc_toast), Toast.LENGTH_SHORT).show()
            }
            Tile.STATE_INACTIVE -> {
                if (!isLocked) {
                    showDialog(createRpcChoosingDialog(ctx))
                } else {
                    val intent = Intent(ctx, DialogActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val pendingIntent = android.app.PendingIntent.getActivity(
                            ctx,
                            0,
                            intent,
                            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                        )
                        startActivityAndCollapse(pendingIntent)
                    } else {
                        @Suppress("DEPRECATION")
                        @SuppressLint("StartActivityAndCollapseDeprecated")
                        startActivityAndCollapse(intent)
                    }
                }
            }
            else -> {}
        }
        updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        tileAdded.value = true
    }

    private fun createRpcChoosingDialog(ctx: Context): Dialog {
        val rpc = arrayOf(
            getString(R.string.media_rpc),
            getString(R.string.manual_rpc),
            getString(R.string.custom_rpc)
        )
        return MaterialAlertDialogBuilder(
            ContextThemeWrapper(ctx, com.himyjan.kizzy.feature_rpc_base.R.style.MyTileDialogTheme)
        )
            .setTitle(getString(R.string.choose_rpc))
            .setSingleChoiceItems(rpc, -1) { dialog, which ->
                // The dialog labels are Media / Manual / Custom — option 2 must start
                // CustomRpcService, not AppDetectionRpcService (which is unavailable on
                // the Play flavor and has its own settings screen).
                val instanceId = when (which) {
                    0 -> {
                        startRpcService(MediaRpcService::class.java)
                        "media_rpc"
                    }
                    1 -> {
                        startRpcService(ManualRpcService::class.java)
                        "manual_rpc"
                    }
                    2 -> {
                        startRpcService(CustomRpcService::class.java)
                        "custom_rpc"
                    }
                    else -> ""
                }
                if (instanceId.isNotEmpty()) {
                    val rpcType = when (which) {
                        0 -> RpcType.MediaRpc
                        1 -> RpcType.ManualRpc
                        else -> RpcType.CustomRpc
                    }
                    rpcManager.switchToInstance(
                        instanceId = instanceId,
                        rpcType = rpcType,
                    )
                    Toast.makeText(ctx, getString(R.string.start_media_rpc_toast), Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }
            .create()
    }

    /** Refresh tile state from [RpcManager.activeInstances] so it never shows stale play/stop state. */
    private fun updateTile() {
        val hasToken = Prefs[Prefs.GATEWAY_USER_TOKEN, ""].isNotBlank() ||
            Prefs[Prefs.TOKEN, ""].isNotBlank() ||
            Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isNotBlank()
        if (!hasToken) {
            qsTile.state = Tile.STATE_UNAVAILABLE
            qsTile.updateTile()
            return
        }
        val runningRpcTypes = rpcManager.activeRpc.value
        val isRunning = runningRpcTypes.isNotEmpty()
        when (isRunning) {
            true -> {
                qsTile.state = Tile.STATE_ACTIVE
                qsTile.icon = Icon.createWithResource(this, R.drawable.ic_tile_stop)
                if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                    qsTile.subtitle = getSubtitle(runningRpcTypes)
                }
            }
            false -> {
                qsTile.state = Tile.STATE_INACTIVE
                qsTile.icon = Icon.createWithResource(this, R.drawable.ic_tile_play)
                if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                    qsTile.subtitle = getString(R.string.state_off)
                }
            }
        }
        qsTile.updateTile()
    }

    private fun getSubtitle(runningTypes: Set<RpcType>): String {
        return when {
            RpcType.MediaRpc in runningTypes -> getString(R.string.media_rpc)
            RpcType.CustomRpc in runningTypes -> getString(R.string.custom_rpc)
            RpcType.AppDetectionRpc in runningTypes -> getString(R.string.app_detection_rpc)
            RpcType.ManualRpc in runningTypes -> getString(R.string.manual_rpc)
            else -> getString(R.string.state_off)
        }
    }

    companion object {
        val tileAdded = androidx.compose.runtime.mutableStateOf(false)
    }
}
