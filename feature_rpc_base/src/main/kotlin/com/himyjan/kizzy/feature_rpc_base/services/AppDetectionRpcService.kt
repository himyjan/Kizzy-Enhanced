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
import android.net.Uri
import androidx.core.net.toUri
import android.os.Process
import android.util.Log
import com.himyjan.kizzy.data.get_current_data.app.GetCurrentlyRunningApp
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.data.rpc.DynamicActivityDetectionEngine
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.rpc.TemplateProcessor
import com.himyjan.kizzy.data.utils.toDiscordRpcAsset
import com.himyjan.kizzy.data.utils.toRpcImage
import com.himyjan.kizzy.domain.model.rpc.ActivityButton
import com.himyjan.kizzy.domain.model.rpc.ActivityParty
import com.himyjan.kizzy.domain.model.rpc.ActivitySecrets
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
    // Guards against re-entrant stopAllInstancesOfType() inside ACTION_STOP_SERVICE.
    // stopServiceGracefully re-delivers ACTION_STOP_SERVICE via startService() for
    // AppDetectionRpcService (unlike ManualRpcService, which uses plain stopService),
    // so without this guard the nested stopRpcTypes() → stopServiceGracefully() →
    // startService(ACTION_STOP_SERVICE) would loop forever.
    private var isStopping = false
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    // Serializes instance mutations, stop/clear operations, and detection ticks.
    private val stateMutex = Mutex()

    private var pollJob: Job? = null

    private data class InstanceDetectionState(
        var activeAppOverride: Boolean = false,
        var detectedAppPackage: String? = null,
        var detectedAppStartMs: Long? = null,
        var lastSentPresenceKey: String? = null,
        var lastHadPresence: Boolean = false,
        var lastPublishedAppRpc: CommonRpc? = null,
        // Tracks last elapsed-only PRESENCE_UPDATE to avoid 4s background churn while keeping timers fresh.
        var lastElapsedRefreshMs: Long = 0L,
    ) {
        fun resetTrackedAppState() {
            activeAppOverride = false
            detectedAppPackage = null
            detectedAppStartMs = null
            lastSentPresenceKey = null
            lastPublishedAppRpc = null
        }
    }

    private val instanceSessions = ConcurrentHashMap<String, KizzyRPC>()
    private val instanceStates = ConcurrentHashMap<String, InstanceDetectionState>()
    private var currentInstanceId: String = DEFAULT_INSTANCE_ID
    private var activeRpc: KizzyRPC? = null
    private var activeNotificationId: Int = Constants.NOTIFICATION_ID_APP_DETECTION

    private fun stateFor(instanceId: String): InstanceDetectionState =
        instanceStates.computeIfAbsent(instanceId) { InstanceDetectionState() }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Guard against both the in-memory flag and the durable manual-stop preference.
        // A plain stopService (e.g. from another RPC type's stop path) can leave explicitStop
        // false while the user deliberately turned App Detection off; the durable guard keeps
        // onTaskRemoved from scheduling a recovery that resurrects the stopped presence.
        val userStoppedAllRpc = Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false] ||
            Prefs[Prefs.RPC_LOGOUT_SUPPRESSED, false]
        if (!explicitStop && !userStoppedAllRpc) {
            // Schedule WorkManager recovery when swiped from Recents without an explicit stop.
            WorkManagerHelper.scheduleRpcRecovery(this)
        } else {
            WorkManagerHelper.cancelRpcRecovery(this)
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
                            stateFor(instanceId).lastSentPresenceKey = null
                        }
                    }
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
            isStopping = false
        }
        when (intent?.action) {
            Constants.ACTION_STOP_SERVICE -> {
                explicitStop = true
                // Mirror Manual RPC: stop all App Detection instances and clean up presence
                // configs so _activeInstances and _presenceConfigs don't retain ghost entries.
                // Guarded by isStopping because stopServiceGracefully re-delivers
                // ACTION_STOP_SERVICE via startService() for AppDetectionRpcService — without
                // the guard the nested stopRpcTypes() → stopServiceGracefully() →
                // startService(ACTION_STOP_SERVICE) would recurse forever.
                if (!isStopping) {
                    isStopping = true
                    rpcManager.stopAllInstancesOfType(RpcManager.RpcType.AppDetectionRpc)
                }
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
                        val previousIds = instanceSessions.keys.toList()
                        instanceSessions.clear()
                        instanceStates.clear()
                        for (id in (previousIds + currentInstanceId).distinct()) {
                            resolveSessionForInstance(id)?.let { restored ->
                                instanceSessions[id] = restored
                                stateFor(id).lastSentPresenceKey = null
                            }
                        }
                        activeRpc = instanceSessions[currentInstanceId] ?: instanceSessions.values.firstOrNull()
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
                            // Reset full tracked state on add/replace so stale presence from a prior session never leaks.
                            stateFor(instanceId).apply {
                                resetTrackedAppState()
                                lastHadPresence = false
                            }
                        } else {
                            instanceSessions.remove(instanceId)
                            instanceStates.remove(instanceId)
                        }
                        activeRpc = session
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
                            val removedState = instanceStates.remove(instanceId)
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
                                instanceStates.clear()
                            } else if (currentInstanceId == instanceId) {
                                val nextEntry = instanceSessions.entries.first()
                                currentInstanceId = nextEntry.key
                                activeRpc = nextEntry.value
                                stateFor(nextEntry.key).resetTrackedAppState()
                            } else {
                                removedState?.resetTrackedAppState()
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
        val sessionsSnapshot = instanceSessions.entries.toList()
        if (sessionsSnapshot.isEmpty()) return

        val (hasPermission, defaultEnabled, activeInstanceIds, enabledApps, homeInstancesById) =
            withContext(Dispatchers.IO) {
                val perm = hasUsageStatsPermission()
                val isDefaultEnabled = isAppDetectionEnabled()
                val activeIds = Prefs.getActiveRpcInstanceIds()
                val apps = loadEnabledApps()
                val instancesMap = Prefs.getHomeRpcInstances().associateBy { it.id }
                Quint(perm, isDefaultEnabled, activeIds, apps, instancesMap)
            }

        if (!hasPermission) {
            // Re-read the live session per instance after I/O so closed or replaced transports are never used.
        for ((instanceId, _) in sessionsSnapshot) {
            val rpc = instanceSessions[instanceId] ?: continue
                val state = stateFor(instanceId)
                if (state.lastHadPresence) {
                    clearActivePresenceLocked(rpc, state)
                }
                state.resetTrackedAppState()
            }
            return
        }

        val runningApp = withContext(Dispatchers.IO) {
            getCurrentlyRunningApp()
        }

        val (isGameApp, isAiApp) = if (
            runningApp.packageName.isNotBlank() && runningApp.packageName !in EXCLUDED_APPS
        ) {
            withContext(Dispatchers.IO) {
                Pair(
                    dynamicActivityDetectionEngine.identifyGame(runningApp.packageName) != null,
                    dynamicActivityDetectionEngine.identifyAiApp(runningApp.packageName) != null,
                )
            }
        } else {
            false to false
        }

        val nowMs = System.currentTimeMillis()
        // Kizzy itself is a valid detected app (the known-good build showed "Playing Kizzy
        // Enhanced" while Kizzy was foreground), so allow the self package without requiring
        // it to be classified as a game/AI app or explicitly enabled.
        val shouldShowPresence = runningApp.packageName.isNotBlank() &&
            (runningApp.packageName == packageName ||
                (runningApp.packageName !in EXCLUDED_APPS &&
                    (isGameApp || isAiApp || runningApp.packageName in enabledApps)))

        for ((instanceId, rpc) in sessionsSnapshot) {
            val state = stateFor(instanceId)
            val instanceEnabled = if (instanceId == DEFAULT_INSTANCE_ID) {
                defaultEnabled || instanceId in activeInstanceIds
            } else {
                instanceId in activeInstanceIds
            }

            if (!instanceEnabled || !shouldShowPresence) {
                if (state.lastHadPresence) {
                    clearActivePresenceLocked(rpc, state)
                }
                state.resetTrackedAppState()
                continue
            }

            val cloneLabel = if (instanceId != DEFAULT_INSTANCE_ID) {
                homeInstancesById[instanceId]?.label?.takeIf { it.isNotBlank() }
            } else {
                null
            }

            val appChanged = runningApp.packageName != state.detectedAppPackage || !state.activeAppOverride
            if (appChanged) {
                state.detectedAppPackage = runningApp.packageName
                state.detectedAppStartMs = nowMs
                state.activeAppOverride = true
            }

            val appLabel = runningApp.name.takeIf { it.isNotBlank() } ?: runningApp.packageName

            // Per-instance override settings (parallel to Manual RPC override solution).
            fun appPref(key: String, default: String): String =
                Prefs[Prefs.scopedKey(key, instanceId), default]
            fun appPref(key: String, default: Boolean): Boolean =
                Prefs[Prefs.scopedKey(key, instanceId), default]

            val templateName = appPref(Prefs.APP_DETECTION_TEMPLATE_NAME, "")
            val templateDetails = appPref(Prefs.APP_DETECTION_TEMPLATE_DETAILS, "")
            val templateState = appPref(Prefs.APP_DETECTION_TEMPLATE_STATE, "")
            val showAppIcon = appPref(Prefs.APP_DETECTION_SHOW_APP_ICON, false)
            val useCustomAppId = appPref(Prefs.APP_DETECTION_USE_CUSTOM_APP_ID, false)
            val customAppId = appPref(Prefs.APP_DETECTION_CUSTOM_APP_ID, "")
            val overrideStatus = appPref(Prefs.APP_DETECTION_STATUS, "")
            val largeImageOverride = appPref(Prefs.APP_DETECTION_LARGE_IMAGE, "")
            val smallImageOverride = appPref(Prefs.APP_DETECTION_SMALL_IMAGE, "")
            val useButtons = appPref(Prefs.APP_DETECTION_USE_BUTTONS, false)
            val button1Text = appPref(Prefs.APP_DETECTION_BUTTON1_TEXT, "")
            val button1Url = appPref(Prefs.APP_DETECTION_BUTTON1_URL, "")
            val button2Text = appPref(Prefs.APP_DETECTION_BUTTON2_TEXT, "")
            val button2Url = appPref(Prefs.APP_DETECTION_BUTTON2_URL, "")
            val enableTimestamps = appPref(Prefs.APP_DETECTION_ENABLE_TIMESTAMPS, true)
            // Canonical capability overrides: assets text, URLs, timestamps, party + secrets, flags.
            val largeText = appPref(Prefs.APP_DETECTION_LARGE_TEXT, "")
            val smallText = appPref(Prefs.APP_DETECTION_SMALL_TEXT, "")
            val detailsUrl = appPref(Prefs.APP_DETECTION_DETAILS_URL, "")
            val stateUrl = appPref(Prefs.APP_DETECTION_STATE_URL, "")
            val largeUrl = appPref(Prefs.APP_DETECTION_LARGE_URL, "")
            val smallUrl = appPref(Prefs.APP_DETECTION_SMALL_URL, "")
            val streamUrl = appPref(Prefs.APP_DETECTION_STREAM_URL, "")
            val tsStartStr = appPref(Prefs.APP_DETECTION_TIMESTAMP_CUSTOM_START, "")
            val tsEndStr = appPref(Prefs.APP_DETECTION_TIMESTAMP_CUSTOM_END, "")
            // Custom timestamps are millisecond offsets (start = elapsed ago, end = until end).
            // These were read but never applied, so the timestamp override did nothing.
            val customStartOffset = tsStartStr.toLongOrNull()?.milliseconds?.coerceAtLeast(Duration.ZERO)
            val customEndOffset = tsEndStr.toLongOrNull()?.milliseconds?.coerceAtLeast(Duration.ZERO)
            val partyId = appPref(Prefs.APP_DETECTION_PARTY_ID, "")
            val partyCurrentSizeStr = appPref(Prefs.APP_DETECTION_PARTY_CURRENT_SIZE, "")
            val partyMaxSizeStr = appPref(Prefs.APP_DETECTION_PARTY_MAX_SIZE, "")
            val secretsJoin = appPref(Prefs.APP_DETECTION_SECRETS_JOIN, "")
            val secretsSpectate = appPref(Prefs.APP_DETECTION_SECRETS_SPECTATE, "")
            val secretsMatch = appPref(Prefs.APP_DETECTION_SECRETS_MATCH, "")
            val flagsStr = appPref(Prefs.APP_DETECTION_FLAGS, "")
            val activityTypeOverride = appPref(Prefs.APP_DETECTION_ACTIVITY_TYPE, "")
            val platformOverride = appPref(Prefs.APP_DETECTION_PLATFORM, "")

            val activityType = activityTypeOverride.toIntOrNull()
                ?: ActivityTypeResolver.resolve(
                    packageName = runningApp.packageName,
                    fallback = ActivityTypeResolver.WATCHING,
                    useAutomaticDetection = Prefs[Prefs.scopedKey(Prefs.AUTO_ACTIVITY_TYPE, instanceId), true],
                )

            // Templates: app-detection context uses detectedAppInfo (no media session).
            val processor = TemplateProcessor(detectedAppInfo = CommonRpc(name = appLabel, type = activityType))
            // Per Social SDK field semantics: name = game/app name, state = secondary status,
            // details = main description. For app detection the app name goes in name + state.
            val resolvedName = processor.process(templateName)?.takeIf { it.isNotBlank() } ?: appLabel
            val resolvedDetails = processor.process(templateDetails)?.takeIf { it.isNotBlank() } ?: appLabel
            val resolvedState = processor.process(templateState)?.takeIf { it.isNotBlank() }

            val baseName = if (cloneLabel != null && !resolvedName.contains(cloneLabel)) {
                "$resolvedName • $cloneLabel"
            } else {
                resolvedName
            }
            val presenceName = multiRpc.uniqueActivityName(baseName, instanceId)
            val startMs = state.detectedAppStartMs ?: nowMs
            val elapsedOffset: Duration = (nowMs - startMs).coerceAtLeast(0L).milliseconds
            val presenceKey = "$instanceId|${runningApp.packageName}|$presenceName|$resolvedDetails|$resolvedState|${largeImageOverride.toDiscordRpcAsset()}|${smallImageOverride.toDiscordRpcAsset()}"

            if (appChanged || presenceKey != state.lastSentPresenceKey) {
                // Resolve images: overrides take precedence over auto-detected app icon.
                val resolvedLargeImage =
                    largeImageOverride.takeIf { it.isNotBlank() }?.toRpcImage()
                        ?: runningApp.largeImage
                val resolvedSmallImage =
                    smallImageOverride.takeIf { it.isNotBlank() }?.toRpcImage()
                        ?: if (showAppIcon) runningApp.largeImage else null

                val commonRpc = CommonRpc(
                    name = presenceName,
                    type = activityType,
                    details = resolvedDetails,
                    state = resolvedState,
                    detailsUrl = detailsUrl.takeIf { it.isNotBlank() },
                    stateUrl = stateUrl.takeIf { it.isNotBlank() },
                    largeImage = resolvedLargeImage,
                    smallImage = resolvedSmallImage,
                    largeUrl = largeUrl.takeIf { isHttpsUrl(it) },
                    smallUrl = smallUrl.takeIf { isHttpsUrl(it) },
                    largeText = largeText.takeIf { it.isNotBlank() },
                    smallText = smallText.takeIf { it.isNotBlank() },
                    mediaUrl = streamUrl.takeIf { it.isNotBlank() },
                    platform = platformOverride.takeIf { it.isNotBlank() },
                    startOffset = customStartOffset ?: elapsedOffset,
                    endOffset = customEndOffset,
                    statusDisplayType = 0,
                    status = overrideStatus.takeIf { it.isNotBlank() },
                    applicationId = customAppId.takeIf { useCustomAppId && it.isNotBlank() } ?: "",
                    flags = flagsStr.toIntOrNull() ?: 0,
                    party = if (partyId.isNotBlank() || partyCurrentSizeStr.isNotBlank()) {
                        ActivityParty(
                            id = partyId.takeIf { it.isNotBlank() } ?: "kizzy",
                            currentSize = partyCurrentSizeStr.toIntOrNull() ?: 0,
                            maxSize = partyMaxSizeStr.toIntOrNull() ?: 0,
                        )
                    } else null,
                    secrets = if (secretsJoin.isNotBlank() || secretsSpectate.isNotBlank() || secretsMatch.isNotBlank()) {
                        ActivitySecrets(
                            join = secretsJoin.takeIf { it.isNotBlank() },
                            spectate = secretsSpectate.takeIf { it.isNotBlank() },
                            match = secretsMatch.takeIf { it.isNotBlank() },
                        )
                    } else null,
                    packageName = runningApp.packageName,
                    appName = appLabel,
                    buttons = if (useButtons) buildList {
                        if (button1Text.isNotBlank() && button1Url.isNotBlank()) {
                            add(ActivityButton(label = button1Text, url = button1Url))
                        }
                        if (button2Text.isNotBlank() && button2Url.isNotBlank()) {
                            add(ActivityButton(label = button2Text, url = button2Url))
                        }
                    } else emptyList(),
                )

                // Force refresh after rebind/reopen when lastSentPresenceKey is null even if the same app is active.
                val effectiveForceRefresh = appChanged || state.lastSentPresenceKey == null
                val sent = rpc.updateRPC(
                    commonRpc = commonRpc,
                    enableTimestamps = enableTimestamps,
                    status = overrideStatus.takeIf { it.isNotBlank() },
                    forceRefresh = effectiveForceRefresh,
                    priority = APP_DETECTION_PRIORITY,
                    // App detection must not overwrite saved media presence history.
                    rememberLastPresence = false,
                )

                // Only persist sent presence state and shared config when Discord RPC accepted the update.
                if (sent) {
                    state.lastSentPresenceKey = presenceKey
                    state.lastElapsedRefreshMs = nowMs
                    state.lastHadPresence = true
                    state.lastPublishedAppRpc = commonRpc

                    val rpcConfig = RpcConfig(
                        name = presenceName,
                        details = resolvedDetails.orEmpty(),
                        state = resolvedState.orEmpty(),
                        type = activityType.toString(),
                        timestampsStart = startMs.toString(),
                        timestampsStop = "",
                        status = null,
                        instanceId = instanceId,
                    )
                    LastPresence.rememberExperimental(rpcConfig)
                    rpcManager.setCurrentPresenceConfig(rpcConfig, instanceId)
                }
            } else if (state.lastHadPresence) {
                if (rpc.isRpcRunning()) {
                    if (nowMs - state.lastElapsedRefreshMs >= ELAPSED_REFRESH_INTERVAL.inWholeMilliseconds) {
                        state.lastPublishedAppRpc?.let { cached ->
                            // A custom start offset must survive refresh ticks instead of being
                            // replaced by the live elapsed time from app detection.
                            val freshElapsedMs = customStartOffset?.inWholeMilliseconds
                                ?: (nowMs - startMs).coerceAtLeast(0L)
                            val sent = rpc.updateRPC(
                                commonRpc = cached.copy(startOffset = freshElapsedMs.milliseconds),
                                enableTimestamps = enableTimestamps,
                                forceRefresh = false,
                                priority = APP_DETECTION_PRIORITY,
                                rememberLastPresence = false,
                            )
                            if (sent) {
                                state.lastElapsedRefreshMs = nowMs
                            }
                        }
                    }
                } else {
                    state.lastSentPresenceKey = null
                }
            }
        }
    }

    private suspend fun clearActivePresenceLocked(rpc: KizzyRPC, state: InstanceDetectionState) {
        val cleared = try {
            rpc.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LogTags.APP_DETECTION, "Failed to clear presence: ${e.message.orEmpty()}")
            false
        }
        if (cleared) {
            state.lastHadPresence = false
            state.resetTrackedAppState()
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
        for (state in instanceStates.values) {
            state.lastHadPresence = false
            state.resetTrackedAppState()
        }
        instanceStates.clear()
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
            .setContentIntent(appLaunchPendingIntent(notificationId))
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
        // Cancel pending recovery when this is an explicit/manual stop so an async
        // onTaskRemoved cannot rebuild the presence the user just turned off.
        if (explicitStop || Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false]) {
            WorkManagerHelper.cancelRpcRecovery(this)
        }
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

    private data class Quint<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E,
    )

    companion object {
        private val POLL_INTERVAL: Duration = 2.seconds
        private val ELAPSED_REFRESH_INTERVAL: Duration = 30.seconds
        private const val DEFAULT_INSTANCE_ID = "app_detection_rpc"
        private const val APP_DETECTION_PRIORITY = 4
        val EXCLUDED_APPS: Set<String> = emptySet()
    }

    /**
     * Click links (large/small URLs) must be ordinary `https://` URLs — never an
     * `mp:` asset key. The raw link is kept verbatim; only the scheme is validated here.
     */
    private fun isHttpsUrl(url: String?): Boolean =
        url?.trim()?.let { it.toUri().scheme == "https" } == true
}