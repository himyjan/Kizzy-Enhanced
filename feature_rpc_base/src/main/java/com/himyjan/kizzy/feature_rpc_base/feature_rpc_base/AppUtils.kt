/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * AppUtils.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

@file:Suppress("DEPRECATION")

package com.himyjan.kizzy.feature_rpc_base

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.himyjan.kizzy.feature_rpc_base.services.AppDetectionService
import com.himyjan.kizzy.feature_rpc_base.services.CustomRpcService
import com.himyjan.kizzy.feature_rpc_base.services.ManualRpc
import com.himyjan.kizzy.feature_rpc_base.services.MediaRpcService
import com.himyjan.kizzy.preference.Prefs
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide helper tracking live RPC services, notification channels,
 * and short-lived running-service queries to minimize binder IPC during recompositions.
 */
object AppUtils {

    private const val RUNNING_SERVICES_CACHE_MS = 1_000L

    private lateinit var activityManager: ActivityManager

    @Volatile
    private var cachedRunningServices: List<String>? = null

    @Volatile
    private var cachedRunningServicesAtMs: Long = 0L

    /**
     * Names of RPC services currently alive in this process so service teardown
     * does not close shared resources while another RPC service remains active.
     */
    private val activeRpcServices: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun init(context: Context) {
        val appContext = context.applicationContext
        activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        createNotificationChannels(appContext)
    }

    fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val rpcServiceChannel = NotificationChannel(
            Constants.CHANNEL_ID,
            Constants.CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = Constants.CHANNEL_DESCRIPTION }

        val rpcInstancesChannel = NotificationChannel(
            Constants.CHANNEL_ID_RPC_INSTANCES,
            Constants.CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = Constants.CHANNEL_DESCRIPTION }

        val mediaRpcChannel = NotificationChannel(
            Constants.NOTIFICATION_CHANNEL_ID,
            "Kizzy Media RPC",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "Media Rich Presence notification channel" }

        notificationManager.createNotificationChannels(
            listOf(rpcServiceChannel, rpcInstancesChannel, mediaRpcChannel),
        )
    }

    fun registerRpcService(service: Any) {
        activeRpcServices.add(service.javaClass.name)
    }

    fun unregisterRpcService(service: Any) {
        activeRpcServices.remove(service.javaClass.name)
    }

    fun isAnotherRpcServiceActive(service: Any): Boolean =
        activeRpcServices.any { it != service.javaClass.name }

    fun invalidateRunningServicesCache() {
        cachedRunningServices = null
        cachedRunningServicesAtMs = 0L
    }

    fun appDetectionRunning(): Boolean = isServiceClassRunning(AppDetectionService::class.java.name)

    fun mediaRpcRunning(): Boolean = isServiceClassRunning(MediaRpcService::class.java.name)

    fun customRpcRunning(): Boolean =
        isServiceClassRunning(CustomRpcService::class.java.name) &&
                !Prefs[Prefs.CUSTOM_RPC_CONSOLE_MODE, false]

    fun consoleRpcRunning(): Boolean =
        isServiceClassRunning(CustomRpcService::class.java.name) &&
                Prefs[Prefs.CUSTOM_RPC_CONSOLE_MODE, false]

    fun manualRpcRunning(): Boolean = isServiceClassRunning(ManualRpc::class.java.name)

    @Deprecated("Use manualRpcRunning() instead", ReplaceWith("manualRpcRunning()"))
    fun ManualRpcRunning(): Boolean = manualRpcRunning()

    fun isServiceClassRunning(className: String): Boolean {
        if (className in activeRpcServices) return true
        if (!::activityManager.isInitialized) return false
        return className in runningServiceNames()
    }

    private fun runningServiceNames(): List<String> {
        val now = System.currentTimeMillis()
        val cached = cachedRunningServices
        if (cached != null && now - cachedRunningServicesAtMs < RUNNING_SERVICES_CACHE_MS) {
            return cached
        }

        val names = try {
            activityManager.getRunningServices(50)
                ?.mapNotNull { it.service?.className }
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

        if (names.isNotEmpty()) {
            cachedRunningServices = names
            cachedRunningServicesAtMs = now
        }
        return names
    }
}