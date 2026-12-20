package com.himyjan.kizzy.feature_rpc_base.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.PowerManager.WakeLock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.himyjan.kizzy.data.get_current_data.app.GetForegroundPackage
import com.himyjan.kizzy.data.rpc.ActiveGameTracker
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.ConsoleAppRegistry
import com.himyjan.kizzy.data.rpc.ConsoleGameCatalog
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.preference.WidgetPatchRequest
import com.himyjan.kizzy.data.rpc.widget.WidgetUpdater
import com.himyjan.kizzy.data.rpc.widget.WidgetUpdateResult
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
import com.himyjan.kizzy.preference.Prefs.ENABLE_PROFILE_WIDGETS
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.WidgetPrefs
import com.himyjan.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import io.ktor.client.HttpClient
import jakarta.inject.Inject
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val MIN_RPC_INTERVAL: Duration = 500.milliseconds
private val MAX_RPC_IDLE_INTERVAL: Duration = 14_500.milliseconds
private val CONSOLE_DETECTION_INTERVAL: Duration = 5.seconds
private val NOTIFICATION_THROTTLE_WINDOW: Duration = 1.seconds
private val WAKELOCK_LEASE_DURATION: Duration = 10.seconds

/**
 * Foreground RPC service managing Custom RPC, Console RPC, and cloned custom instances.
 */
@AndroidEntryPoint
class CustomRpcService : Service(), RpcTargetHost {

    @Inject lateinit var json: Json
    @Inject lateinit var multiRpc: MultiRpcManager
    @Inject lateinit var rpcManager: RpcManager
    @Inject lateinit var foregroundPackage: GetForegroundPackage
    @Inject lateinit var boardManager: CustomRpcBoardManager
    @Inject lateinit var notificationManager: NotificationManager
    @Inject lateinit var widgetHttpClient: HttpClient

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)
    /** Dedicated coroutine scope for widget PATCH updates so widget failures never block RPC. */
    private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var rpcData: RpcConfig? = null
    private var wakeLock: WakeLock? = null
    private var kizzyRPC: KizzyRPC? = null
    private lateinit var widgetUpdater: WidgetUpdater

    private val lastNotificationUpdateMs = ConcurrentHashMap<String, Long>()
    private val lastNotificationSignature = ConcurrentHashMap<String, String>()

    private val customRpcs = ConcurrentHashMap<String, KizzyRPC>()
    private val customConfigs = ConcurrentHashMap<String, RpcConfig>()
    private val lastSentConfigs = ConcurrentHashMap<String, RpcConfig>()
    private val instancePacers = ConcurrentHashMap<String, RpcPacer>()
    // Tracks recent presence signature and send timestamp per instance to suppress 1ms duplicate bursts.
    private val lastSentPresenceMeta = ConcurrentHashMap<String, Pair<Int, Long>>()

    private var foregroundNotificationId: Int = Constants.NOTIFICATION_ID_CUSTOM_RPC
    private var explicitStop = false
    private var consoleMode = false
    private var consoleDetectionJob: Job? = null
    private var presenceRefreshJob: Job? = null

    @Volatile
    private var foregroundStarted = false

    private fun pacerFor(instanceId: String): RpcPacer =
        instancePacers.computeIfAbsent(instanceId) {
            RpcPacer(
                minIntervalMs = MIN_RPC_INTERVAL.inWholeMilliseconds,
                maxIdleIntervalMs = MAX_RPC_IDLE_INTERVAL.inWholeMilliseconds,
                debugTag = "CustomRpc:$instanceId",
            )
        }

    private fun notificationIdFor(instanceId: String): Int =
        if (instanceId == RPC_INSTANCE_CUSTOM || instanceId == "console_rpc") {
            Constants.NOTIFICATION_ID_CUSTOM_RPC
        } else {
            CloneNotificationHelper.notificationIdFor(instanceId)
        }

    private suspend fun <T> withWakeLock(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        // Acquire/release WakeLock on Dispatchers.IO to avoid StrictMode main-thread violations.
        val lock = wakeLock
        val acquired = if (lock != null) {
            try {
                lock.acquire(WAKELOCK_LEASE_DURATION.inWholeMilliseconds)
                true
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        try {
            block()
        } finally {
            if (acquired && lock?.isHeld == true) {
                try {
                    lock.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppUtils.registerRpcService(this)
        PauseRpcHostRegistry.register(this)
        setupWakeLock()
        ensureForegroundChannel()

        widgetUpdater = WidgetUpdater(widgetHttpClient)

        val appIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(packageName)
        appIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        val appPendingIntent = PendingIntent.getActivity(
            this,
            0,
            appIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val initialNotification = NotificationCompat.Builder(this, Constants.CHANNEL_ID)
            .setContentTitle(getString(R.string.custom_rpc_running))
            .setContentText("")
            .setSmallIcon(R.drawable.ic_rpc_placeholder)
            .setContentIntent(appPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    Constants.NOTIFICATION_ID_CUSTOM_RPC,
                    initialNotification,
                    FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(Constants.NOTIFICATION_ID_CUSTOM_RPC, initialNotification)
            }
            foregroundStarted = true
        } catch (e: Exception) {
            Log.e(LogTags.CUSTOM_RPC, "Failed to start foreground service: ${e.message}")
            foregroundStarted = false
        }
        foregroundNotificationId = Constants.NOTIFICATION_ID_CUSTOM_RPC

        // Rebind the cached per-instance sessions whenever MultiRpcManager creates a
        // fresh transport (login method switch), so Custom/Console RPC keeps sending
        // presence instead of writing to a socket closed during the switch.
        serviceScope.launch {
            multiRpc.sessionGeneration.collect { generation ->
                if (generation == 0) return@collect
                rebindCustomSessions()
            }
        }
    }

    private fun rebindCustomSessions() {
        var rebound = false
        for (id in customRpcs.keys.toList()) {
            val fresh = multiRpc.existingCustomSession(id) ?: continue
            if (fresh !== customRpcs[id]) {
                customRpcs[id] = fresh
                if (id == RPC_INSTANCE_CUSTOM || id == "console_rpc") {
                    kizzyRPC = fresh
                }
                rebound = true
            }
        }
        if (rebound) {
            Log.d(LogTags.CUSTOM_RPC, "Rebound custom RPC sessions to new transport")
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun setupWakeLock() {
        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK)
    }

    private fun ensureForegroundChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                Constants.CHANNEL_ID,
                "Custom RPC",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Custom & Console Rich Presence"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Reset explicitStop on start/restart so task-removal recovery works again after a prior stop.
        explicitStop = false
        val requestedInstanceId = intent?.getStringExtra(Constants.EXTRA_INSTANCE_ID)
            ?.takeIf { it.isNotBlank() }
        val targetId = requestedInstanceId ?: RPC_INSTANCE_CUSTOM
        val isBuiltInCustom = targetId == RPC_INSTANCE_CUSTOM || targetId == "console_rpc"
        foregroundNotificationId = notificationIdFor(targetId)

        val resolvedRpc = if (isBuiltInCustom) {
            multiRpc.customRpcSession()
        } else {
            multiRpc.customSession(targetId)
        }
        if (resolvedRpc != null) {
            customRpcs[targetId] = resolvedRpc
            if (isBuiltInCustom) {
                kizzyRPC = resolvedRpc
            }
        }

        intent?.let { readConsoleMode(it) }

        if (intent?.action == Constants.ACTION_STOP_SERVICE) {
            explicitStop = true
            WorkManagerHelper.cancelRpcRecovery(this)
            val stopInstanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                ?.takeIf { it.isNotBlank() }

            if (stopInstanceId != null && stopInstanceId != RPC_INSTANCE_CUSTOM && stopInstanceId != "console_rpc") {
                removeInstanceState(stopInstanceId)
                if (customRpcs.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                customRpcs.forEach { (id, rpc) ->
                    serviceScope.launch {
                        withWakeLock {
                            sendInstancePresence(id, rpc, customConfigs[id] ?: RpcConfig(), forceRefresh = false)
                        }
                    }
                }
                return START_STICKY
            }

            customRpcs.keys.toList().forEach { id -> removeInstanceState(id) }
            notificationManager.cancel(Constants.NOTIFICATION_ID_CUSTOM_RPC)
            rpcManager.stopAllInstancesOfType(RpcManager.RpcType.CustomRpc)
            rpcManager.stopAllInstancesOfType(RpcManager.RpcType.ConsoleRpc)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        Prefs[Prefs.ACTIVE_RPC_TYPE] = if (consoleMode) {
            RpcManager.RpcType.ConsoleRpc.name
        } else {
            RpcManager.RpcType.CustomRpc.name
        }

        Log.d(
            LogTags.CUSTOM_RPC,
            "onStartCommand: action=${intent?.action}, hasRPCExtra=${intent?.getStringExtra("RPC")?.isNotBlank() == true}",
        )

        when (intent?.action) {
            Constants.ACTION_ADD_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    val config = parseConfigExtra(intent.getStringExtra("RPC"))
                        ?: RpcConfig(name = "Custom RPC", details = "Kizzy Enhanced")
                    customConfigs[instanceId] = config
                    val rpc = multiRpc.customSession(instanceId)
                    if (rpc != null) {
                        customRpcs[instanceId] = rpc
                        serviceScope.launch {
                            withWakeLock {
                                sendInstancePresence(instanceId, rpc, config, forceRefresh = false)
                            }
                        }
                    }
                    serviceScope.launch { showInstanceNotification(instanceId, config) }
                    startPresenceRefresh()
                }
                return START_STICKY
            }

            Constants.ACTION_REMOVE_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    removeInstanceState(instanceId)
                    // Clear the stopped built-in slot's persisted config so a stale LAST_RUN_*
                    // pref cannot re-arm refreshFromServices()/restoreActiveRpc() on cold start.
                    when (instanceId) {
                        RPC_INSTANCE_CUSTOM -> Prefs[Prefs.LAST_RUN_CUSTOM_RPC] = ""
                        "console_rpc" -> Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = ""
                    }
                }
                if (customRpcs.isEmpty()) {
                    // No instances left on this service. Clear console fallback and cancel
                    // recovery so the shared service cannot be resurrected as a ghost. The
                    // global manual-stop guard is set by RpcManager.stopInstance when the last
                    // instance across ALL services is removed.
                    Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = ""
                    WorkManagerHelper.cancelRpcRecovery(this)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                customRpcs.forEach { (id, rpc) ->
                    serviceScope.launch {
                        withWakeLock {
                            sendInstancePresence(id, rpc, customConfigs[id] ?: RpcConfig(), forceRefresh = false)
                        }
                    }
                }
                return START_STICKY
            }

            Constants.ACTION_RESTART_SERVICE -> {
                val config = resolveConfigForTarget(targetId, intent.getStringExtra("RPC"))
                Log.d(LogTags.CUSTOM_RPC, "ACTION_RESTART_SERVICE: config=${config.name} for targetId=$targetId")
                customConfigs[targetId] = config
                // Skip pacer reset during startup bursts so rapid restart intents do not re-grant initial.
                val rpc = customRpcs[targetId]
                    ?: if (isBuiltInCustom) multiRpc.customRpcSession() else multiRpc.customSession(targetId)
                if (rpc != null) {
                    customRpcs[targetId] = rpc
                    serviceScope.launch {
                        withWakeLock {
                            sendInstancePresence(targetId, rpc, config, forceRefresh = false)
                        }
                    }
                }
                startConsoleDetectionIfNeeded()
                return START_STICKY
            }
        }

        val config = resolveConfigForTarget(targetId, intent?.getStringExtra("RPC"))
        customConfigs[targetId] = config
        Log.d(
            LogTags.CUSTOM_RPC,
            "onStartCommand: config=${config.name}, details=${config.details} for targetId=$targetId",
        )
        val rpc = customRpcs[targetId]
            ?: if (isBuiltInCustom) multiRpc.customRpcSession() else multiRpc.customSession(targetId)
        if (rpc != null) {
            customRpcs[targetId] = rpc
            serviceScope.launch {
                withWakeLock {
                    sendInstancePresence(targetId, rpc, config, forceRefresh = false)
                }
            }
        }
        startPresenceRefresh()
        startConsoleDetectionIfNeeded()
        return START_STICKY
    }

    private fun parseConfigExtra(rawJson: String?): RpcConfig? {
        val trimmed = rawJson?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            json.decodeFromString<RpcConfig>(trimmed)
        } catch (e: Exception) {
            Log.e(LogTags.CUSTOM_RPC, "Failed to parse RPC config JSON: ${e.message}")
            null
        }
    }

    private fun resolveConfigForTarget(targetId: String, rawExtra: String?): RpcConfig {
        parseConfigExtra(rawExtra)?.let { return it }
        customConfigs[targetId]?.let { return it }
        val savedJson = Prefs.getCustomRpcConfig(targetId).trim()
        if (savedJson.isNotEmpty()) {
            try {
                return json.decodeFromString<RpcConfig>(savedJson)
            } catch (_: Exception) {
            }
        }
        return rpcData ?: RpcConfig(name = "Custom RPC", details = "Kizzy Enhanced")
    }

    private fun removeInstanceState(instanceId: String) {
        multiRpc.closeCustomSession(instanceId)
        customRpcs.remove(instanceId)
        customConfigs.remove(instanceId)
        lastSentConfigs.remove(instanceId)
        lastSentPresenceMeta.remove(instanceId)
        instancePacers.remove(instanceId)
        lastNotificationUpdateMs.remove(instanceId)
        lastNotificationSignature.remove(instanceId)
        rpcManager.removePresenceConfig(instanceId)
        CloneNotificationHelper.cancel(notificationManager, instanceId)
        if (foregroundNotificationId == notificationIdFor(instanceId)) {
            foregroundNotificationId = customRpcs.keys.firstOrNull()?.let(::notificationIdFor)
                ?: Constants.NOTIFICATION_ID_CUSTOM_RPC
        }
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
        if (instanceId == "console_rpc" &&
            (config.name.isBlank() || (config.name == "Custom RPC" && config.details == "Kizzy Enhanced"))
        ) {
            return
        }

        val baseData = if (config.name.isBlank()) {
            config.copy(name = "Custom RPC", details = "Kizzy Enhanced")
        } else {
            config
        }
        // Skip identical duplicate payloads sent within 2s unless explicitly forced after a real change.
        val signature = baseData.hashCode()
        val nowMs = System.currentTimeMillis()
        val prevMeta = lastSentPresenceMeta[instanceId]
        if (!forceRefresh && prevMeta != null && prevMeta.first == signature && nowMs - prevMeta.second < 2_000L) {
            return
        }
        /**
         * Suppresses duplicate (changed) pacer grants within 2s of the last sent payload
         * unless explicitly forced or after the burst window passes.
         */
        val previousConfig = lastSentConfigs[instanceId]
        // Avoid 500ms startup (changed) bursts when a presence payload was just dispatched.
        val sentRecently = prevMeta != null && (System.currentTimeMillis() - prevMeta.second) < 2_000L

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
        val hasMeaningfulChange = data != previousConfig && (!sentRecently || forceRefresh)

        if (!pacerFor(instanceId).acquireSendSlot(hasMeaningfulChange = hasMeaningfulChange, forceRefresh = forceRefresh && hasMeaningfulChange)) {
            return
        }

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
        val presenceName = multiRpc.uniqueActivityName(basePresenceName, instanceId)

        rpc.clearButtons()
        rpc.setName(presenceName)
        rpc.setPartySize(data.partyCurrentSize.toIntOrNull(), data.partyMaxSize.toIntOrNull())
        rpc.setStatus(data.status?.takeIf { it.isNotEmpty() })
        val resolvedType = data.type.toIntOrNull() ?: ActivityTypeResolver.PLAYING
        Log.d(
            LogTags.CUSTOM_RPC,
            "Sending presence for $instanceId: name='${data.name}', details='${data.details}', state='${data.state}', type=$resolvedType",
        )
        rpc.setType(resolvedType)
        rpc.setPlatform(data.platform.takeIf { it.isNotBlank() })
        rpc.setDetails(data.details.ifEmpty { null })
        rpc.setState(data.state.ifEmpty { null })

        if (Prefs[Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID, false]) {
            Prefs[Prefs.MANUAL_RPC_APPLICATION_ID, ""].takeIf { it.isNotBlank() }?.let { customAppId ->
                rpc.setApplicationId(customAppId)
            }
        }
        if (Prefs[Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true]) {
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
            if (showCover) {
                data.largeImage.toRpcImage()
            } else {
                Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE, ""].takeIf { it.isNotEmpty() }
                    ?.let { RpcImage.ExternalImage(it) }
            },
            data.largeText,
        )
        rpc.setSmallImage(
            if (showCover) {
                data.smallImage.toRpcImage()
            } else {
                Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL, ""].takeIf { it.isNotEmpty() }
                    ?.let { RpcImage.ExternalImage(it) }
            },
            data.smallText,
        )
        rpc.setSmallUrl(data.smallUrl)
        rpc.setStreamUrl(data.url.takeIf { it.isNotBlank() })
        // Record dispatch attempt timestamp so transient false returns during socket warmup do not trigger 500ms (changed) bursts.
        lastSentPresenceMeta[instanceId] = signature to nowMs
        val sent = rpc.build(forceRefresh = forceRefresh || hasMeaningfulChange, priority = 2)
        if (sent) {
            lastSentConfigs[instanceId] = data
            rpcManager.setCurrentPresenceConfig(data, instanceId)
            // Custom Profile Widget update — isolated coroutine so widget failures
            // never block RPC. forceRefresh = true so manual pushes bypass the
            // 30s media debounce while still respecting any active 429 backoff.
            if (Prefs[ENABLE_PROFILE_WIDGETS, false]) {
                widgetScope.launch {
                    try {
                        val configs = WidgetPrefs.getWidgetConfigsForTrigger(
                            this@CustomRpcService,
                            "custom",
                        )
                        configs.forEach { config ->
                            widgetUpdater.updateWidget(
                                config = config,
                                request = WidgetPatchRequest.fromDynamic(
                                    dynamicValues = mapOf(
                                        "details" to JsonPrimitive(data.details.orEmpty()),
                                        "state" to JsonPrimitive(data.state.orEmpty()),
                                    ),
                                ),
                                forceRefresh = true,
                                onAutoPaused = { paused ->
                                    WidgetPrefs.setWidgetAutoPausedFor403(
                                        context = this@CustomRpcService,
                                        appId = paused.appId,
                                        providerIssuedUserId =
                                            paused.providerIssuedUserId,
                                        autoPaused = true,
                                    )
                                },
                            )
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        showInstanceNotification(instanceId, data)
    }

    private suspend fun showInstanceNotification(instanceId: String, data: RpcConfig) {
        val title = data.name.ifBlank { getString(R.string.custom_rpc_running) }
        val text = listOfNotNull(data.details, data.state)
            .joinToString(" · ")
            .ifBlank { getString(R.string.custom_rpc_running) }
        val signature = "$title|$text|${data.largeImage}"

        val now = System.currentTimeMillis()
        val lastMs = lastNotificationUpdateMs[instanceId] ?: 0L
        val elapsedSinceLastNotify = (now - lastMs).coerceAtLeast(0L).milliseconds
        if (lastNotificationSignature[instanceId] == signature && elapsedSinceLastNotify < NOTIFICATION_THROTTLE_WINDOW) {
            return
        }
        if (elapsedSinceLastNotify < NOTIFICATION_THROTTLE_WINDOW) {
            return
        }

        val instanceNotificationId = notificationIdFor(instanceId)
        val stopIntent = Intent(this@CustomRpcService, CustomRpcService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        val stopPendingIntent = PendingIntent.getService(
            this@CustomRpcService,
            instanceNotificationId + 1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val restartIntent = Intent(this@CustomRpcService, CustomRpcService::class.java).apply {
            action = Constants.ACTION_RESTART_SERVICE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
            putExtra("RPC", json.encodeToString(data))
            putExtra(EXTRA_CONSOLE_RPC, consoleMode)
        }
        val restartPendingIntent = PendingIntent.getService(
            this@CustomRpcService,
            instanceNotificationId + 2,
            restartIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val appIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(packageName)
        appIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        val appPendingIntent = PendingIntent.getActivity(
            this@CustomRpcService,
            instanceNotificationId + 3,
            appIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification = Notification.Builder(this@CustomRpcService, Constants.CHANNEL_ID_RPC_INSTANCES)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_rpc_placeholder)
            .setContentIntent(appPendingIntent)
            .addAction(
                Notification.Action.Builder(
                    IconCompat.createWithResource(this@CustomRpcService, R.drawable.ic_rpc_placeholder).toIcon(this@CustomRpcService),
                    getString(R.string.restart),
                    restartPendingIntent,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    IconCompat.createWithResource(this@CustomRpcService, R.drawable.ic_rpc_placeholder).toIcon(this@CustomRpcService),
                    getString(R.string.exit),
                    stopPendingIntent,
                ).build(),
            )
            .setLargeIcon(data.largeImage.toRpcImage(), this@CustomRpcService)
            .build()

        lastNotificationUpdateMs[instanceId] = now
        lastNotificationSignature[instanceId] = signature
        notificationManager.notify(instanceNotificationId, notification)
    }

    /**
     * Periodically checks custom/console RPC instances so stale sessions stay alive
     * without forcing unnecessary Discord presence dispatches when nothing changed.
     */
    private fun startPresenceRefresh() {
        if (presenceRefreshJob?.isActive == true) return
        presenceRefreshJob = serviceScope.launch {
            while (isActive) {
                // Wait longer than MAX_RPC_IDLE_INTERVAL so idle refreshes do not fire back-to-back with pacer ticks.
                delay(MAX_RPC_IDLE_INTERVAL * 2)
                try {
                    withWakeLock {
                        customRpcs.forEach { (id, rpc) ->
                            sendInstancePresence(
                                id,
                                rpc,
                                customConfigs[id] ?: RpcConfig(name = "Custom RPC", details = "Kizzy Enhanced"),
                                forceRefresh = false,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startConsoleDetectionIfNeeded() {
        if (!consoleMode || !Prefs[Prefs.CONSOLE_RPC_AUTO_DETECT, true]) return
        if (consoleDetectionJob?.isActive == true) return

        consoleDetectionJob = serviceScope.launch {
            while (isActive) {
                try {
                    if (Prefs[Prefs.CONSOLE_RPC_AUTO_DETECT, true]) {
                        withContext(Dispatchers.IO) {
                            refreshDetectedConsole()
                        }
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
        Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = json.encodeToString(updated)
        serviceScope.launch {
            withWakeLock {
                sendPresenceAndNotification(RPC_INSTANCE_CUSTOM, forceRefresh = true)
            }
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
            resolveConfigForTarget(instanceId, null)
        }

        val isBuiltInCustom = instanceId == RPC_INSTANCE_CUSTOM || instanceId == "console_rpc"
        val rpc = customRpcs[instanceId]
            ?: if (isBuiltInCustom) multiRpc.customRpcSession() else multiRpc.customSession(instanceId)
        if (rpc != null) {
            customRpcs[instanceId] = rpc
            sendInstancePresence(instanceId, rpc, rawRpcData, forceRefresh)
        }
    }

    override fun onDestroy() {
        // If this is an explicit stop, cancel pending recovery here as well. onTaskRemoved
        // may fire after onDestroy when the app is swiped away; without this and the durable
        // Prefs guard, a queued RpcRecoveryHiltWorker rebuilds the stopped "ghost" presence.
        if (explicitStop || Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false]) {
            WorkManagerHelper.cancelRpcRecovery(this)
        }
        consoleDetectionJob?.cancel()
        consoleDetectionJob = null
        presenceRefreshJob?.cancel()
        presenceRefreshJob = null

        customRpcs.keys.toList().forEach { CloneNotificationHelper.cancel(notificationManager, it) }
        notificationManager.cancel(foregroundNotificationId)
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }

        // Track RPCs already closed via MultiRpcManager.closeCustomSession (which calls launchCloseSafely) to avoid double-closing.
        val closedViaMultiRpc = customRpcs.values.toSet()
        val fallbackRpcs = (listOfNotNull(kizzyRPC) - closedViaMultiRpc).distinct()
        customRpcs.keys.toList().forEach { multiRpc.closeCustomSession(it) }
        (customRpcs.keys + listOfNotNull(kizzyRPC?.let { RPC_INSTANCE_CUSTOM }))
            .distinct()
            .forEach { rpcManager.removePresenceConfig(it) }

        customRpcs.clear()
        customConfigs.clear()
        lastSentConfigs.clear()
        instancePacers.clear()
        lastNotificationUpdateMs.clear()
        lastNotificationSignature.clear()
        kizzyRPC = null

        serviceScope.cancel()
        widgetScope.cancel()
        AppUtils.unregisterRpcService(this)
        PauseRpcHostRegistry.unregister(this)

        // Only close fallback RPC handles not managed by closeCustomSession, using a SupervisorJob scope.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            fallbackRpcs.forEach { rpc ->
                try {
                    rpc.clearPresence()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                try {
                    rpc.closeRPC()
                } catch (_: Exception) {
                }
            }
        }

        wakeLock?.let { lock ->
            if (lock.isHeld) {
                try {
                    lock.release()
                } catch (_: Exception) {
                }
            }
        }
        wakeLock = null
        super.onDestroy()
    }

    override fun onTaskRemoved(intent: Intent?) {
        // Guard against both the in-memory explicit-stop flag and the durable preference.
        // The preference survives service teardown/process death, so an intentional "turn
        // off all RPC" can never be undone by a swiped-from-Recents recovery schedule.
        val userStoppedAllRpc = Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false] ||
            Prefs[Prefs.RPC_LOGOUT_SUPPRESSED, false]
        if (!explicitStop && !userStoppedAllRpc) {
            Log.d(LogTags.CUSTOM_RPC, "onTaskRemoved: app swiped from Recents - scheduling RPC recovery")
            WorkManagerHelper.scheduleRpcRecovery(this)
        } else {
            Log.d(
                LogTags.CUSTOM_RPC,
                "onTaskRemoved: explicit stop / manual stop guard active, skipping RPC recovery scheduling",
            )
            WorkManagerHelper.cancelRpcRecovery(this)
        }
        super.onTaskRemoved(intent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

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
            try {
                customRpcs[instanceId]?.clearPresence()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    override suspend fun resumeClonedRpcAfterMedia(instanceId: String) {
        serviceScope.launch {
            val config = customConfigs[instanceId] ?: return@launch
            val rpc = customRpcs[instanceId] ?: return@launch
            withWakeLock {
                sendInstancePresence(instanceId, rpc, config, forceRefresh = true)
            }
        }
    }

    companion object {
        const val WAKELOCK = "kizzy:CustomRPC"
        const val EXTRA_CONSOLE_RPC = "CONSOLE_RPC"
    }
}
