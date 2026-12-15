package com.himyjan.kizzy.feature_rpc_base.services

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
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
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.feature_rpc_base.BuildConfig
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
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

/**
 * Foreground RPC service that detects the foreground Android application and drives
 * Discord Rich Presence updates and elapsed-time refreshes for `app_detection_rpc` instances.
 */
@AndroidEntryPoint
class AppDetectionRpcService : Service() {

    @Inject lateinit var json: Json
    @Inject lateinit var rpcManager: RpcManager
    @Inject lateinit var multiRpc: MultiRpcManager
    @Inject lateinit var getCurrentlyRunningApp: GetCurrentlyRunningApp
    @Inject lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine

    private var explicitStop = false
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    // Serializes instance mutations, stop/clear operations, and detection ticks.
    private val stateMutex = Mutex()

    private var pollJob: Job? = null

    private val instanceSessions = ConcurrentHashMap<String, KizzyRPC>()
    private var currentInstanceId: String = DEFAULT_INSTANCE_ID
    private var activeRpc: KizzyRPC? = null
    private var activeNotificationId: Int = Constants.NOTIFICATION_ID_APP_DETECTION

    private var activeAppOverride: Boolean = false
    private var detectedAppPackage: String? = null
    private var detectedAppStartMs: Long? = null
    private var lastSentPresenceKey: String? = null
    private var lastHadPresence: Boolean = false
    private var lastPublishedAppRpc: CommonRpc? = null
    // Tracks last elapsed-only PRESENCE_UPDATE to avoid 4s background churn while keeping timers fresh.
    private var lastElapsedRefreshMs: Long = 0L

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!explicitStop) {
            // Schedule WorkManager recovery when swiped from Recents without an explicit stop.
            WorkManagerHelper.scheduleRpcRecovery(this)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()

        if (!BuildConfig.ENABLE_APP_DETECTION) {
            Log.d(
                LogTags.APP_DETECTION,
                "ENABLE_APP_DETECTION is false — App Detection RPC disabled in this build; stopping service.",
            )
            stopSelf()
            return
        }

        ensureNotificationChannel()
        startForegroundNotification(activeNotificationId)

        val defaultSession = resolveSessionForInstance(DEFAULT_INSTANCE_ID)
        if (defaultSession != null) {
            instanceSessions[DEFAULT_INSTANCE_ID] = defaultSession
            activeRpc = defaultSession
        } else {
            Log.w(LogTags.APP_DETECTION, "Default session unavailable; waiting for configuration")
        }

        startDetectionLoop()

        // Rebind cached per-instance sessions when MultiRpcManager creates a fresh
        // transport (login method switch) so App Detection presence keeps flowing.
        serviceScope.launch {
            multiRpc.sessionGeneration.collect { generation ->
                if (generation == 0) return@collect
                stateMutex.withLock {
                    for ((instanceId, cached) in instanceSessions.entries.toList()) {
                        // Rebind to an already-created session only; never spawn a transport here.
                        val fresh = multiRpc.existingCustomSession(instanceId) ?: continue
                        if (fresh !== cached) {
                            instanceSessions[instanceId] = fresh
                            if (activeRpc === cached) activeRpc = fresh
                        }
                    }
                    lastSentPresenceKey = null
                }
                Log.d(LogTags.APP_DETECTION, "Rebound App Detection sessions to new transport")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BuildConfig.ENABLE_APP_DETECTION) {
            stopSelf()
            return START_NOT_STICKY
        }

        val requestedNotificationId = intent
            ?.getIntExtra(Constants.EXTRA_NOTIFICATION_ID, Constants.NOTIFICATION_ID_APP_DETECTION)
            ?.takeIf { it > 0 }
            ?: Constants.NOTIFICATION_ID_APP_DETECTION

        // Clear explicitStop on non-stop commands so task removal can recover unexpected kills.
        if (intent?.action != Constants.ACTION_STOP_SERVICE) {
            explicitStop = false
        }
        when (intent?.action) {
            Constants.ACTION_STOP_SERVICE -> {
                explicitStop = true
                pollJob?.cancel()
                pollJob = null
                WorkManagerHelper.cancelRpcRecovery(this)
                serviceScope.launch {
                    stateMutex.withLock {
                        clearPresenceAcrossAllSessionsLocked()
                    }
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            Constants.ACTION_RESTART_SERVICE -> {
                explicitStop = false
                activeNotificationId = requestedNotificationId
                startForegroundNotification(activeNotificationId)
                serviceScope.launch {
                    stateMutex.withLock {
                        clearPresenceAcrossAllSessionsLocked()
                        val session = resolveSessionForInstance(currentInstanceId)
                        if (session != null) {
                            instanceSessions[currentInstanceId] = session
                            activeRpc = session
                        }
                        startDetectionLoopLocked()
                    }
                }
                return START_STICKY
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
                        lastSentPresenceKey = null
                        Log.d(LogTags.APP_DETECTION, "AppDetectionService instance added: $instanceId")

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

                            if (removedSession != null) {
                                try {
                                    removedSession.clearPresence()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (err: Exception) {
                                    Log.w(
                                        LogTags.APP_DETECTION,
                                        "Failed clearing presence for removed instance $instanceId: ${err.message.orEmpty()}",
                                    )
                                }
                            }

                            if (instanceSessions.isEmpty()) {
                                activeRpc = null
                                lastHadPresence = false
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
                if (pollJob?.isActive != true) {
                    startDetectionLoopLocked()
                }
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
                    throw e
                } catch (e: Exception) {
                    Log.w(LogTags.APP_DETECTION, "Detection loop error: ${e.message.orEmpty()}")
                }
                delay(POLL_INTERVAL)
            }
        }
    }

    private suspend fun tickAppDetectionLocked() {
        val rpc = activeRpc ?: return

        val (hasPermission, enabled, enabledApps, cloneLabel) = withContext(Dispatchers.IO) {
            val perm = hasUsageStatsPermission()
            val isEnabled = isAppDetectionEnabled()
            val apps = loadEnabledApps()
            val label = if (currentInstanceId != DEFAULT_INSTANCE_ID) {
                Prefs.getHomeRpcInstances()
                    .firstOrNull { it.id == currentInstanceId }
                    ?.label
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            Quad(perm, isEnabled, apps, label)
        }

        if (!hasPermission || !enabled) {
            if (lastHadPresence) {
                clearActivePresenceLocked(rpc)
            }
            resetTrackedAppState()
            return
        }

        val runningApp = withContext(Dispatchers.IO) {
            getCurrentlyRunningApp()
        }

        if (runningApp.packageName.isBlank() || runningApp.packageName in EXCLUDED_APPS) {
            if (lastHadPresence) {
                clearActivePresenceLocked(rpc)
            }
            resetTrackedAppState()
            return
        }

        val (isGameApp, isAiApp) = withContext(Dispatchers.IO) {
            Pair(
                dynamicActivityDetectionEngine.identifyGame(runningApp.packageName) != null,
                dynamicActivityDetectionEngine.identifyAiApp(runningApp.packageName) != null,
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
        val baseName = if (cloneLabel != null && !appLabel.contains(cloneLabel)) {
            "$appLabel • $cloneLabel"
        } else {
            appLabel
        }
        val presenceName = multiRpc.uniqueActivityName(baseName, currentInstanceId)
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
        val elapsedOffset: Duration = (nowMs - startMs).coerceAtLeast(0L).milliseconds
        // Exclude startMs from presenceKey so unchanged-app ticks do not re-trigger asset resolution.
        val presenceKey = "$currentInstanceId|${runningApp.packageName}|$presenceName|$details|$state"

        if (appChanged || presenceKey != lastSentPresenceKey) {
            val commonRpc = CommonRpc(
                name = presenceName,
                type = activityType,
                details = details,
                state = state,
                largeImage = runningApp.largeImage,
                startOffset = elapsedOffset,
                endOffset = null,
                statusDisplayType = null,
                packageName = runningApp.packageName,
                appName = appLabel,
            )

            val sent = rpc.updateRPC(
                commonRpc = commonRpc,
                enableTimestamps = true,
                status = null,
                forceRefresh = appChanged,
                priority = APP_DETECTION_PRIORITY,
            )

            if (sent) {
                lastSentPresenceKey = presenceKey
                lastElapsedRefreshMs = nowMs
                lastHadPresence = true
            }
            lastPublishedAppRpc = commonRpc

            val rpcConfig = RpcConfig(
                name = presenceName,
                details = details.orEmpty(),
                state = state.orEmpty(),
                type = activityType.toString(),
                timestampsStart = startMs.toString(),
                timestampsStop = "",
                status = null,
                instanceId = currentInstanceId,
            )
            LastPresence.rememberExperimental(rpcConfig)
            rpcManager.setCurrentPresenceConfig(rpcConfig, currentInstanceId)
        } else if (lastHadPresence) {
            if (rpc.isRpcRunning()) {
                // Throttle elapsed-time refreshes on unchanged apps to reduce gateway traffic and jitter.
                if (nowMs - lastElapsedRefreshMs >= ELAPSED_REFRESH_INTERVAL.inWholeMilliseconds) {
                    lastPublishedAppRpc?.let { cached ->
                        val freshElapsedMs = (nowMs - startMs).coerceAtLeast(0L)
                        val sent = rpc.updateRPC(
                            commonRpc = cached.copy(startOffset = freshElapsedMs.milliseconds),
                            enableTimestamps = true,
                            forceRefresh = false,
                            priority = APP_DETECTION_PRIORITY,
                        )
                        if (sent) {
                            lastElapsedRefreshMs = nowMs
                        }
                    }
                }
            } else {
                // Force re-apply on a future tick once the RPC socket reconnects.
                lastSentPresenceKey = null
            }
        }
    }

    /**
     * Clears active app-detection presence for [rpc] and resets tracked app state only on success.
     *
     * Retaining [lastHadPresence] and tracked app keys on a `false` or failed clear allows the next
     * detection tick to retry clearing stale Discord activity instead of treating it as cleared.
     */
    private suspend fun clearActivePresenceLocked(rpc: KizzyRPC) {
        val cleared = try {
            rpc.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LogTags.APP_DETECTION, "Failed to clear presence: ${e.message.orEmpty()}")
            false
        }
        if (cleared) {
            lastHadPresence = false
            resetTrackedAppState()
        }
    }

    private suspend fun clearPresenceAcrossAllSessionsLocked() {
        val sessions = buildSet {
            activeRpc?.let { add(it) }
            instanceSessions.values.forEach(::add)
        }
        for (session in sessions) {
            try {
                session.clearPresence()
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                Log.w(LogTags.APP_DETECTION, "Error clearing session presence: ${err.message.orEmpty()}")
            }
        }
        instanceSessions.clear()
        activeRpc = null
        lastHadPresence = false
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
        return RpcManager.RpcType.AppDetectionRpc in rpcManager.activeRpc.value ||
            Prefs.getActiveRpcInstanceIds().contains(DEFAULT_INSTANCE_ID)
    }

    private fun loadEnabledApps(): List<String> {
        return runCatching {
            val raw = Prefs[Prefs.ENABLED_APPS, "[]"]
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<String>>(raw)
        }.getOrDefault(emptyList())
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                Constants.CHANNEL_ID,
                "App Detection RPC",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Foreground App Detection Rich Presence"
            }
            manager.createNotificationChannel(channel)
        }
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
        val restartIntent = Intent(this, AppDetectionRpcService::class.java).apply {
            action = Constants.ACTION_RESTART_SERVICE
            putExtra(Constants.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val pendingRestart = PendingIntent.getService(
            this,
            notificationId + 1000,
            restartIntent,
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
                        Icon.createWithResource(this, android.R.drawable.ic_menu_rotate),
                        getString(R.string.restart),
                        pendingRestart,
                    ).build()
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Action(
                        android.R.drawable.ic_menu_rotate,
                        getString(R.string.restart),
                        pendingRestart,
                    )
                },
            )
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
        pollJob?.cancel()
        pollJob = null
        serviceScope.cancel()
        (instanceSessions.values.toList() + listOfNotNull(activeRpc)).distinct().forEach { it.closeRPC() }
        // closeRPC() permanently closes the transport; drop the cached sessions too so the
        // next appDetectionSession()/customSession() call builds a fresh one.
        instanceSessions.keys.toList().forEach { multiRpc.closeCustomSession(it) }
        instanceSessions.clear()
        activeRpc = null

        getSystemService(NotificationManager::class.java)?.cancel(activeNotificationId)
        super.onDestroy()
    }

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
    )

    companion object {
        private val POLL_INTERVAL: Duration = 2.seconds
        private val ELAPSED_REFRESH_INTERVAL: Duration = 30.seconds
        private const val DEFAULT_INSTANCE_ID = "app_detection_rpc"
        private const val APP_DETECTION_PRIORITY = 4
        val EXCLUDED_APPS: Set<String> = emptySet()
    }
}