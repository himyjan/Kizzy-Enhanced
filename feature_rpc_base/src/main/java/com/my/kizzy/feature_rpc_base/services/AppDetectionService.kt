/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * AppDetectionService.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 *
 */

@file:Suppress("DEPRECATION")
@file:SuppressLint("MissingPermission")

package com.my.kizzy.feature_rpc_base.services

import com.my.kizzy.domain.interfaces.LogTags
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStats
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.app.AppOpsManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.my.kizzy.data.rpc.ActivityTypeResolver
import com.my.kizzy.data.rpc.CommonRpc
import com.my.kizzy.data.rpc.DetectedActivityApp
import com.my.kizzy.data.rpc.DynamicActivityDetectionEngine
import com.my.kizzy.data.rpc.KizzyRPC
import com.my.kizzy.data.rpc.MultiRpcManager
import com.my.kizzy.data.rpc.OAuthSessionManager
import com.my.kizzy.data.rpc.RpcImage
import com.my.kizzy.data.rpc.Timestamps
import com.my.kizzy.domain.model.rpc.DesiredPresence
import com.my.kizzy.domain.model.rpc.RpcActivityPayload
import com.my.kizzy.domain.model.rpc.RpcButtons
import com.my.kizzy.domain.model.rpc.RpcConfig
import com.my.kizzy.domain.rpc.PresenceEngine
import com.my.kizzy.data.utils.toUrlString
import com.my.kizzy.data.work.WorkManagerHelper
import com.my.kizzy.feature_rpc_base.AppUtils
import com.my.kizzy.feature_rpc_base.Constants
import com.my.kizzy.feature_rpc_base.RpcManager
import com.my.kizzy.feature_rpc_base.setLargeIcon
import com.my.kizzy.feature_rpc_base.services.PresenceSender
import com.my.kizzy.preference.Prefs
import com.my.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.SortedMap
import java.util.TreeMap
import kotlin.time.Duration.Companion.milliseconds

private const val MIN_RPC_INTERVAL_MS = 500L
private const val MAX_RPC_IDLE_INTERVAL_MS = 14_500L

@AndroidEntryPoint
@SuppressLint("MissingPermission")
class AppDetectionService : Service() {

    // ------------------------------------------------------------------
    // KizzyRPC session (gateway transport) — one per App Detection instance.
    // Obtained from MultiRpcManager which assigns a Discord application ID
    // dynamically (no longer hardcoded to OAuth slot 4).
    // ------------------------------------------------------------------
    private var kizzyRPC: KizzyRPC? = null

    @Inject
    lateinit var multiRpc: MultiRpcManager

    @Inject
    lateinit var rpcManager: RpcManager

    @Inject
    lateinit var notificationBuilder: Notification.Builder

    @Inject
    lateinit var notificationManager: NotificationManager

    @Inject
    lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine

    // ------------------------------------------------------------------
    // Presence Engine (arbiter) + Presence Sender (gateway transport).
    //
    // Detection Layer (this service) produces RpcActivityPayload events.
    // Presence Engine arbitrates them into a single DesiredPresence.
    // Presence Sender transmits DesiredPresence over the Discord gateway
    // with single-flight OAuth2 token refresh and bounded backoff.
    //
    // This keeps App Detection's signal production independent of OAuth
    // token lifecycle and WebSocket reconnection concerns.
    // ------------------------------------------------------------------
    private val presenceSink = MutableSharedFlow<RpcActivityPayload?>(replay = 1, extraBufferCapacity = 2)
    private val presenceEngine = PresenceEngine(
        debounceMs = 350L, // short debounce to prevent brief activity flicker
    )
    private lateinit var presenceSender: PresenceSender
    private val oAuthSession = OAuthSessionManager(appIndex = -1) // dynamic slot: any configured OAuth app

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var detectionJob: Job? = null

    private lateinit var pendingIntent: PendingIntent
    private lateinit var restartPendingIntent: PendingIntent

    private var runningPackage = ""
    private var activeStartTimestampMs: Long? = null
    private var lastSentAtMs: Long = 0L
    private var usageAccessWarned = false

    private fun resolveStartTimestamp(packageName: String): Long {
        if (runningPackage != packageName || activeStartTimestampMs == null) {
            activeStartTimestampMs = System.currentTimeMillis()
        }
        return activeStartTimestampMs!!
    }

    private fun shouldSendNow(hasMeaningfulChange: Boolean): Boolean {
        val now = System.currentTimeMillis()
        val elapsed = now - lastSentAtMs
        val allowed = if (hasMeaningfulChange) {
            elapsed >= MIN_RPC_INTERVAL_MS
        } else {
            elapsed >= MAX_RPC_IDLE_INTERVAL_MS
        }
        if (allowed) {
            lastSentAtMs = now
        }
        return allowed
    }

    override fun onTaskRemoved(intent: Intent?) {
        Log.d(LogTags.APP_DETECTION, "onTaskRemoved: app swiped from Recents - keeping App Detection alive")
        WorkManagerHelper.scheduleRpcRecovery(this)
        super.onTaskRemoved(intent)
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppUtils.registerRpcService(this)

        // Obtain or create the KizzyRPC session for App Detection.
        // MultiRpcManager assigns a Discord application ID dynamically from the
        // configured OAuth2 app list — if only one app is configured, all RPC
        // types share it. No slot is hardcoded.
        kizzyRPC = multiRpc.appDetectionSession()
        if (kizzyRPC == null) {
            Log.e(TAG, "AppDetectionService: no OAuth credentials available — configure an OAuth2 app in Settings")
            // Still start the detection loop; the sender will be created when a
            // session becomes available. For now, presence cannot be transmitted.
        }

        // Wire the layered architecture:
        //   Detection (this service) → presenceSink → PresenceEngine → desiredPresence
        //   → PresenceSender → KizzyRPC → Discord gateway.
        presenceEngine.bind(
            manual = emptyFlow(), // Manual RPC handled by its own service/engine
            media = emptyFlow(),   // Media RPC handled by its own service/engine
            foregroundApp = presenceSink, // App Detection produces foreground-app events
        )

        kizzyRPC?.let { rpcSession ->
            presenceSender = PresenceSender(
                instanceId = "app_detection_rpc",
                kizzyRPC = rpcSession,
                oAuthSession = oAuthSession,
                presenceFlow = presenceEngine.desiredPresence,
            )
            presenceSender.start()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            Constants.ACTION_STOP_SERVICE -> {
                Prefs[Prefs.ACTIVE_RPC_TYPE] = ""
                val remainingTypes = Prefs[Prefs.ACTIVE_RPC_TYPES, ""]
                    .split(',')
                    .mapNotNull { runCatching { RpcManager.RpcType.valueOf(it.trim()) }.getOrNull() }
                    .filter { it != RpcManager.RpcType.AppDetectionRpc }
                    .joinToString(",") { it.name }
                Prefs[Prefs.ACTIVE_RPC_TYPES] = remainingTypes
                rpcManager.stopRpcTypes(setOf(RpcManager.RpcType.AppDetectionRpc))
                stopSelf()
            }
            Constants.ACTION_RESTART_SERVICE -> {
                stopSelf()
                startService(Intent(this, AppDetectionService::class.java))
            }
            else -> {
                lastSentAtMs = 0L
                Prefs[Prefs.ACTIVE_RPC_TYPE] = RpcManager.RpcType.AppDetectionRpc.name
                handleAppDetection()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        detectionJob?.cancel()
        serviceScope.cancel()
        // presenceSender may be uninitialized if no KizzyRPC session was available.
        ::presenceSender.isInitialized.let { if (it) presenceSender.stop() }
        presenceEngine.shutdown()
        oAuthSession.shutdown()
        val rpc = kizzyRPC
        AppUtils.unregisterRpcService(this)
        if (rpc != null) {
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                try {
                    rpc.clearPresence()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                rpc.closeRPC()
            }
        }
        super.onDestroy()
    }

    private fun handleAppDetection() {
        val stopIntent = createStopIntent()
        pendingIntent = createPendingIntent(stopIntent)

        val restartIntent = createRestartIntent()
        restartPendingIntent = PendingIntent.getService(
            this,
            0,
            restartIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                startForeground(Constants.NOTIFICATION_ID_APP_DETECTION, createDefaultNotification())
            } else {
                startForeground(
                    Constants.NOTIFICATION_ID_APP_DETECTION,
                    createDefaultNotification(),
                    FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            }
        } catch (e: Exception) {
            Log.e(LogTags.APP_DETECTION, "Failed to start foreground service: ${e.message}")
        }

        detectionJob?.cancel()
        detectionJob = serviceScope.launch {
            while (isActive) {
                try {
                    if (!hasUsageAccess()) {
                        if (!usageAccessWarned) {
                            usageAccessWarned = true
                            Log.w(TAG, "Usage Access permission not granted - app detection will not work. " +
                                "Grant it in Settings > Apps > Kizzy > Usage access.")
                        }
                        delay(2000.milliseconds)
                        continue
                    }

                    val enabledPackages = getEnabledPackages()
                    val rpcButtons = getRpcButtons()

                    val queryUsageStats = getUsageStats()

                    val packageName = getForegroundPackage()
                        ?: if (queryUsageStats != null && queryUsageStats.size > 1) {
                            getLatestPackageName(queryUsageStats)
                        } else {
                            null
                        }

                    if (packageName != null && packageName !in EXCLUDED_APPS) {
                        Log.d(
                            TAG,
                            "Foreground package: $packageName (enabled=${packageName in enabledPackages}, game=${dynamicActivityDetectionEngine.identifyGame(packageName) != null}, ai=${dynamicActivityDetectionEngine.identifyAiApp(packageName) != null})"
                        )
                        handleValidPackage(packageName, enabledPackages, rpcButtons)
                    } else if (packageName == null && runningPackage != "") {
                        Log.d(LogTags.APP_DETECTION, "No foreground package detected, clearing old presence for: $runningPackage")
                        handleDisabledPackage()
                        runningPackage = ""
                        activeStartTimestampMs = null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(LogTags.APP_DETECTION, "Detection cycle failed: ${e.message}")
                }
                delay(2000.milliseconds)
            }
        }
    }

    private fun getEnabledPackages(): List<String> {
        val apps = Prefs[Prefs.ENABLED_APPS, "[]"]
        return runCatching {
            Json.decodeFromString<List<String>>(apps)
        }.getOrElse { e ->
            Log.w(TAG, "Failed to decode enabled apps as List: ${e.message}")
            // Fall back to Map format (pkg -> enabled) used by some UI paths
            runCatching {
                val map = Json.decodeFromString<Map<String, Boolean>>(apps)
                map.entries
                    .filter { it.value }
                    .map { it.key }
                    .toList()
            }.getOrDefault(emptyList())
        }
    }

    /**
     * Returns true when the "Usage Access" permission is granted, which is required
     * for [UsageStatsManager] queries used by app detection. Logs a warning on first
     * check failure so users can diagnose via logcat.
     */
    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(), packageName)
        val granted = mode == AppOpsManager.MODE_ALLOWED
        if (!granted && !usageAccessWarned) {
            usageAccessWarned = true
            Log.w(TAG, "Usage Access permission not granted - app detection will not work. " +
                "Grant it in Settings > Apps > Kizzy > Usage access.")
        }
        return granted
    }

    private fun getRpcButtons(): RpcButtons {
        val rpcButtonsString = Prefs[Prefs.RPC_BUTTONS_DATA, "{}"]
        return Json.decodeFromString(rpcButtonsString)
    }

    private fun getUsageStats(): List<UsageStats>? {
        return try {
            val usageStatsManager = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
            val currentTimeMillis = System.currentTimeMillis()
            usageStatsManager.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY,
                currentTimeMillis - 10000,
                currentTimeMillis
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun getForegroundPackage(): String? {
        return try {
            val usageStatsManager = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
            val currentTimeMillis = System.currentTimeMillis()
            val events = usageStatsManager.queryEvents(
                currentTimeMillis - EVENT_LOOKBACK_MS,
                currentTimeMillis
            )
            val event = UsageEvents.Event()
            var latestPackage: String? = null
            var latestTimestamp = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val isForegroundEvent = event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                        event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                if (!isForegroundEvent) continue
                if (event.timeStamp >= latestTimestamp) {
                    latestTimestamp = event.timeStamp
                    latestPackage = event.packageName
                }
            }
            latestPackage
        } catch (_: Exception) {
            null
        }
    }

    private fun getLatestPackageName(usageStats: List<UsageStats>): String? {
        val treeMap: SortedMap<Long, UsageStats> = TreeMap()
        for (usageStatsItem in usageStats) {
            treeMap[usageStatsItem.lastTimeUsed] = usageStatsItem
        }
        return treeMap.lastKey()?.let { treeMap[it]?.packageName }
    }

    private suspend fun handleValidPackage(
        packageName: String,
        enabledPackages: List<String>,
        rpcButtons: RpcButtons,
    ) {
        val aiApp = dynamicActivityDetectionEngine.identifyAiApp(packageName)
        val gameApp = dynamicActivityDetectionEngine.identifyGame(packageName)

        val shouldShow = packageName in enabledPackages || aiApp != null || gameApp != null

        if (shouldShow) {
            val appChanged = packageName != runningPackage || runningPackage == ""
            handleEnabledPackage(
                packageName = packageName,
                rpcButtons = rpcButtons,
                aiApp = aiApp,
                gameApp = gameApp,
                hasMeaningfulChange = appChanged,
            )
            runningPackage = packageName
        } else if (runningPackage != "") {
            handleDisabledPackage()
            runningPackage = ""
            activeStartTimestampMs = null
        }
    }

    /**
     * Detection Layer → Presence Engine: converts a detected foreground app into
     * an [RpcActivityPayload] and offers it to the Presence Engine for
     * arbitration. The engine debounces/dedups and the Presence Sender transmits
     * the resulting [DesiredPresence] over the Discord gateway.
     *
     * @param packageName the foreground package.
     * @param rpcButtons user-configured RPC buttons.
     * @param aiApp optional AI-app detection result.
     * @param gameApp optional game detection result.
     * @param hasMeaningfulChange true when the app changed (resets the send interval).
     */
    private suspend fun handleEnabledPackage(
        packageName: String,
        rpcButtons: RpcButtons,
        aiApp: DetectedActivityApp? = null,
        gameApp: DetectedActivityApp? = null,
        hasMeaningfulChange: Boolean = true,
    ) {
        val startMs = resolveStartTimestamp(packageName)
        if (!shouldSendNow(hasMeaningfulChange = hasMeaningfulChange)) {
            return
        }

        val detectedApp = aiApp ?: gameApp
        val isAiApp = aiApp != null
        val isGameApp = gameApp != null
        val displayName = detectedApp?.displayName
            ?: this.packageManager.getApplicationLabel(
                this.packageManager.getApplicationInfo(packageName, 0)
            ).toString()
        Log.d(LogTags.APP_DETECTION, "Sending RPC for: $packageName (label=$displayName, isGame=$isGameApp, isAI=$isAiApp)")
        val iconUrl = detectedApp?.iconUrl
        val details = if (isAiApp) "Chatting with AI" else if (isGameApp) "Playing game" else null
        val state = if (isAiApp) "Thinking..." else if (isGameApp) "In-game" else null

        // Build the activity payload for the Presence Engine.
        // largeImageSource carries the external icon URL when available;
        // ApplicationIcon (package-based) is resolved by the transport layer
        // via RpcImage.ApplicationIcon in the direct KizzyRPC path below.
        val payload = RpcActivityPayload(
            name = displayName,
            details = details,
            state = state,
            type = ActivityTypeResolver.resolve(
                packageName = packageName,
                fallback = Prefs[Prefs.CUSTOM_ACTIVITY_TYPE, ActivityTypeResolver.PLAYING],
                useAutomaticDetection = Prefs[Prefs.AUTO_ACTIVITY_TYPE, true],
            ),
            largeImageSource = iconUrl,
            smallImageSource = null,
            startTimestamp = startMs,
            status = Prefs[Prefs.CUSTOM_ACTIVITY_STATUS, "dnd"],
            source = "app_detection",
        )

        // Offer to the Presence Engine. The engine arbitrates priority, debounces,
        // and dedups before the Presence Sender transmits over the gateway.
        try {
            presenceSink.tryEmit(payload)
        } catch (_: Exception) {
            // Sink overflow — the previous payload is still pending; skip this cycle.
        }

        // Direct KizzyRPC path (kept for backward compatibility with presence-config
        // tracking used by profile preview). This mutates builder state and sends
        // immediately; the Presence Sender path above is the architecture-forward
        // route and uses deduplication so duplicate gateway sends are avoided.
        kizzyRPC?.apply {
            setName(displayName)
            setDetails(details)
            setState(state)
            setStartTimestamps(startMs)
            setStatus(Prefs[Prefs.CUSTOM_ACTIVITY_STATUS, "dnd"])
            setLargeImage(
                iconUrl?.let { RpcImage.ExternalImage(it) }
                    ?: RpcImage.ApplicationIcon(packageName, this@AppDetectionService)
            )
            clearButtons()
            if (Prefs[Prefs.USE_RPC_BUTTONS, false]) {
                with(rpcButtons) {
                    setButton1(button1.takeIf { it.isNotEmpty() }, button1Url.takeIf { it.isNotEmpty() })
                    setButton2(button2.takeIf { it.isNotEmpty() }, button2Url.takeIf { it.isNotEmpty() })
                }
            }
        }

        kizzyRPC?.updateRPC(
            CommonRpc(
                name = displayName,
                type = ActivityTypeResolver.resolve(
                    packageName = packageName,
                    fallback = Prefs[Prefs.CUSTOM_ACTIVITY_TYPE, ActivityTypeResolver.PLAYING],
                    useAutomaticDetection = Prefs[Prefs.AUTO_ACTIVITY_TYPE, true],
                ),
                songTitle = details,
                artistName = state,
                largeImage = iconUrl?.let { RpcImage.ExternalImage(it) }
                    ?: RpcImage.ApplicationIcon(packageName, this@AppDetectionService),
                time = Timestamps(start = startMs),
                packageName = packageName,
                appPackage = packageName
            ),
            enableTimestamps = true,
            priority = 4,
        )

        val detectedType = ActivityTypeResolver.resolve(
            packageName = packageName,
            fallback = Prefs[Prefs.CUSTOM_ACTIVITY_TYPE, ActivityTypeResolver.PLAYING],
            useAutomaticDetection = Prefs[Prefs.AUTO_ACTIVITY_TYPE, true],
        )
        rpcManager.setCurrentPresenceConfig(
            RpcConfig(
                instanceId = "app_detection_rpc",
                name = displayName,
                songTitle = details.orEmpty(),
                artistName = state.orEmpty(),
                type = detectedType.toString(),
                timestampsStart = startMs.toString(),
                timestampsStop = "",
                largeImg = (iconUrl?.let { RpcImage.ExternalImage(it) }
                    ?: RpcImage.ApplicationIcon(packageName, this@AppDetectionService)).toUrlString().orEmpty(),
            ),
            "app_detection_rpc"
        )

        notificationManager.notify(
            Constants.NOTIFICATION_ID_APP_DETECTION,
            notificationBuilder
                .setContentText(detectedApp?.displayName ?: packageName)
                .setLargeIcon(
                    iconUrl?.let { RpcImage.ExternalImage(it) }
                        ?: RpcImage.ApplicationIcon(packageName, this@AppDetectionService),
                    this@AppDetectionService
                )
                .build()
        )
    }

    private suspend fun handleDisabledPackage() {
        if (kizzyRPC?.isRpcRunning() == true) {
            kizzyRPC?.clearPresence()
        }
        // Offer an empty payload to the Presence Engine so the Presence Sender
        // clears Discord presence for App Detection.
        try {
            presenceSink.tryEmit(RpcActivityPayload(source = "app_detection"))
        } catch (_: Exception) {
            // Sink overflow — skip.
        }
        notificationManager.notify(Constants.NOTIFICATION_ID_APP_DETECTION, createDefaultNotification())
    }

    private fun createDefaultNotification(): Notification {
        return Notification.Builder(this, Constants.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_apps)
            .setContentTitle(getString(R.string.service_enabled))
            .addAction(R.drawable.ic_apps, getString(R.string.exit), pendingIntent)
            .addAction(R.drawable.ic_apps, getString(R.string.restart), restartPendingIntent)
            .build()
    }

    private fun createStopIntent(): Intent {
        val stopIntent = Intent(this, AppDetectionService::class.java)
        stopIntent.action = Constants.ACTION_STOP_SERVICE
        return stopIntent
    }

    private fun createRestartIntent(): Intent {
        val restartIntent = Intent(this, AppDetectionService::class.java)
        restartIntent.action = Constants.ACTION_RESTART_SERVICE
        return restartIntent
    }

    private fun createPendingIntent(stopIntent: Intent): PendingIntent {
        return PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        private const val EVENT_LOOKBACK_MS = 30000L

        val EXCLUDED_APPS = listOf("com.my.kizzy", "com.my.kizzy.enhanced", "com.discord")

        internal const val TAG = "AppDetectionService"
    }
}

/**
 * Helper for showing/cancelling per-instance clone notification cards
 * (Media / Manual / Custom clones). Each clone gets its own incrementing
 * notification ID so multiple clones show separate cards.
 */
object CloneNotificationHelper {

    private val ids = mutableMapOf<String, Int>()
    private var nextId = Constants.NOTIFICATION_ID_CLONE_BASE
    private val lastNotificationUpdateMs = mutableMapOf<String, Long>()

    @Synchronized
    fun notificationIdFor(instanceId: String): Int =
        ids.getOrPut(instanceId) { nextId++ }

    @Synchronized
    fun release(instanceId: String): Int? = ids.remove(instanceId)

    fun show(
        context: Context,
        notificationManager: NotificationManager,
        serviceClass: Class<*>,
        instanceId: String,
        label: String,
        content: String,
        iconRes: Int = R.drawable.ic_rpc_placeholder,
        force: Boolean = false,
    ) {
        val id = notificationIdFor(instanceId)

        val stopIntent = Intent(context, serviceClass).apply {
            action = Constants.ACTION_REMOVE_INSTANCE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        val stopPendingIntent = PendingIntent.getService(
            context, id + 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val restartIntent = Intent(context, serviceClass).apply {
            action = Constants.ACTION_RESTART_SERVICE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        val restartPendingIntent = PendingIntent.getService(
            context, id + 2, restartIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val appIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(context.packageName)
        appIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val appPendingIntent = PendingIntent.getActivity(
            context, id + 3, appIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = Notification.Builder(context, Constants.CHANNEL_ID_RPC_INSTANCES)
            .setContentTitle(label.ifBlank { context.getString(R.string.custom_rpc_running) })
            .setContentText(content.ifBlank { context.getString(R.string.custom_rpc_running) })
            .setSmallIcon(iconRes)
            .setContentIntent(appPendingIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, iconRes),
                    context.getString(R.string.restart),
                    restartPendingIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, iconRes),
                    context.getString(R.string.exit),
                    stopPendingIntent
                ).build()
            )
            .build()

        val now = System.currentTimeMillis()
        if (!force && now - (lastNotificationUpdateMs[instanceId] ?: 0L) < 1000L) return
        lastNotificationUpdateMs[instanceId] = now

        notificationManager.notify(id, notification)
    }

    fun cancel(
        notificationManager: NotificationManager,
        instanceId: String,
    ) {
        release(instanceId)?.let { notificationManager.cancel(it) }
    }
}
