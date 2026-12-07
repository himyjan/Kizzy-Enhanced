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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.himyjan.kizzy.data.di.ServiceScope
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.preference.Prefs
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Discord OAuth2 RPC Service.
 *
 * Uses a Discord OAuth2 token to drive a Gateway presence session on slot "5".
 *
 * Key lifecycle practices:
 * 1. Calls [startForeground] promptly in [onCreate] after creating the notification
 *    channel so services started via startForegroundService() satisfy the system contract.
 * 2. Uses [NotificationCompat] and [IconCompat] to avoid manual SDK version branches
 *    when building notifications and action buttons.
 * 3. Uses a [SupervisorJob] for service-scoped coroutines and always rethrows
 *    [CancellationException] in suspending blocks.
 * 4. Tears down coroutine scopes, clears RPC presence safely, unregisters from
 *    [AppUtils], and cancels the foreground notification in [onDestroy].
 */
@AndroidEntryPoint
class DiscordOAuth2RpcService : Service() {

    private var kizzyRPC: KizzyRPC? = null

    @Inject
    lateinit var multiRpc: MultiRpcManager

    // Injected service scope available if needed for Hilt-managed background work.
    @Inject
    @ServiceScope
    lateinit var scope: CoroutineScope

    // SupervisorJob prevents a failure in one task from cancelling sibling tasks
    // inside this service scope.
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    // Dedicated scope for teardown cleanup so onDestroy() does not leak an unowned scope.
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AppUtils.registerRpcService(this)
        Log.d(LogTags.OAUTH, "onCreate")

        // Ensure the channel exists before startForeground() on Android 8.0+ (API 26+).
        createNotificationChannel()

        // Fulfill startForegroundService() contract immediately on startup.
        startForeground(
            Constants.NOTIFICATION_ID_OAUTH2_RPC,
            buildStartForegroundNotification(),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(LogTags.OAUTH, "onStartCommand")

        // Allow stopping the service directly from the notification action intent.
        if (intent?.action == Constants.ACTION_STOP_SERVICE) {
            // Best practice: remove the foreground notification before stopping.
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val session = multiRpc.session("5")
        kizzyRPC = session
        Prefs[Prefs.ACTIVE_RPC_TYPE] = RpcManager.RpcType.DiscordOAuth2Rpc.name

        serviceScope.launch {
            try {
                // session() is nullable when no credential is configured.
                session?.refreshFromPrefs()
            } catch (e: CancellationException) {
                // Always propagate coroutine cancellation rather than swallowing it.
                throw e
            } catch (e: Exception) {
                Log.w(LogTags.OAUTH, "Failed to refresh OAuth2 RPC from preferences", e)
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(LogTags.OAUTH, "onDestroy")

        // Cancel active service work first so no new updates are emitted during teardown.
        serviceScope.cancel()

        val rpc = kizzyRPC
        kizzyRPC = null

        AppUtils.unregisterRpcService(this)

        // Cancel the foreground notification cleanly.
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.cancel(Constants.NOTIFICATION_ID_OAUTH2_RPC)

        // Clear presence and close the RPC client off the main thread, then cancel teardownScope.
        if (rpc != null) {
            teardownScope.launch {
                try {
                    try {
                        rpc.clearPresence()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(LogTags.OAUTH, "Failed to clear presence during teardown", e)
                    }

                    try {
                        rpc.closeRPC()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(LogTags.OAUTH, "Failed to close RPC client during teardown", e)
                    }
                } finally {
                    teardownScope.cancel()
                }
            }
        } else {
            teardownScope.cancel()
        }

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Creates the foreground notification channel on Android 8.0+ (API 26+).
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
     * Builds the foreground notification using AndroidX compatibility builders and icons.
     */
    private fun buildStartForegroundNotification(): Notification {
        val stopIntent = Intent(this, DiscordOAuth2RpcService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
        }
        val pendingStop = PendingIntent.getService(
            this,
            Constants.NOTIFICATION_ID_OAUTH2_RPC,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        // IconCompat handles SDK differences cleanly without manual Build.VERSION checks.
        val stopAction = NotificationCompat.Action.Builder(
            IconCompat.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            getString(com.himyjan.kizzy.resources.R.string.app_name),
            pendingStop,
        ).build()

        return NotificationCompat.Builder(this, Constants.CHANNEL_ID)
            .setContentTitle(getString(com.himyjan.kizzy.resources.R.string.app_name))
            .setContentText("OAuth2 RPC active")
            .setSmallIcon(com.himyjan.kizzy.resources.R.drawable.ic_app_detection)
            .addAction(stopAction)
            .setOngoing(true)
            .build()
    }
}