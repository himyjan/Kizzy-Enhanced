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
import android.util.Log
import android.widget.Toast
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.feature_rpc_base.BuildConfig
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.resources.R

/**
 * Trampoline activity handling launcher app shortcuts to start or stop RPC foreground services.
 */
class ShortcutsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        }
        try {
            handleShortcut()
        } finally {
            if (!isFinishing) {
                finish()
            }
        }
    }

    private fun startRpcService(serviceClass: Class<*>) {
        val intent = Intent(this, serviceClass)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            // Android 12+ can throw ForegroundServiceStartNotAllowedException if launched
            // from a restricted background state.
            Log.w(LogTags.APP_DETECTION, "Failed to start ${serviceClass.simpleName} from shortcut: ${e.message}")
        }
    }

    private fun requestStopService(serviceClass: Class<*>) {
        val stopIntent = Intent(this, serviceClass).apply {
            action = Constants.ACTION_STOP_SERVICE
        }
        try {
            // Prefer explicit stop action first so services can clear presence and cancel
            // WorkManager recovery; fall back to stopService if needed.
            if (startService(stopIntent) == null) {
                stopService(Intent(this, serviceClass))
            }
        } catch (_: Exception) {
            try {
                stopService(Intent(this, serviceClass))
            } catch (_: Exception) {
            }
        }
    }

    private fun stopOtherRpcServices(except: Class<*>? = null) {
        val allServices = listOf(
            AppDetectionRpcService::class.java,
            MediaRpcService::class.java,
            ManualRpcService::class.java,
            CustomRpcService::class.java,
            DiscordOAuth2RpcService::class.java,
        )
        allServices
            .filter { it != except }
            .forEach(::requestStopService)
    }

    private fun handleShortcut() {
        when (intent?.action) {
            Intents.START_APP_DETECTION_SHORTCUT -> {
                if (!BuildConfig.ENABLE_APP_DETECTION) {
                    Toast.makeText(
                        this,
                        R.string.app_detection_rpc_unavailable_play,
                        Toast.LENGTH_SHORT,
                    ).show()
                    return
                }
                stopOtherRpcServices(except = AppDetectionRpcService::class.java)
                startRpcService(AppDetectionRpcService::class.java)
                Toast.makeText(
                    this,
                    getString(R.string.start_app_detection_rpc_toast),
                    Toast.LENGTH_SHORT,
                ).show()
            }

            Intents.START_MEDIA_RPC_SHORTCUT -> {
                stopOtherRpcServices(except = MediaRpcService::class.java)
                startRpcService(MediaRpcService::class.java)
                Toast.makeText(
                    this,
                    getString(R.string.start_media_rpc_toast),
                    Toast.LENGTH_SHORT,
                ).show()
            }

            Intents.START_MANUAL_RPC_SHORTCUT -> {
                stopOtherRpcServices(except = ManualRpcService::class.java)
                startRpcService(ManualRpcService::class.java)
                Toast.makeText(
                    this,
                    getString(R.string.start_manual_rpc_toast),
                    Toast.LENGTH_SHORT,
                ).show()
            }

            Intents.STOP_RPC -> {
                stopOtherRpcServices(except = null)
                Toast.makeText(
                    this,
                    getString(R.string.stop_rpc_toast),
                    Toast.LENGTH_SHORT,
                ).show()
            }

            else -> Unit
        }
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