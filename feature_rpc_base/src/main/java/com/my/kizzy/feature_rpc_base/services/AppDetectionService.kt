package com.my.kizzy.feature_rpc_base.services

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.my.kizzy.domain.interfaces.LogTags
import com.my.kizzy.domain.model.rpc.RpcConfig
import com.my.kizzy.feature_rpc_base.Constants
import com.my.kizzy.feature_rpc_base.RpcManager
import com.my.kizzy.preference.Prefs
import com.my.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

@AndroidEntryPoint
class AppDetectionService : Service() {

    @Inject
    lateinit var json: Json

    @Inject
    lateinit var rpcManager: RpcManager

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)
    private var pollJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        startDetectionLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            Constants.ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            Constants.ACTION_ADD_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    Log.d(LogTags.APP_DETECTION, "AppDetectionService instance added: $instanceId")
                }
            }
            Constants.ACTION_REMOVE_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    Log.d(LogTags.APP_DETECTION, "AppDetectionService instance removed: $instanceId")
                }
            }
        }
        return START_STICKY
    }

    private fun startDetectionLoop() {
        pollJob?.cancel()
        pollJob = serviceScope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun startForegroundNotification() {
        val stopIntent = Intent(this, AppDetectionService::class.java).apply {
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
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText("App detection RPC active")
            .setSmallIcon(R.drawable.ic_app_detection)
            .addAction(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        Constants.ACTION_STOP_SERVICE,
                        pendingStop,
                    ).build()
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Action(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        Constants.ACTION_STOP_SERVICE,
                        pendingStop,
                    )
                },
            )
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                Constants.NOTIFICATION_ID_APP_DETECTION,
                notification,
                FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(Constants.NOTIFICATION_ID_APP_DETECTION, notification)
        }
    }

    override fun onDestroy() {
        pollJob?.cancel()
        serviceScope.cancel()
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.cancel(Constants.NOTIFICATION_ID_APP_DETECTION)
        super.onDestroy()
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2_000L
        val EXCLUDED_APPS: Set<String> = emptySet()
    }
}
