package com.himyjan.kizzy.feature_rpc_base.services

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.himyjan.kizzy.data.get_current_data.app.GetCurrentlyRunningApp
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.data.rpc.DynamicActivityDetectionEngine
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.LastPresence
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.BuildConfig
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Foreground RPC service that detects the current foreground Android app and drives
 * Discord Rich Presence updates and keepalives for one or more `app_detection_rpc` instances.
 */
@AndroidEntryPoint
class AppDetectionRpcService : Service() {

    @Inject
    lateinit var json: Json

    @Inject
    lateinit var rpcManager: RpcManager

    @Inject
    lateinit var multiRpc: MultiRpcManager

    @Inject
    lateinit var getCurrentlyRunningApp: GetCurrentlyRunningApp

    @Inject
    lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine

    // SupervisorJob isolates errors in individual detection/RPC ticks so a transient failure
    // does not cancel sibling tasks or tear down the service coroutine scope.
    private val serviceJob = SupervisorJob()

    // Main.immediate ensures deterministic coroutine launch/cancellation on the main thread,
    // while blocking UsageStats/PackageManager/preference/network work is offloaded to IO.
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    // Serializes state transitions and RPC calls across onStartCommand, onDestroy, and the poll loop
    // to prevent race conditions when instances are added/removed concurrently with a tick.
    private val stateMutex = Mutex()

    private var pollJob: Job? = null

    // Tracks all active instance IDs and their bound KizzyRPC transport sessions.
    // ConcurrentHashMap forbids null keys/values, so only resolved sessions are stored.
    private val instanceSessions = ConcurrentHashMap<String, KizzyRPC>()
    private var currentInstanceId: String = DEFAULT_INSTANCE_ID
    private var activeRpc: KizzyRPC? = null
    private var activeNotificationId: Int = Constants.NOTIFICATION_ID_APP_DETECTION

    // Tracks foreground app state so we only invoke updateRPC() on meaningful state changes
    // and use build(forceRefresh = false) as a lightweight heartbeat while unchanged.
    private var activeAppOverride: Boolean = false
    private var detectedAppPackage: String? = null

    // Epoch start timestamp (ms) kept as Long so startMs can anchor presenceKey and RpcConfig.timestampsStart.
    private var detectedAppStartMs: Long? = null
    private var lastSentPresenceKey: String? = null
    private var lastHadPresence: Boolean = false

    // Cached payload for heartbeats. This service sends presence via updateRPC(), which builds
    // directly from CommonRpc, so KizzyRPC.build() cannot be used (its activityName is unset).
    private var lastPublishedAppRpc: CommonRpc? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()

        // Play flavor disables App Detection (ENABLE_APP_DETECTION=false) because
        // Usage Access (PACKAGE_USAGE_STATS) is not declared. Abort immediately so
        // the foreground service does not run without being able to detect apps.
        if (!BuildConfig.ENABLE_APP_DETECTION) {
            Log.d(LogTags.APP_DETECTION, "ENABLE_APP_DETECTION is false — App Detection RPC cannot run in this flavor. Stopping service immediately.")
            stopSelf()
            return
        }

        startForegroundNotification(activeNotificationId)

        // Ensure a default session is bound right away even before an ACTION_ADD_INSTANCE intent arrives.
        val defaultSession = resolveSessionForInstance(DEFAULT_INSTANCE_ID)
        if (defaultSession != null) {
            instanceSessions.putIfAbsent(DEFAULT_INSTANCE_ID, defaultSession)
        } else {
            Log.w(LogTags.APP_DETECTION, "Default session unavailable; App Detection will stay idle until configured")
        }
        if (activeRpc == null) {
            activeRpc = defaultSession
        }

        startDetectionLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestedNotificationId = intent
            ?.getIntExtra(Constants.EXTRA_NOTIFICATION_ID, Constants.NOTIFICATION_ID_APP_DETECTION)
            ?.takeIf { it > 0 }
            ?: Constants.NOTIFICATION_ID_APP_DETECTION

        when (intent?.action) {
            Constants.ACTION_STOP_SERVICE -> {
                // Clear active presence across bound sessions before stopping the foreground service.
                serviceScope.launch {
                    stateMutex.withLock {
                        clearPresenceAcrossAllSessionsLocked()
                        pollJob?.cancel()
                        pollJob = null
                    }
                    // Best practice: remove the foreground notification on every stop path.
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            Constants.ACTION_ADD_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                    ?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_INSTANCE_ID

                activeNotificationId = requestedNotificationId
                startForegroundNotification(activeNotificationId)

                serviceScope.launch {
                    stateMutex.withLock {
                        currentInstanceId = instanceId
                        val session = resolveSessionForInstance(instanceId)
                        if (session != null) {
                            instanceSessions[instanceId] = session
                        } else {
                            instanceSessions.remove(instanceId)
                        }
                        activeRpc = session

                        // Reset cached presence key so the newly added/updated instance pushes promptly.
                        lastSentPresenceKey = null
                        Log.d(LogTags.APP_DETECTION, "AppDetectionService instance added: $instanceId")

                        // Restart the polling loop if it was stopped or not yet active.
                        if (pollJob?.isActive != true) {
                            startDetectionLoopLocked()
                        }
                    }
                }
            }

            Constants.ACTION_REMOVE_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                    ?.takeIf { it.isNotBlank() }

                if (instanceId != null) {
                    serviceScope.launch {
                        stateMutex.withLock {
                            val removedSession = instanceSessions.remove(instanceId)
                            Log.d(LogTags.APP_DETECTION, "AppDetectionService instance removed: $instanceId")

                            // Clear presence on the removed instance's RPC session if present.
                            if (removedSession != null) {
                                runCatching { removedSession.clearPresence() }
                                    .onFailure { err ->
                                        if (err is CancellationException) throw err
                                        Log.w(
                                            LogTags.APP_DETECTION,
                                            "Failed clearing presence for removed instance $instanceId: ${err.message.orEmpty()}",
                                        )
                                    }
                            }

                            // Reassign activeRpc to another remaining instance, or clear state if none remain.
                            if (instanceSessions.isEmpty()) {
                                activeRpc = null
                                lastHadPresence = false
                                lastSentPresenceKey = null
                                resetTrackedAppState()
                            } else if (currentInstanceId == instanceId) {
                                val nextEntry = instanceSessions.entries.first()
                                currentInstanceId = nextEntry.key
                                activeRpc = nextEntry.value
                                lastSentPresenceKey = null
                            }
                        }
                    }
                }
            }

            else -> {
                if (intent?.hasExtra(Constants.EXTRA_NOTIFICATION_ID) == true) {
                    activeNotificationId = requestedNotificationId
                    startForegroundNotification(activeNotificationId)
                }
            }
        }
        return START_STICKY
    }

    /**
     * Resolves the KizzyRPC session from MultiRpcManager for [instanceId].
     * Uses the dedicated appDetectionSession() for the default instance and customSession(instanceId) for clones.
     */
    private fun resolveSessionForInstance(instanceId: String): KizzyRPC? {
        return if (instanceId == DEFAULT_INSTANCE_ID) {
            multiRpc.appDetectionSession()
        } else {
            multiRpc.customSession(instanceId)
        }
    }

    private fun startDetectionLoop() {
        serviceScope.launch {
            stateMutex.withLock {
                startDetectionLoopLocked()
            }
        }
    }

    private fun startDetectionLoopLocked() {
        pollJob?.cancel()
        pollJob = serviceScope.launch {
            while (isActive) {
                try {
                    stateMutex.withLock {
                        tickAppDetectionLocked()
                    }
                } catch (e: CancellationException) {
                    // Always rethrow CancellationException to preserve structured coroutine cancellation.
                    throw e
                } catch (e: Exception) {
                    Log.w(LogTags.APP_DETECTION, "Detection loop error: ${e.message.orEmpty()}")
                }
                // Pass a typed Duration directly to coroutine delay rather than raw milliseconds.
                delay(POLL_INTERVAL)
            }
        }
    }

    /**
     * Evaluates the current foreground app and either sends an updated RPC payload,
     * sends a lightweight keepalive via build(), or clears stale presence.
     */
    private suspend fun tickAppDetectionLocked() {
        val rpc = activeRpc ?: return

        // If GET_USAGE_STATS is revoked or app detection is disabled, clear any active presence.
        if (!hasUsageStatsPermission() || !isAppDetectionEnabled()) {
            if (lastHadPresence) {
                clearActivePresenceLocked(rpc)
            }
            resetTrackedAppState()
            return
        }

        // Query UsageStats / PackageManager on Dispatchers.IO so the main thread stays responsive.
        val runningApp = withContext(Dispatchers.IO) {
            getCurrentlyRunningApp()
        }

        // Skip empty package names or explicitly excluded packages.
        if (runningApp.packageName.isBlank() || runningApp.packageName in EXCLUDED_APPS) {
            if (lastHadPresence) {
                clearActivePresenceLocked(rpc)
            }
            resetTrackedAppState()
            return
        }

        // Determine if the foreground package matches a game, AI app, or user-enabled app,
        // offloading preference reads/JSON parsing to Dispatchers.IO as well.
        val (isGameApp, isAiApp, enabledApps) = withContext(Dispatchers.IO) {
            Triple(
                dynamicActivityDetectionEngine.identifyGame(runningApp.packageName) != null,
                dynamicActivityDetectionEngine.identifyAiApp(runningApp.packageName) != null,
                loadEnabledApps(),
            )
        }
        val shouldShowPresence = isGameApp || isAiApp || runningApp.packageName in enabledApps

        if (!shouldShowPresence) {
            if (lastHadPresence) {
                clearActivePresenceLocked(rpc)
            }
            resetTrackedAppState()
            return
        }

        val nowMs = System.currentTimeMillis()
        val appChanged = runningApp.packageName != detectedAppPackage || !activeAppOverride
        if (appChanged) {
            detectedAppPackage = runningApp.packageName
            detectedAppStartMs = nowMs
            activeAppOverride = true
        }

        val appLabel = runningApp.name.takeIf { it.isNotBlank() } ?: runningApp.packageName
        val activityType = ActivityTypeResolver.resolve(
            packageName = runningApp.packageName,
            fallback = ActivityTypeResolver.PLAYING,
        )
        // Use the detected app name as the activity title, with a collision-safe suffix so
        // Discord does not merge this card with another instance showing the same app.
        val presenceName = multiRpc.uniqueActivityName(buildPresenceName(appLabel), currentInstanceId)
        val details = when {
            isGameApp -> "Playing game"
            isAiApp -> "Chatting with AI"
            else -> null
        }
        val state = when {
            isGameApp -> "In-game"
            isAiApp -> "Thinking..."
            else -> null
        }
        val startMs = detectedAppStartMs ?: nowMs

        // Derive elapsed time since foreground start as a non-negative Duration for CommonRpc.startOffset.
        val elapsedOffset: Duration = (nowMs - startMs).coerceAtLeast(0L).milliseconds
        val presenceKey = "$currentInstanceId|${runningApp.packageName}|$presenceName|$details|$state|$startMs"

        if (appChanged || presenceKey != lastSentPresenceKey) {
            // Send a full presence update only when the tracked app or metadata changes.
            val commonRpc = CommonRpc(
                name = presenceName,
                // Honour the per-app activity type chosen in App Detection (e.g. Listening),
                // falling back to Playing for apps without an override.
                type = activityType,
                details = details,
                state = state,
                // Pass the resolved app icon so Discord shows the game/app artwork.
                largeImage = runningApp.largeImage,
                startOffset = elapsedOffset,
                endOffset = null,
                statusDisplayType = null,
                packageName = runningApp.packageName,
                appName = appLabel,
            )

            rpc.updateRPC(
                commonRpc = commonRpc,
                enableTimestamps = true,
                status = null,
                forceRefresh = appChanged,
                priority = APP_DETECTION_PRIORITY,
            )

            lastSentPresenceKey = presenceKey
            lastHadPresence = true
            lastPublishedAppRpc = commonRpc

            // Record the current RpcConfig snapshot so UI/state observers stay synchronized.
            val rpcConfig = RpcConfig(
                name = presenceName,
                details = details.orEmpty(),
                state = state.orEmpty(),
                type = "0",
                timestampsStart = startMs.toString(),
                timestampsStop = "",
                status = null,
                instanceId = currentInstanceId,
            )
            LastPresence.rememberExperimental(rpcConfig)
            rpcManager.setCurrentPresenceConfig(rpcConfig, currentInstanceId)
        } else if (lastHadPresence) {
            if (rpc.isRpcRunning()) {
                // Re-apply the cached app presence with a refreshed elapsed offset. build() skips
                // because this service never populates KizzyRPC's builder activityName.
                lastPublishedAppRpc?.let { cached ->
                    val freshStartMs = detectedAppStartMs?.let { start -> (nowMs - start).coerceAtLeast(0L) }
                    rpc.updateRPC(
                        commonRpc = if (freshStartMs != null) {
                            cached.copy(startOffset = freshStartMs.milliseconds)
                        } else cached,
                        enableTimestamps = true,
                        forceRefresh = false,
                        priority = APP_DETECTION_PRIORITY,
                    )
                }
            } else {
                // Clear cached key if the session was recreated/stopped so the next tick pushes fresh state.
                lastSentPresenceKey = null
            }
        }
    }

    /**
     * Appends the configured clone label for secondary instances so Discord displays
     * distinct activities instead of merging identical application titles.
     */
    private fun buildPresenceName(appLabel: String): String {
        if (currentInstanceId != DEFAULT_INSTANCE_ID) {
            val cloneLabel = Prefs.getHomeRpcInstances()
                .firstOrNull { it.id == currentInstanceId }
                ?.label
                ?.takeIf { it.isNotBlank() }
            if (cloneLabel != null && !appLabel.contains(cloneLabel)) {
                return "$appLabel • $cloneLabel"
            }
        }
        return appLabel
    }

    private suspend fun clearActivePresenceLocked(rpc: KizzyRPC) {
        try {
            rpc.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LogTags.APP_DETECTION, "Failed to clear presence: ${e.message.orEmpty()}")
        } finally {
            lastHadPresence = false
            lastSentPresenceKey = null
            lastPublishedAppRpc = null
        }
    }

    private suspend fun clearPresenceAcrossAllSessionsLocked() {
        val sessions = buildSet {
            activeRpc?.let { add(it) }
            instanceSessions.values.forEach(::add)
        }
        for (session in sessions) {
            runCatching { session.clearPresence() }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    Log.w(LogTags.APP_DETECTION, "Error clearing session presence: ${err.message.orEmpty()}")
                }
        }
        instanceSessions.clear()
        activeRpc = null
        lastHadPresence = false
        lastSentPresenceKey = null
        lastPublishedAppRpc = null
        resetTrackedAppState()
    }

    private fun resetTrackedAppState() {
        activeAppOverride = false
        detectedAppPackage = null
        detectedAppStartMs = null
        lastSentPresenceKey = null
        lastPublishedAppRpc = null
    }

    @Suppress("DEPRECATION")
    private fun hasUsageStatsPermission(): Boolean {
        val appOps = getSystemService(AppOpsManager::class.java) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName,
            )
        } else {
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName,
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun isAppDetectionEnabled(): Boolean {
        // The App Detection RPC is enabled while its own RPC type is active. The Media RPC
        // "Show Apps & Games" setting is a separate feature and must not gate this service.
        // Check persisted instance IDs too: the in-memory flow can be stale when the service
        // is started from a shortcut/tile rather than through RpcManager.switchTo().
        return RpcManager.RpcType.AppDetectionRpc in rpcManager.activeRpc.value ||
            Prefs.getActiveRpcInstanceIds().contains(DEFAULT_INSTANCE_ID)
    }

    private fun loadEnabledApps(): List<String> {
        return runCatching {
            val raw = Prefs[Prefs.ENABLED_APPS, "[]"]
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<String>>(raw)
        }.getOrDefault(emptyList())
    }

    private fun startForegroundNotification(notificationId: Int) {
        val stopIntent = Intent(this, AppDetectionRpcService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
        }
        val pendingStop = PendingIntent.getService(
            this,
            notificationId,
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
                notificationId,
                notification,
                FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(notificationId, notification)
        }
    }

    override fun onDestroy() {
        // Cancel polling and child coroutines, then cancel the foreground notification.
        pollJob?.cancel()
        serviceScope.cancel()
        instanceSessions.clear()
        activeRpc = null

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.cancel(activeNotificationId)
        super.onDestroy()
    }

    companion object {
        private val POLL_INTERVAL: Duration = 2.seconds
        private const val DEFAULT_INSTANCE_ID = "app_detection_rpc"
        private const val APP_DETECTION_PRIORITY = 4
        val EXCLUDED_APPS: Set<String> = emptySet()
    }
}