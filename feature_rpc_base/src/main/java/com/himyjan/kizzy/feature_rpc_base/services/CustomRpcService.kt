/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * CustomRpcService.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_rpc_base.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.PowerManager.WakeLock
import android.util.Log
import com.himyjan.kizzy.data.get_current_data.app.GetForegroundPackage
import com.himyjan.kizzy.data.rpc.ActiveGameTracker
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.ConsoleAppRegistry
import com.himyjan.kizzy.data.rpc.ConsoleGameCatalog
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.utils.toRpcImage
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.enhanced.rpc.pause.PauseRpcHostRegistry
import com.himyjan.kizzy.enhanced.rpc.pause.RpcTargetHost
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.CustomRpcBoardManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.setLargeIcon
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val MIN_RPC_INTERVAL: Duration = 500.milliseconds
private val MAX_RPC_IDLE_INTERVAL: Duration = 14_500.milliseconds
private val CONSOLE_DETECTION_INTERVAL: Duration = 5.seconds
private val NOTIFICATION_THROTTLE_WINDOW: Duration = 1.seconds

@AndroidEntryPoint
class CustomRpcService : Service(), RpcTargetHost {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    private var rpcData: RpcConfig? = null
    private var wakeLock: WakeLock? = null

    private var kizzyRPC: KizzyRPC? = null

    private val lastNotificationUpdateMs = mutableMapOf<String, Long>()

    private val customRpcs = LinkedHashMap<String, KizzyRPC>()
    private val customConfigs = LinkedHashMap<String, RpcConfig>()
    private val lastSentConfigs = LinkedHashMap<String, RpcConfig>()
    private val instancePacers = LinkedHashMap<String, RpcPacer>()

    private var foregroundNotificationId: Int = Constants.NOTIFICATION_ID_CUSTOM_RPC

    // True when the user explicitly stopped the service via the notification "exit" button.
    // Prevents WorkManager RPC recovery worker from auto-restarting the service after exit.
    private var explicitStop = false

    private fun pacerFor(instanceId: String): RpcPacer =
        instancePacers.getOrPut(instanceId) {
            RpcPacer(
                minIntervalMs = MIN_RPC_INTERVAL.inWholeMilliseconds,
                maxIdleIntervalMs = MAX_RPC_IDLE_INTERVAL.inWholeMilliseconds,
            )
        }

    private fun notificationIdFor(instanceId: String): Int =
        if (instanceId == RPC_INSTANCE_CUSTOM || instanceId == "console_rpc") {
            Constants.NOTIFICATION_ID_CUSTOM_RPC
        } else {
            CloneNotificationHelper.notificationIdFor(instanceId)
        }

    @Inject
    lateinit var multiRpc: MultiRpcManager

    @Inject
    lateinit var rpcManager: RpcManager

    @Inject
    lateinit var foregroundPackage: GetForegroundPackage

    @Inject
    lateinit var boardManager: CustomRpcBoardManager

    @Inject
    lateinit var notificationManager: NotificationManager

    private var consoleMode = false

    private var consoleDetectionJob: Job? = null

    private var presenceRefreshJob: Job? = null

    @Volatile
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        AppUtils.registerRpcService(this)
        PauseRpcHostRegistry.register(this)
        val appIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(packageName)
        appIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val appPendingIntent = PendingIntent.getActivity(
            this, 0, appIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val initialNotification = Notification.Builder(this, Constants.CHANNEL_ID)
            .setContentTitle(getString(R.string.custom_rpc_running))
            .setContentText("")
            .setSmallIcon(R.drawable.ic_rpc_placeholder)
            .setContentIntent(appPendingIntent)
            .build()
        try {
            // Android 14+ (API 34 / UPSIDE_DOWN_CAKE) requires explicit FGS type specification matching Manifest declaration.
            // SPECIAL_USE was introduced in API 34; passing it on API 29-33 causes IllegalArgumentException.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    Constants.NOTIFICATION_ID_CUSTOM_RPC,
                    initialNotification,
                    FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(Constants.NOTIFICATION_ID_CUSTOM_RPC, initialNotification)
            }
            // Best practice: only claim foreground state after startForeground succeeds.
            foregroundStarted = true
        } catch (e: Exception) {
            Log.e(LogTags.CUSTOM_RPC, "Failed to start foreground service: ${e.message}")
            foregroundStarted = false
        }
        foregroundNotificationId = Constants.NOTIFICATION_ID_CUSTOM_RPC
    }

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestedInstanceId = intent?.getStringExtra(Constants.EXTRA_INSTANCE_ID)
            ?.takeIf { it.isNotBlank() }
        val targetId = requestedInstanceId ?: RPC_INSTANCE_CUSTOM
        val isBuiltInCustom = targetId == RPC_INSTANCE_CUSTOM || targetId == "console_rpc"
        foregroundNotificationId = notificationIdFor(targetId)

        // Built-in Custom/Console RPC uses customRpcSession with stable credentials.
        // Clones use customSession(instanceId) so each has an independent socket.
        val resolvedRpc = if (isBuiltInCustom) {
            multiRpc.customRpcSession()
        } else {
            multiRpc.customSession(targetId)
        }
        kizzyRPC = resolvedRpc?.also {
            customRpcs[targetId] = it
        }

        intent?.let { readConsoleMode(it) }

        if (intent?.action == Constants.ACTION_STOP_SERVICE) {
            explicitStop = true
            // Cancel pending RPC recovery worker so WorkManager does not auto-restart
            // Custom RPC after the user explicitly exits.
            WorkManagerHelper.cancelRpcRecovery(this)
            val stopInstanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                ?.takeIf { it.isNotBlank() }

            if (stopInstanceId != null && stopInstanceId != RPC_INSTANCE_CUSTOM && stopInstanceId != "console_rpc") {
                // Stop only the specific clone instance, not all instances
                multiRpc.closeCustomSession(stopInstanceId)
                customRpcs.remove(stopInstanceId)
                customConfigs.remove(stopInstanceId)
                lastSentConfigs.remove(stopInstanceId)
                instancePacers.remove(stopInstanceId)
                rpcManager.removePresenceConfig(stopInstanceId)
                CloneNotificationHelper.cancel(notificationManager, stopInstanceId)
                if (foregroundNotificationId == notificationIdFor(stopInstanceId)) {
                    foregroundNotificationId = customRpcs.keys.firstOrNull()?.let(::notificationIdFor)
                        ?: Constants.NOTIFICATION_ID_CUSTOM_RPC
                }
                if (customRpcs.isEmpty()) {
                    // Best practice: pair stopSelf() with foreground teardown.
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                } else {
                    customRpcs.forEach { (id, rpc) ->
                        serviceScope.launch {
                            sendInstancePresence(id, rpc, customConfigs[id] ?: RpcConfig(), forceRefresh = true)
                        }
                    }
                }
                return START_STICKY
            } else {
                // Stop all Custom/Console instances owned by this service and clear UI state.
                customRpcs.keys.toList().forEach { id ->
                    multiRpc.closeCustomSession(id)
                    CloneNotificationHelper.cancel(notificationManager, id)
                    rpcManager.removePresenceConfig(id)
                }
                customRpcs.clear()
                customConfigs.clear()
                lastSentConfigs.clear()
                instancePacers.clear()
                notificationManager.cancel(Constants.NOTIFICATION_ID_CUSTOM_RPC)
                rpcManager.stopAllInstancesOfType(RpcManager.RpcType.CustomRpc)
                rpcManager.stopAllInstancesOfType(RpcManager.RpcType.ConsoleRpc)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        } else {
            Prefs[Prefs.ACTIVE_RPC_TYPE] =
                if (consoleMode) RpcManager.RpcType.ConsoleRpc.name
                else RpcManager.RpcType.CustomRpc.name
        }

        Log.d(LogTags.CUSTOM_RPC, "onStartCommand: intent action=${intent?.action}, hasRPCExtra=${intent?.getStringExtra("RPC")?.isNotBlank() == true}")

        when (intent?.action) {
            Constants.ACTION_ADD_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    val config = intent.getStringExtra("RPC")?.takeIf { it.isNotBlank() }
                        ?.let { raw ->
                            runCatching { Json.decodeFromString<RpcConfig>(raw) }
                                .getOrElse { e ->
                                    Log.e(LogTags.CUSTOM_RPC, "Failed to parse instance RPC config: ${e.message}")
                                    null
                                }
                        } ?: RpcConfig(name = "Custom RPC", details = "Kizzy Enhanced")
                    customConfigs[instanceId] = config
                    pacerFor(instanceId).reset()
                    val rpc = multiRpc.customSession(instanceId)
                    if (rpc != null) {
                        customRpcs[instanceId] = rpc
                        serviceScope.launch { sendInstancePresence(instanceId, rpc, config, forceRefresh = true) }
                    }
                    serviceScope.launch { showInstanceNotification(instanceId, config) }
                    startPresenceRefresh()
                }
                return START_STICKY
            }

            Constants.ACTION_REMOVE_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    multiRpc.closeCustomSession(instanceId)
                    customRpcs.remove(instanceId)
                    customConfigs.remove(instanceId)
                    lastSentConfigs.remove(instanceId)
                    instancePacers.remove(instanceId)
                    rpcManager.removePresenceConfig(instanceId)
                    CloneNotificationHelper.cancel(notificationManager, instanceId)
                    if (foregroundNotificationId == notificationIdFor(instanceId)) {
                        foregroundNotificationId = customRpcs.keys.firstOrNull()?.let(::notificationIdFor)
                            ?: Constants.NOTIFICATION_ID_CUSTOM_RPC
                    }
                }
                if (customRpcs.isEmpty()) {
                    // Best practice: pair stopSelf() with foreground teardown.
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                } else {
                    customRpcs.forEach { (id, rpc) ->
                        serviceScope.launch {
                            sendInstancePresence(id, rpc, customConfigs[id] ?: RpcConfig(), forceRefresh = true)
                        }
                    }
                }
                return START_STICKY
            }

            Constants.ACTION_RESTART_SERVICE -> {
                val string = intent.getStringExtra("RPC")
                val config = string?.takeIf { it.isNotBlank() }?.let {
                    try { Json.decodeFromString<RpcConfig>(it) } catch (e: Exception) {
                        Log.e(LogTags.CUSTOM_RPC, "Failed to parse RPC config JSON: ${e.message}")
                        null
                    }
                } ?: customConfigs[targetId]
                ?: Prefs.getCustomRpcConfig(targetId).takeIf { it.isNotBlank() }?.let {
                    try { Json.decodeFromString<RpcConfig>(it) } catch (_: Exception) { null }
                } ?: RpcConfig(name = "Custom RPC", details = "Kizzy Enhanced")

                Log.d(LogTags.CUSTOM_RPC, "ACTION_RESTART_SERVICE: config=${config.name} for targetId=$targetId")
                customConfigs[targetId] = config
                pacerFor(targetId).reset()
                val rpc = customRpcs[targetId] ?: if (isBuiltInCustom) multiRpc.customRpcSession() else multiRpc.customSession(targetId)
                if (rpc != null) {
                    customRpcs[targetId] = rpc
                    serviceScope.launch {
                        sendInstancePresence(targetId, rpc, config, forceRefresh = true)
                    }
                }
                startConsoleDetectionIfNeeded()
                return START_STICKY
            }
        }

        val string = intent?.getStringExtra("RPC")
        val config = string?.takeIf { it.isNotBlank() }?.let {
            try { Json.decodeFromString<RpcConfig>(it) } catch (e: Exception) {
                Log.e(LogTags.CUSTOM_RPC, "Failed to parse RPC config JSON: ${e.message}")
                null
            }
        } ?: customConfigs[targetId]
        ?: Prefs.getCustomRpcConfig(targetId).takeIf { it.isNotBlank() }?.let {
            try { Json.decodeFromString<RpcConfig>(it) } catch (_: Exception) { null }
        } ?: RpcConfig(name = "Custom RPC", details = "Kizzy Enhanced")

        customConfigs[targetId] = config
        Log.d(LogTags.CUSTOM_RPC, "onStartCommand: config=${config.name}, details=${config.details} for targetId=$targetId")
        val rpc = customRpcs[targetId] ?: if (isBuiltInCustom) multiRpc.customRpcSession() else multiRpc.customSession(targetId)
        if (rpc != null) {
            customRpcs[targetId] = rpc
            serviceScope.launch {
                sendInstancePresence(targetId, rpc, config, forceRefresh = true)
            }
        }
        startPresenceRefresh()
        startConsoleDetectionIfNeeded()
        return START_STICKY
    }

    private fun readConsoleMode(intent: Intent) {
        if (intent.hasExtra(EXTRA_CONSOLE_RPC)) {
            consoleMode = intent.getBooleanExtra(EXTRA_CONSOLE_RPC, false)
        } else if (
            intent.action != Constants.ACTION_RESTART_SERVICE &&
            intent.action != Constants.ACTION_STOP_SERVICE
        ) {
            consoleMode = false
        }
        Prefs[Prefs.CUSTOM_RPC_CONSOLE_MODE] = consoleMode
        if (!consoleMode) {
            consoleDetectionJob?.cancel()
            consoleDetectionJob = null
        }
    }

    private suspend fun sendInstancePresence(
        instanceId: String,
        rpc: KizzyRPC,
        config: RpcConfig,
        forceRefresh: Boolean,
    ) {
        // Console RPC shares the built-in Custom RPC session. An empty console config
        // must not send a placeholder presence: it overwrites the activity name/details
        // the user configured in the Custom RPC tab, making their text never appear on
        // Discord. Skip it entirely until a real console preset is selected.
        if (instanceId == "console_rpc" &&
            (config.name.isBlank() || (config.name == "Custom RPC" && config.details == "Kizzy Enhanced"))
        ) return

        val baseData = if (config.name.isBlank()) {
            config.copy(name = "Custom RPC", details = "Kizzy Enhanced")
        } else config
        val previousConfig = lastSentConfigs[instanceId]

        // Only preserve the previously sent start timestamp when timestamps themselves were not edited
        // and no explicit refresh was requested.
        val timestampsChanged = previousConfig != null &&
            (baseData.timestampsStart != previousConfig.timestampsStart ||
                baseData.timestampsStop != previousConfig.timestampsStop)
        val preservedStart = if (
            !forceRefresh &&
            !timestampsChanged &&
            previousConfig != null &&
            baseData.name == previousConfig.name &&
            baseData.details == previousConfig.details &&
            baseData.state == previousConfig.state &&
            previousConfig.timestampsStart.isNotBlank()
        ) {
            previousConfig.timestampsStart
        } else {
            baseData.timestampsStart
        }
        val data = baseData.copy(timestampsStart = preservedStart)
        val hasMeaningfulChange = data != previousConfig

        if (!pacerFor(instanceId).acquireSendSlot(hasMeaningfulChange = hasMeaningfulChange, forceRefresh = forceRefresh)) {
            return
        }

        val activeBoard = boardManager.getActiveBoard()

        // Give each clone a distinct application name so Discord can show them
        // as separate activities instead of merging identical titles.
        // Clone name appended to Application Name: "App Name • Clone Label"
        val cloneLabel = if (instanceId == RPC_INSTANCE_CUSTOM || instanceId == "console_rpc") {
            null
        } else {
            Prefs.getHomeRpcInstances()
                .firstOrNull { it.id == instanceId }
                ?.label
                ?.takeIf { it.isNotBlank() }
        }
        val basePresenceName = if (cloneLabel != null && !data.name.contains(cloneLabel)) {
            "${data.name} • $cloneLabel"
        } else {
            data.name
        }
        // Keep the configured Custom RPC name, but make it unique across instances so
        // Discord does not combine activities that share the same title.
        val presenceName = multiRpc.uniqueActivityName(basePresenceName, instanceId)

        rpc.clearButtons()
        rpc.setName(presenceName)
        rpc.setPartySize(data.partyCurrentSize.toIntOrNull(), data.partyMaxSize.toIntOrNull())
        rpc.setStatus(data.status?.takeIf { it.isNotEmpty() })
        // Empty type means a normal "Playing" activity. Custom Status (4) only
        // renders its state text and no details, so it must be an explicit choice.
        val resolvedType = data.type.toIntOrNull() ?: ActivityTypeResolver.PLAYING
        Log.d(LogTags.CUSTOM_RPC, "Sending presence for $instanceId: name='${data.name}', details='${data.details}', state='${data.state}', rawType='${data.type}', resolvedType=$resolvedType, largeImage='${data.largeImage}'")
        rpc.setType(resolvedType)
        rpc.setPlatform(data.platform.takeIf { it.isNotBlank() })
        rpc.setDetails(data.details.ifEmpty { null })
        rpc.setState(data.state.ifEmpty { null })
        // Apply custom Activity Application ID (Discord Application ID for the activity)
        if (Prefs[Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID, false]) {
            val customAppId = Prefs[Prefs.MANUAL_RPC_APPLICATION_ID, ""].takeIf { it.isNotBlank() }
            if (customAppId != null) {
                rpc.setApplicationId(customAppId)
            }
        }
        if (Prefs[Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true]) {
            // Normalize positive offset strings into non-negative Duration values before unwrapping to ms.
            val startOffsetDuration: Duration? = data.timestampsStart.trim().toLongOrNull()
                ?.takeIf { it > 0L }
                ?.milliseconds
                ?.coerceAtLeast(Duration.ZERO)
            val endOffsetDuration: Duration? = data.timestampsStop.trim().toLongOrNull()
                ?.takeIf { it > 0L }
                ?.milliseconds
                ?.coerceAtLeast(Duration.ZERO)
            startOffsetDuration?.let { rpc.setStartOffsetMs(it.inWholeMilliseconds) }
            endOffsetDuration?.let { rpc.setEndOffsetMs(it.inWholeMilliseconds) }
        }
        rpc.setButton1(data.button1.ifEmpty { null }, data.button1link.ifEmpty { null })
        rpc.setButton2(data.button2.ifEmpty { null }, data.button2link.ifEmpty { null })
        val showCover = Prefs[Prefs.CONSOLE_RPC_SHOW_COVER_ART, true] &&
                !Prefs[Prefs.RPC_HIDE_COVER_ART, false]
        rpc.setLargeImage(
            if (showCover) data.largeImage.toRpcImage()
            else Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE, ""].takeIf { it.isNotEmpty() }
                ?.let { RpcImage.ExternalImage(it) },
            data.largeText,
        )
        rpc.setSmallImage(
            if (showCover) data.smallImage.toRpcImage()
            else Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL, ""].takeIf { it.isNotEmpty() }
                ?.let { RpcImage.ExternalImage(it) },
            data.smallText,
        )
        rpc.setSmallUrl(data.smallUrl)
        rpc.setStreamUrl(data.url.takeIf { it.isNotBlank() })
        rpc.build(forceRefresh = forceRefresh || hasMeaningfulChange, priority = 2)
        lastSentConfigs[instanceId] = data

        rpcManager.setCurrentPresenceConfig(data, instanceId)
        showInstanceNotification(instanceId, data)
    }

    private suspend fun showInstanceNotification(instanceId: String, data: RpcConfig) {
        val instanceNotificationId = notificationIdFor(instanceId)
        val stopIntent = Intent(this@CustomRpcService, CustomRpcService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        val stopPendingIntent = PendingIntent.getService(
            this@CustomRpcService, instanceNotificationId + 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val restartIntent = Intent(this@CustomRpcService, CustomRpcService::class.java).apply {
            action = Constants.ACTION_RESTART_SERVICE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
            putExtra("RPC", Json.encodeToString(data))
            putExtra(EXTRA_CONSOLE_RPC, consoleMode)
        }
        val restartPendingIntent = PendingIntent.getService(
            this@CustomRpcService, instanceNotificationId + 2, restartIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val appIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(packageName)
        appIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val appPendingIntent = PendingIntent.getActivity(
            this@CustomRpcService, instanceNotificationId + 3, appIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this@CustomRpcService, Constants.CHANNEL_ID_RPC_INSTANCES)
            .setContentTitle(data.name.ifBlank { getString(R.string.custom_rpc_running) })
            .setContentText(
                listOfNotNull(data.details, data.state).joinToString(" · ")
                    .ifBlank { getString(R.string.custom_rpc_running) }
            )
            .setSmallIcon(R.drawable.ic_rpc_placeholder)
            .setContentIntent(appPendingIntent)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this@CustomRpcService, R.drawable.ic_rpc_placeholder),
                    getString(R.string.restart), restartPendingIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this@CustomRpcService, R.drawable.ic_rpc_placeholder),
                    getString(R.string.exit), stopPendingIntent
                ).build()
            )
            .setLargeIcon(data.largeImage.toRpcImage(), this@CustomRpcService)
            .build()

        val now = System.currentTimeMillis()
        val elapsedSinceLastNotify = (now - (lastNotificationUpdateMs[instanceId] ?: 0L)).coerceAtLeast(0L).milliseconds
        if (elapsedSinceLastNotify < NOTIFICATION_THROTTLE_WINDOW) return
        lastNotificationUpdateMs[instanceId] = now

        notificationManager.notify(instanceNotificationId, notification)
    }

    private fun startPresenceRefresh() {
        if (presenceRefreshJob?.isActive == true) return
        presenceRefreshJob = serviceScope.launch {
            while (isActive) {
                delay(MAX_RPC_IDLE_INTERVAL)
                try {
                    customRpcs.forEach { (id, rpc) ->
                        sendInstancePresence(id, rpc, customConfigs[id] ?: RpcConfig(name = "Custom RPC", details = "Kizzy Enhanced"), forceRefresh = false)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startConsoleDetectionIfNeeded() {
        if (!consoleMode) return
        if (!Prefs[Prefs.CONSOLE_RPC_AUTO_DETECT, true]) return
        if (consoleDetectionJob?.isActive == true) return

        consoleDetectionJob = serviceScope.launch {
            while (isActive) {
                try {
                    if (Prefs[Prefs.CONSOLE_RPC_AUTO_DETECT, true]) {
                        refreshDetectedConsole()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                delay(CONSOLE_DETECTION_INTERVAL)
            }
        }
    }

    private fun refreshDetectedConsole() {
        val current = rpcData ?: return
        val includeSpoofed = Prefs[Prefs.CONSOLE_RPC_INCLUDE_SPOOFED, false]
        val packageName = foregroundPackage() ?: return
        val console = ConsoleAppRegistry.resolve(packageName, includeSpoofed) ?: return

        val gameTitle = ActiveGameTracker.titleFor(packageName) ?: return
        val matchedGame = ConsoleGameCatalog.match(gameTitle)
        val platformName = console.platform.displayName

        val updated = current.copy(
            name = platformName,
            details = gameTitle,
            type = "0",
            largeImage = matchedGame?.large_image.orEmpty(),
            smallImage = matchedGame?.small_image.orEmpty(),
        )

        if (updated == current) return

        rpcData = updated
        customConfigs[RPC_INSTANCE_CUSTOM] = updated
        Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = Json.encodeToString(updated)
        serviceScope.launch {
            sendPresenceAndNotification(RPC_INSTANCE_CUSTOM, forceRefresh = true)
        }
    }

    private suspend fun sendPresenceAndNotification(instanceId: String, forceRefresh: Boolean = false) {
        val activeBoard = boardManager.getActiveBoard()
        val rawRpcData: RpcConfig = if (activeBoard != null) {
            Log.d(LogTags.CUSTOM_RPC, "Using active board: ${activeBoard.id} (${activeBoard.label})")
            RpcConfig(
                name = activeBoard.name,
                details = activeBoard.details,
                state = activeBoard.state,
                type = activeBoard.activityType.toString(),
                largeImage = activeBoard.largeImage,
                smallImage = activeBoard.smallImage,
                largeText = activeBoard.largeText,
                smallText = activeBoard.smallText,
                button1 = activeBoard.button1Label,
                button1link = activeBoard.button1Url,
                button2 = activeBoard.button2Label,
                button2link = activeBoard.button2Url,
                url = if (activeBoard.activityType == 1) activeBoard.name else "",
                status = activeBoard.state.takeIf { it.isNotEmpty() },
            )
        } else {
            customConfigs[instanceId]
                ?: Prefs.getCustomRpcConfig(instanceId).takeIf { it.isNotBlank() }?.let {
                    try { Json.decodeFromString<RpcConfig>(it) } catch (_: Exception) { null }
                }
                ?: rpcData
                ?: RpcConfig(name = "Custom RPC", details = "Kizzy Enhanced")
        }

        val isBuiltInCustom = instanceId == RPC_INSTANCE_CUSTOM || instanceId == "console_rpc"
        val rpc = customRpcs[instanceId] ?: if (isBuiltInCustom) multiRpc.customRpcSession() else multiRpc.customSession(instanceId)
        if (rpc != null) {
            customRpcs[instanceId] = rpc
            sendInstancePresence(instanceId, rpc, rawRpcData, forceRefresh)
        }
    }

    override fun onDestroy() {
        consoleDetectionJob?.cancel()
        consoleDetectionJob = null
        presenceRefreshJob?.cancel()
        presenceRefreshJob = null
        customRpcs.keys.toList().forEach { CloneNotificationHelper.cancel(notificationManager, it) }
        notificationManager.cancel(foregroundNotificationId)
        stopForeground(STOP_FOREGROUND_REMOVE)
        serviceJob.cancel()
        val rpcs = customRpcs.values.toList() + listOfNotNull(kizzyRPC).distinct()
        customRpcs.keys.toList().forEach { multiRpc.closeCustomSession(it) }
        (customRpcs.keys + listOfNotNull(kizzyRPC?.let { "custom_rpc" })).distinct()
            .forEach { rpcManager.removePresenceConfig(it) }
        customRpcs.clear()
        customConfigs.clear()
        lastSentConfigs.clear()
        instancePacers.clear()
        AppUtils.unregisterRpcService(this)
        PauseRpcHostRegistry.unregister(this)
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            rpcs.forEach { rpc ->
                try {
                    rpc.clearPresence()
                } catch (_: Exception) {
                }
                rpc.closeRPC()
            }
        }
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(intent: Intent?) {
        // Only schedule RPC recovery when the service was not explicitly stopped by the user.
        // Process death or unexpected task removal still triggers recovery; user-initiated stop does not.
        if (!explicitStop) {
            Log.d(LogTags.CUSTOM_RPC, "onTaskRemoved: app swiped from Recents - scheduling RPC recovery")
            WorkManagerHelper.scheduleRpcRecovery(this)
        } else {
            Log.d(LogTags.CUSTOM_RPC, "onTaskRemoved: explicit stop, skipping RPC recovery scheduling")
        }
        super.onTaskRemoved(intent)
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // RpcTargetHost implementation — hide-RPC-on-pause coordination
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    override fun isMediaRpcRunning(): Boolean = false

    override suspend fun pauseMediaRpcForPause() {}

    override suspend fun resumeMediaRpcAfterPause() {}

    override fun isManualRpcRunning(): Boolean = false

    override suspend fun pauseManualRpcForMedia() {}

    override suspend fun resumeManualRpcAfterMedia() {}

    override fun getActiveClonedInstanceIds(): Set<String> =
        customRpcs.keys.filter { it != RPC_INSTANCE_CUSTOM && it != "console_rpc" }.toSet()

    override suspend fun pauseClonedRpcForMedia(instanceId: String) {
        serviceScope.launch {
            customRpcs[instanceId]?.clearPresence()
        }
    }

    override suspend fun resumeClonedRpcAfterMedia(instanceId: String) {
        serviceScope.launch {
            customConfigs[instanceId]?.let { config ->
                customRpcs[instanceId]?.let { rpc ->
                    sendInstancePresence(instanceId, rpc, config, forceRefresh = true)
                }
            }
        }
    }

    companion object {
        const val WAKELOCK = "kizzy:CustomRPC"

        const val EXTRA_CONSOLE_RPC = "CONSOLE_RPC"
    }
}