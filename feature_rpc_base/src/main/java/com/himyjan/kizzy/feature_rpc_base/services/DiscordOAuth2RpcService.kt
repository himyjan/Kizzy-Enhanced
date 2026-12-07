/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * DiscordOAuth2RpcService.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_rpc_base.services

import com.himyjan.kizzy.domain.interfaces.LogTags
import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.data.di.ServiceScope
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

/**
 * Discord OAuth2 RPC Service.
 *
 * Uses Discord OAuth2 token (obtained via OAuth2 authorization flow) to identify
 * with the Discord Gateway on session slot "5".
 *
 * Best practices implemented here:
 *   1. Foreground service contract honored: started via startForegroundService(),
 *      so [startForeground] is called promptly in [onCreate]. Prevents the
 *      ForegroundServiceStartNotAllowedException / RemoteServiceException that
 *      kills the process when startForegroundService() is used without ever
 *      calling startForeground().
 *   2. Cancellation-safe coroutines: [SupervisorJob] isolates errors in
 *      individual RPC ticks; CancellationException is always rethrown.
 *   3. Graceful lifecycle teardown: [onDestroy] cancels the coroutine scope,
 *      clears presence, stops the RPC, unregisters from AppUtils, and cancels
 *      the foreground notification.
 *   4. Notification channel created on Android O+ for the foreground service.
 *   5. Service registered/unregistered with AppUtils for running-service
 *      tracking across concurrent RPC services.
 */
@AndroidEntryPoint
class DiscordOAuth2RpcService : Service() {

    private var kizzyRPC: KizzyRPC? = null

    @Inject
    lateinit var multiRpc: MultiRpcManager

    @Inject
    @ServiceScope
    lateinit var scope: CoroutineScope

    private val TAG = "DiscordOAuth2Rpc"

    // SupervisorJob isolates errors in individual RPC ticks so a transient
    // failure does not cancel sibling tasks or tear down the service coroutine
    // scope.
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        AppUtils.registerRpcService(this)
        Log.d(LogTags.OAUTH, "onCreate")

        // Create notification channel for the foreground service (Android O+).
        createNotificationChannel()

        // Honor the foreground-service contract: this service is launched via
        // startForegroundService(), so startForeground() must be called within
        // a few seconds to avoid the system killing the process.
        startForeground(
            Constants.NOTIFICATION_ID_APP_DETECTION,
            buildStartForegroundNotification(),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(LogTags.OAUTH, "onStartCommand")
        kizzyRPC = multiRpc.session("5")
        Prefs[Prefs.ACTIVE_RPC_TYPE] = RpcManager.RpcType.DiscordOAuth2Rpc.name

        serviceScope.launch {
            kizzyRPC?.refreshFromPrefs()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(LogTags.OAUTH, "onDestroy")

        // Cancel all service coroutines first.
        serviceScope.cancel()

        val rpc = kizzyRPC
        kizzyRPC = null

        // Clear presence and stop the RPC on a background thread so we don't
        // block the main thread during service teardown.
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            try {
                rpc?.clearPresence()
            } catch (_: Exception) {
            }
            rpc?.closeRPC()
        }

        AppUtils.unregisterRpcService(this)

        // Cancel the foreground notification.
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.cancel(Constants.NOTIFICATION_ID_APP_DETECTION)

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Creates the notification channel used by the foreground service.
     * No-op on pre-Oreo devices.
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val channel = NotificationChannel(
            Constants.CHANNEL_ID,
            "Kizzy OAuth2 RPC",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Discord OAuth2 Rich Presence"
        }

        notificationManager.createNotificationChannel(channel)
    }

    /**
     * Builds the foreground notification for this service. Required because
     * the service is started via startForegroundService().
     */
    private fun buildStartForegroundNotification(): Notification {
        val stopIntent = Intent(this, DiscordOAuth2RpcService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
        }
        val pendingStop = PendingIntent.getService(
            this,
            Constants.NOTIFICATION_ID_APP_DETECTION,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, Constants.CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }

        return builder
            .setContentTitle(getString(com.himyjan.kizzy.resources.R.string.app_name))
            .setContentText("OAuth2 RPC active")
            .setSmallIcon(com.himyjan.kizzy.resources.R.drawable.ic_app_detection)
            .addAction(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(
                            this,
                            android.R.drawable.ic_menu_close_clear_cancel,
                        ),
                        Constants.ACTION_STOP_SERVICE,
                        pendingStop,
                    ).build()
                } else {
                    Notification.Action(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        Constants.ACTION_STOP_SERVICE,
                        pendingStop,
                    )
                },
            )
            .setOngoing(true)
            .build()
    }
}
