package com.himyjan.kizzy.feature_rpc_base.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import com.himyjan.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service driving Discord Rich Presence via a configured OAuth2 session (`slot "5"`).
 *
 * Ensures foreground notification setup happens immediately in [onCreate], isolates
 * background preference/session refreshes under a [SupervisorJob], and clears presence /
 * closes the RPC session cleanly on [onDestroy] without leaking scopes.
 */
@AndroidEntryPoint
class DiscordOAuth2RpcService : Service() {

    @Inject
    lateinit var multiRpc: MultiRpcManager

    @Inject
    @ServiceScope
    lateinit var scope: CoroutineScope

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    private var kizzyRPC: KizzyRPC? = null
    private var refreshJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        AppUtils.registerRpcService(this)
        Log.d(LogTags.OAUTH, "onCreate")

        createNotificationChannel()
        startForeground(
            Constants.NOTIFICATION_ID_OAUTH2_RPC,
            buildStartForegroundNotification(),
        )

        // Rebind the cached session when MultiRpcManager creates a fresh transport so the
        // OAuth2 RPC keeps sending presence after switching login method.
        serviceScope.launch {
            multiRpc.sessionGeneration.collect { generation ->
                if (generation == 0) return@collect
                val rebound = multiRpc.sessionWithoutBuiltIn("5") ?: return@collect
                if (rebound !== kizzyRPC) {
                    kizzyRPC = rebound
                    Log.d(LogTags.OAUTH, "Rebound OAuth2 RPC to new transport session")
                    // Refresh token/prefs onto the newly rebound transport session.
                    refreshJob?.cancel()
                    refreshJob = serviceScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                rebound.refreshFromPrefs()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(LogTags.OAUTH, "Failed to refresh rebound OAuth2 RPC from preferences", e)
                        }
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(LogTags.OAUTH, "onStartCommand: action=${intent?.action}")

        if (intent?.action == Constants.ACTION_STOP_SERVICE) {
            refreshJob?.cancel()
            refreshJob = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val session = multiRpc.session("5")
        kizzyRPC = session
        Prefs[Prefs.ACTIVE_RPC_TYPE] = RpcManager.RpcType.DiscordOAuth2Rpc.name

        // Cancel any previous in-flight refresh so rapid start commands do not overlap.
        refreshJob?.cancel()
        refreshJob = serviceScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    session?.refreshFromPrefs()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(LogTags.OAUTH, "Failed to refresh OAuth2 RPC from preferences", e)
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(LogTags.OAUTH, "onDestroy")
        refreshJob?.cancel()
        refreshJob = null
        serviceScope.cancel()

        val rpc = kizzyRPC
        kizzyRPC = null

        AppUtils.unregisterRpcService(this)
        getSystemService(NotificationManager::class.java)
            ?.cancel(Constants.NOTIFICATION_ID_OAUTH2_RPC)

        if (rpc != null) {
            // Drop the cached session from MultiRpcManager as well. KizzyRPC.closeRPC()
            // cancels its scope and closes the socket permanently, so leaving the instance
            // cached would make the next session("5") call return a dead transport.
            multiRpc.closeSessionGroup("5")
            // Use a bounded fire-and-forget IO coroutine so teardown completes after
            // serviceScope is cancelled without retaining a service reference.
            CoroutineScope(Dispatchers.IO).launch {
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
            }
        }

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val notificationManager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            Constants.CHANNEL_ID,
            "Kizzy OAuth2 RPC",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Discord OAuth2 Rich Presence"
        }
        notificationManager.createNotificationChannel(channel)
    }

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

        val stopAction = NotificationCompat.Action.Builder(
            IconCompat.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            getString(R.string.app_name),
            pendingStop,
        ).build()

        return NotificationCompat.Builder(this, Constants.CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("OAuth2 RPC active")
            .setSmallIcon(R.drawable.ic_app_detection)
            // Keep the foreground notification tappable like the other RPC services.
            .setContentIntent(appLaunchPendingIntent())
            .addAction(stopAction)
            .setOngoing(true)
            .build()
    }
}