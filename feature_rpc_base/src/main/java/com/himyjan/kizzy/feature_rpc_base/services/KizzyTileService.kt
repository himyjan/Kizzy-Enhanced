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
import androidx.compose.runtime.mutableStateOf
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R

class KizzyTileService : TileService() {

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
                Prefs[Prefs.ACTIVE_RPC_TYPE] = ""
                Prefs[Prefs.MEDIA_RPC_ENABLED] = false
                ctx.stopService(Intent(ctx, AppDetectionRpcService::class.java))
                ctx.stopService(Intent(ctx, MediaRpcService::class.java))
                ctx.stopService(Intent(ctx, ManualRpcService::class.java))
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
                when (which) {
                    0 -> {
                        startRpcService(MediaRpcService::class.java)
                        Toast.makeText(ctx, getString(R.string.start_media_rpc_toast), Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        startRpcService(ManualRpcService::class.java)
                        Toast.makeText(ctx, getString(R.string.start_manual_rpc_toast), Toast.LENGTH_SHORT).show()
                    }
                    2 -> {
                        startRpcService(AppDetectionRpcService::class.java)
                        Toast.makeText(ctx, getString(R.string.start_custom_rpc_toast), Toast.LENGTH_SHORT).show()
                    }
                }
                dialog.dismiss()
            }
            .create()
    }

    private fun updateTile() {
        if (Prefs[Prefs.TOKEN, ""].isEmpty()) {
            qsTile.state = Tile.STATE_UNAVAILABLE
            qsTile.updateTile()
            return
        }
        when (AppUtils.appDetectionRunning() || AppUtils.mediaRpcRunning() || AppUtils.manualRpcRunning()) {
            true -> {
                qsTile.state = Tile.STATE_ACTIVE
                qsTile.icon = Icon.createWithResource(this, R.drawable.ic_tile_stop)
                if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                    qsTile.subtitle = getSubtitle()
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

    private fun getSubtitle(): String {
        return when {
            AppUtils.mediaRpcRunning() -> getString(R.string.media_rpc)
            AppUtils.customRpcRunning() -> getString(R.string.custom_rpc)
            AppUtils.appDetectionRunning() -> getString(R.string.app_detection_rpc)
            else -> getString(R.string.manual_rpc)
        }
    }

    companion object {
        val tileAdded = mutableStateOf(false)
    }
}