/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ShortcutsActivity.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_rpc_base.services

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.himyjan.kizzy.feature_rpc_base.BuildConfig
import com.himyjan.kizzy.resources.R

class ShortcutsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        }
        handleShortcut()
    }

    private fun startRpcService(serviceClass: Class<*>) {
        val intent = Intent(this, serviceClass)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopAllRpcServices() {
        stopService(Intent(this, AppDetectionRpcService::class.java))
        stopService(Intent(this, MediaRpcService::class.java))
        stopService(Intent(this, ManualRpcService::class.java))
    }

    private fun handleShortcut() {
        when (intent?.action) {
            Intents.START_APP_DETECTION_SHORTCUT -> {
                if (!BuildConfig.ENABLE_APP_DETECTION) {
                    Toast.makeText(
                        this, R.string.app_detection_rpc_unavailable_play, Toast.LENGTH_SHORT
                    ).show()
                    finish()
                    return
                }
                stopAllRpcServices()
                startRpcService(AppDetectionRpcService::class.java)
                Toast.makeText(
                    this, getString(R.string.start_app_detection_rpc_toast), Toast.LENGTH_SHORT
                ).show()
            }

            Intents.START_MEDIA_RPC_SHORTCUT -> {
                stopAllRpcServices()
                startRpcService(MediaRpcService::class.java)
                Toast.makeText(
                    this, getString(R.string.start_media_rpc_toast), Toast.LENGTH_SHORT
                ).show()
            }

            Intents.START_MANUAL_RPC_SHORTCUT -> {
                stopAllRpcServices()
                startRpcService(ManualRpcService::class.java)
                Toast.makeText(
                    this, getString(R.string.start_manual_rpc_toast), Toast.LENGTH_SHORT
                ).show()
            }

            Intents.STOP_RPC -> {
                stopAllRpcServices()
                Toast.makeText(this, getString(R.string.stop_rpc_toast), Toast.LENGTH_SHORT)
                    .show()
            }

            else -> Unit
        }

        finish()
    }

    companion object {
        object Intents {
            const val START_APP_DETECTION_SHORTCUT = "com.himyjan.kizzy.intent.action.START_APP_DETECTION"
            const val START_MEDIA_RPC_SHORTCUT = "com.himyjan.kizzy.intent.action.START_MEDIA_RPC"
            const val START_MANUAL_RPC_SHORTCUT = "com.himyjan.kizzy.intent.action.START_MANUAL_RPC"
            const val STOP_RPC = "com.himyjan.kizzy.intent.action.STOP_RPC"
        }
    }
}