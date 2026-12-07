/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ManualRpc.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_rpc_base.services

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import com.himyjan.kizzy.data.get_current_data.app.GetCurrentlyRunningApp
import com.himyjan.kizzy.data.get_current_data.media.GetCurrentPlayingMediaAll
import com.himyjan.kizzy.data.get_current_data.media.MetadataResolver
import com.himyjan.kizzy.data.get_current_data.media.RichMediaMetadata
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.data.rpc.DynamicActivityDetectionEngine
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.LastPresence
import com.himyjan.kizzy.data.rpc.MediaServiceResolver
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.rpc.TemplateKeys
import com.himyjan.kizzy.data.rpc.TemplateProcessor
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.data.utils.toRpcImage
import com.himyjan.kizzy.data.utils.toUrlString
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.enhanced.rpc.pause.PauseRpcHostRegistry
import com.himyjan.kizzy.enhanced.rpc.pause.RpcTargetHost
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.setLargeIcon
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_MANUAL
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TAG = "ManualRPC"
private val MIN_RPC_INTERVAL: Duration = 500.milliseconds
private val MAX_RPC_IDLE_INTERVAL: Duration = 14_500.milliseconds
private val NOTIFICATION_MIN_INTERVAL: Duration = 1.seconds
private val MEDIA_RETRY_BASE_DELAY: Duration = 500.milliseconds
private const val MAX_MEDIA_RETRY_ATTEMPTS = 4
private val APP_DETECTION_INTERVAL: Duration = 2.seconds
private val APP_DETECTION_MAX_IDLE_INTERVAL: Duration = 10.seconds
private val METADATA_CALLBACK_DEBOUNCE: Duration = 200.milliseconds

/**
 * Foreground service driving Manual RPC presence from active media sessions,
 * running apps, and custom templates across built-in and cloned instances.
 */
@Suppress("DEPRECATION")
@AndroidEntryPoint
class ManualRpcService : Service(), RpcTargetHost {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    private var kizzyRPC: KizzyRPC? = null
    private var lastNotificationUpdateMs: Long = 0L
    private var currentInstanceId: String = RPC_INSTANCE_MANUAL
    private val manualCloneInstanceIds = mutableSetOf<String>()
    private var explicitStop = false

    @Inject lateinit var multiRpc: MultiRpcManager
    @Inject lateinit var getCurrentPlayingMediaAll: GetCurrentPlayingMediaAll
    @Inject lateinit var metadataResolver: MetadataResolver
    @Inject lateinit var getCurrentlyRunningApp: GetCurrentlyRunningApp
    @Inject lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine
    @Inject lateinit var logger: Logger
    @Inject lateinit var notificationManager: NotificationManager
    @Inject lateinit var notificationBuilder: Notification.Builder
    @Inject lateinit var rpcManager: RpcManager

    private lateinit var mediaSessionManager: MediaSessionManager

    private val activeSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { sessions ->
            activeSessionsListener(sessions)
        }

    private var currentMediaController: MediaController? = null
    private val mediaControllerCallback = MediaControllerCallback()

    private var isMediaSessionActive = false
    private var lastSentPresenceKey: List<String?>? = null
    private var lastHadPresence: Boolean = false
    private var currentMediaProgressSec: Int = 0
    private var currentMediaDurationSec: Int = 0
    private var currentMediaPositionMs: Long = 0L
    private var isPaused: Boolean = false

    private val rpcPacer = RpcPacer(
        minIntervalMs = MIN_RPC_INTERVAL.inWholeMilliseconds,
        maxIdleIntervalMs = MAX_RPC_IDLE_INTERVAL.inWholeMilliseconds,
    )

    private var detectedAppPackage: String? = null
    private var detectedAppStartMs: Long? = null

    private var periodicRefreshJob: Job? = null
    private var appDetectionJob: Job? = null
    private var presenceUpdateJob: Job? = null

    private var useAppsRpc = Prefs[Prefs.MANUAL_RPC_USE_APPS_RPC, false]
    private var useMediaRpc = Prefs[Prefs.MANUAL_RPC_USE_MEDIA_RPC, true]
    private var enabledExperimentalApps: List<String> = readEnabledExperimentalApps()
    private var usageAccessWarned = false

    private fun readEnabledExperimentalApps(): List<String> = try {
        Json.decodeFromString(Prefs[Prefs.ENABLED_EXPERIMENTAL_APPS, "[]"])
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Checks whether Usage Access (`PACKAGE_USAGE_STATS`) is granted on this [Context]
     * so foreground app detection can query usage stats.
     */
    private fun hasUsageAccess(): Boolean {
        val ctx: Context = this
        val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            ctx.packageName,
        )
        val granted = mode == AppOpsManager.MODE_ALLOWED
        if (!granted && !usageAccessWarned) {
            usageAccessWarned = true
            logger.w(
                TAG,
                "Usage Access permission not granted - app detection will not work. " +
                    "Grant it in Settings > Apps > Kizzy > Usage access.",
            )
        }
        return granted
    }

    private suspend fun refreshCachedPrefs() {
        val apps = withContext(Dispatchers.IO) { readEnabledExperimentalApps() }
        useAppsRpc = Prefs[Prefs.MANUAL_RPC_USE_APPS_RPC, false]
        useMediaRpc = Prefs[Prefs.MANUAL_RPC_USE_MEDIA_RPC, true]
        enabledExperimentalApps = apps
    }

    private fun resolveAppStartTimestamp(packageName: String): Long {
        if (detectedAppPackage != packageName || detectedAppStartMs == null) {
            detectedAppPackage = packageName
            detectedAppStartMs = System.currentTimeMillis()
        }
        return detectedAppStartMs!!
    }

    private fun clearDetectedAppTimestamp() {
        detectedAppPackage = null
        detectedAppStartMs = null
    }

    private fun launchPresenceUpdate(block: suspend () -> Unit) {
        presenceUpdateJob?.cancel()
        presenceUpdateJob = serviceScope.launch { block() }
    }

    private fun startPeriodicRefresh() {
        if (periodicRefreshJob?.isActive == true) return
        periodicRefreshJob = serviceScope.launch {
            while (isActive) {
                delay(MAX_RPC_IDLE_INTERVAL)
                try {
                    val richMediaData = getCurrentPlayingMediaAll.invoke()
                    if (richMediaData.appName != null) {
                        updatePresence(
                            richMediaInfo = richMediaData,
                            rawMediaMetadata = null,
                            forceRefresh = false,
                        )
                    } else if (lastHadPresence && kizzyRPC?.isRpcRunning() == true) {
                        kizzyRPC?.build(forceRefresh = false, priority = 1)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e(TAG, "Periodic refresh failed: ${e.message}")
                }
            }
        }
    }

    private fun stopPeriodicRefresh() {
        periodicRefreshJob?.cancel()
        periodicRefreshJob = null
    }

    private suspend fun buildServiceNotification(
        title: String,
        contentText: String,
        largeImage: RpcImage? = null,
        progressMax: Duration = Duration.ZERO,
        progress: Duration = Duration.ZERO,
    ): Notification {
        val stopIntent = Intent(this, ManualRpcService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )
        val restartIntent = Intent(this, ManualRpcService::class.java).apply {
            action = Constants.ACTION_RESTART_SERVICE
        }
        val restartPendingIntent = PendingIntent.getService(
            this, 0, restartIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, Constants.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_manual_rpc)
            .setContentTitle(title)
            .setContentText(contentText)

        if (largeImage != null) {
            builder.setLargeIcon(largeImage, this@ManualRpcService)
        }
        val safeMaxSec = progressMax.coerceAtLeast(Duration.ZERO).inWholeSeconds.toInt()
        val safeProgressSec = progress.coerceAtLeast(Duration.ZERO).inWholeSeconds.toInt()
            .coerceAtMost(safeMaxSec)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && safeMaxSec > 0) {
            builder.setProgress(safeMaxSec, safeProgressSec, false)
        }

        return builder
            .addAction(R.drawable.ic_manual_rpc, getString(R.string.restart), restartPendingIntent)
            .addAction(R.drawable.ic_manual_rpc, getString(R.string.exit), stopPendingIntent)
            .build()
    }

    private suspend fun notifyIdleIfNeeded() {
        val now = System.currentTimeMillis()
        val elapsedSinceNotify = (now - lastNotificationUpdateMs).coerceAtLeast(0L).milliseconds
        if (elapsedSinceNotify < NOTIFICATION_MIN_INTERVAL) return
        lastNotificationUpdateMs = now

        notificationManager.notify(
            Constants.NOTIFICATION_ID_MANUAL_RPC,
            buildServiceNotification(
                title = getString(R.string.service_enabled),
                contentText = getString(R.string.idling_notification),
            )
        )
    }

    private suspend fun fetchPlayingMediaWithRetry(): RichMediaMetadata {
        var richMediaData = getCurrentPlayingMediaAll.invoke()
        var attempt = 1
        while (richMediaData.appName == null && attempt < MAX_MEDIA_RETRY_ATTEMPTS) {
            logger.d(
                TAG,
                "fetchPlayingMediaWithRetry attempt $attempt: appName=${richMediaData.appName}, title=${richMediaData.title}, pkg=${richMediaData.packageName}"
            )
            delay(MEDIA_RETRY_BASE_DELAY * attempt)
            richMediaData = getCurrentPlayingMediaAll.invoke()
            attempt++
        }
        return richMediaData
    }

    override fun onCreate() {
        super.onCreate()
        AppUtils.registerRpcService(this)
        PauseRpcHostRegistry.register(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        currentInstanceId = if (action == Constants.ACTION_ADD_INSTANCE) {
            intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                ?.takeIf { it.isNotBlank() } ?: RPC_INSTANCE_MANUAL
        } else {
            RPC_INSTANCE_MANUAL
        }

        kizzyRPC = if (action == Constants.ACTION_ADD_INSTANCE && currentInstanceId != RPC_INSTANCE_MANUAL) {
            multiRpc.customSession(currentInstanceId)
        } else {
            multiRpc.session("3")
        }

        if (action == Constants.ACTION_REMOVE_INSTANCE) {
            val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
            if (!instanceId.isNullOrBlank()) {
                multiRpc.removeInstance("3", instanceId)
                manualCloneInstanceIds.remove(instanceId)
                CloneNotificationHelper.cancel(notificationManager, instanceId)
                rpcManager.removePresenceConfig(instanceId)
            }
            if (multiRpc.instanceCount("3") == 0) {
                rpcManager.removePresenceConfig(currentInstanceId)
                // Best practice: remove the foreground notification on every stop path.
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (action == Constants.ACTION_STOP_SERVICE) {
            explicitStop = true
            // Cancel pending RPC recovery worker so WorkManager does not auto-restart
            // Media RPC after the user explicitly exits.
            WorkManagerHelper.cancelRpcRecovery(this)
            notificationManager.cancel(Constants.NOTIFICATION_ID_MANUAL_RPC)
            rpcManager.removePresenceConfig(RPC_INSTANCE_MANUAL)
            manualCloneInstanceIds.forEach { id ->
                CloneNotificationHelper.cancel(notificationManager, id)
                rpcManager.removePresenceConfig(id)
            }
            manualCloneInstanceIds.clear()
            rpcManager.stopAllInstancesOfType(RpcManager.RpcType.ManualRpc)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        rpcPacer.reset()
        if (action == Constants.ACTION_RESTART_SERVICE) {
            lastSentPresenceKey = null
            lastHadPresence = false
            kizzyRPC = if (currentInstanceId != RPC_INSTANCE_MANUAL) {
                multiRpc.customSession(currentInstanceId)
            } else {
                multiRpc.session("3")
            }
            serviceScope.launch {
                // No presence has been sent yet after a restart; clear() is enough until
                // the next updatePresence() publishes a fully populated payload.
                kizzyRPC?.clearPresence()
            }
        }

        Prefs[Prefs.ACTIVE_RPC_TYPE] = RpcManager.RpcType.ManualRpc.name

        if (action == Constants.ACTION_ADD_INSTANCE) {
            val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
            if (!instanceId.isNullOrBlank()) {
                currentInstanceId = instanceId
                manualCloneInstanceIds.add(instanceId)
                val oauthIndex = intent.getIntExtra(Constants.EXTRA_OAUTH_INDEX, 1)
                multiRpc.addInstance("3", instanceId, oauthIndex)
                if (instanceId != RPC_INSTANCE_MANUAL) {
                    CloneNotificationHelper.show(
                        context = this@ManualRpcService,
                        notificationManager = notificationManager,
                        serviceClass = ManualRpcService::class.java,
                        instanceId = instanceId,
                        label = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }?.label
                            ?: getString(R.string.manual_rpc),
                        content = getString(R.string.rich_presence_active),
                        iconRes = R.drawable.ic_manual_rpc,
                    )
                }
            }
        }

        mediaSessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        try {
            mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            mediaSessionManager.addOnActiveSessionsChangedListener(
                activeSessionsChangedListener,
                ComponentName(this, NotificationListener::class.java)
            )
        } catch (e: SecurityException) {
            logger.e(TAG, "No notification access, media part disabled: ${e.message}")
        }

        serviceScope.launch {
            val foregroundNotification = buildServiceNotification(
                title = getString(R.string.service_enabled),
                contentText = getString(R.string.rich_presence_active),
            )
            try {
                // Android 14+ (API 34 / UPSIDE_DOWN_CAKE) requires explicit FGS type specification matching Manifest declaration.
                // SPECIAL_USE was introduced in API 34; passing it on API 29-33 causes IllegalArgumentException.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        Constants.NOTIFICATION_ID_MANUAL_RPC,
                        foregroundNotification,
                        FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(Constants.NOTIFICATION_ID_MANUAL_RPC, foregroundNotification)
                }
            } catch (e: Exception) {
                logger.e(TAG, "Failed to start foreground service: ${e.message}")
            }

            refreshCachedPrefs()

            val initialMediaSessions = try {
                mediaSessionManager.getActiveSessions(
                    ComponentName(this@ManualRpcService, NotificationListener::class.java)
                )
            } catch (e: SecurityException) {
                logger.e(TAG, "No notification access, skipping media sessions: ${e.message}")
                emptyList()
            }

            var mediaActiveInitially = false
            if (useMediaRpc && initialMediaSessions.isNotEmpty()) {
                val firstActiveMediaController = initialMediaSessions.firstOrNull {
                    enabledExperimentalApps.contains(it.packageName) ||
                        Prefs.isMediaAppEnabled(it.packageName)
                }
                if (firstActiveMediaController != null) {
                    mediaActiveInitially = true
                    activeSessionsListener(listOf(firstActiveMediaController), isEvent = false)
                }
            }

            if (!mediaActiveInitially) {
                var foundMedia = false
                if (useMediaRpc) {
                    val directMedia = fetchPlayingMediaWithRetry()
                    if (directMedia.appName != null) {
                        logger.d(TAG, "Direct media detection found: ${directMedia.title} (${directMedia.packageName})")
                        updatePresence(
                            richMediaInfo = directMedia,
                            rawMediaMetadata = null,
                            forceRefresh = true,
                        )
                        foundMedia = true
                    }
                }
                if (!foundMedia && useAppsRpc) {
                    startAppDetectionCoroutine()
                }
            }

            startPeriodicRefresh()
            // build() needs a previously published payload; skip it on cold start until
            // updatePresence() has populated the builder state.
            if (lastHadPresence) kizzyRPC?.build(priority = 1)
        }

        return START_STICKY
    }

    override fun onTaskRemoved(intent: Intent?) {
        super.onTaskRemoved(intent)
        logger.d(TAG, "onTaskRemoved: user swiped app from Recents")
        // Only schedule RPC recovery when the service was not explicitly stopped by the user.
        // Process death or unexpected task removal still triggers recovery; user-initiated stop does not.
        if (!explicitStop) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        } else {
            logger.d(TAG, "onTaskRemoved: explicit stop, skipping RPC recovery scheduling")
        }
    }

    private fun startAppDetectionCoroutine() {
        // Avoid spawning duplicate polling loops when the service restarts or re-binds.
        if (appDetectionJob?.isActive == true) return

        appDetectionJob = serviceScope.launch {
            var currentPackageName = ""
            // Back off gradually when idle (2s -> 4s -> 8s -> 10s) using Duration arithmetic.
            var nextDelay: Duration = APP_DETECTION_INTERVAL

            while (isActive) {
                var presenceChanged = false
                try {
                    useAppsRpc = Prefs[Prefs.MANUAL_RPC_USE_APPS_RPC, false]
                    useMediaRpc = Prefs[Prefs.MANUAL_RPC_USE_MEDIA_RPC, true]

                    // Skip disk/UsageStats queries when app RPC is disabled or usage stats access is missing.
                    if (!useAppsRpc || !hasUsageAccess()) {
                        nextDelay = nextDelay.saturatingBackoff(APP_DETECTION_MAX_IDLE_INTERVAL)
                        delay(nextDelay)
                        continue
                    }

                    // Offload preference/file reads to Dispatchers.IO before querying foreground events.
                    val updatedApps = withContext(Dispatchers.IO) { readEnabledExperimentalApps() }
                    enabledExperimentalApps = updatedApps

                    val currentApp = getCurrentlyRunningApp()
                    if (currentApp.name.isNotEmpty() && currentApp.packageName != currentPackageName) {
                        val aiApp = dynamicActivityDetectionEngine.identifyAiApp(currentApp.packageName)
                        val gameApp = dynamicActivityDetectionEngine.identifyGame(currentApp.packageName)
                        val shouldShow = aiApp != null ||
                            gameApp != null ||
                            updatedApps.contains(currentApp.packageName)

                        if (shouldShow) {
                            currentPackageName = currentApp.packageName
                            presenceChanged = true
                            val displayName = (aiApp ?: gameApp)?.displayName
                            val nowMs = System.currentTimeMillis()
                            val startMs = resolveAppStartTimestamp(currentApp.packageName)
                            val elapsedOffset: Duration = (nowMs - startMs).coerceAtLeast(0L).milliseconds
                            val appInfo = currentApp.copy(
                                name = displayName?.takeIf { it.isNotBlank() } ?: currentApp.name,
                                startOffset = elapsedOffset,
                            )
                            updatePresence(appInfo = appInfo, forceRefresh = true)
                        } else if ((!isMediaSessionActive || !useMediaRpc) && currentPackageName.isNotEmpty()) {
                            // Clear stale app presence when switching to an untracked app and media RPC is inactive.
                            currentPackageName = ""
                            presenceChanged = true
                            clearDetectedAppTimestamp()
                            updatePresence(CommonRpc(), forceRefresh = true)
                        }
                    } else if (currentApp.name.isEmpty() && currentPackageName.isNotEmpty()) {
                        // Clear active app presence once no foreground app is reported.
                        currentPackageName = ""
                        presenceChanged = true
                        clearDetectedAppTimestamp()
                        updatePresence(CommonRpc(), forceRefresh = true)
                    }
                } catch (e: CancellationException) {
                    // Never swallow coroutine cancellation exceptions.
                    throw e
                } catch (e: Exception) {
                    logger.e(TAG, "Detection cycle failed: ${e.message}")
                }

                // Reset to fast polling on state transitions; otherwise back off up to the idle cap.
                nextDelay = if (presenceChanged) {
                    APP_DETECTION_INTERVAL
                } else {
                    nextDelay.saturatingBackoff(APP_DETECTION_MAX_IDLE_INTERVAL)
                }
                delay(nextDelay)
            }
        }
    }

    private fun Duration.saturatingBackoff(maxCap: Duration): Duration {
        val safeSelf = coerceAtLeast(Duration.ZERO)
        if (safeSelf >= maxCap) return maxCap
        val doubled = safeSelf * 2
        return if (doubled < safeSelf || doubled > maxCap) maxCap else doubled
    }

    private suspend fun updatePresence(
        appInfo: CommonRpc? = null,
        richMediaInfo: RichMediaMetadata? = null,
        rawMediaMetadata: MediaMetadata? = null,
        forceRefresh: Boolean = false,
    ) {
        if (richMediaInfo == null && appInfo == null) {
            if (lastHadPresence) {
                logger.d(TAG, "No media data available - clearing Discord presence")
                kizzyRPC?.clearPresence()
                lastHadPresence = false
                lastSentPresenceKey = null
            }
            return
        }

        val currentActivityType = Prefs[Prefs.MANUAL_RPC_ACTIVITY_TYPE, ""]
        val currentStatus = Prefs[Prefs.MANUAL_RPC_STATUS, "online"]
        val currentLargeImageStr = Prefs[Prefs.MANUAL_RPC_LARGE_IMAGE, ""]
        val currentSmallImageStr = Prefs[Prefs.MANUAL_RPC_SMALL_IMAGE, ""]
        val currentLargeTextStr = Prefs[Prefs.MANUAL_RPC_LARGE_TEXT, ""]
        val currentSmallTextStr = Prefs[Prefs.MANUAL_RPC_SMALL_TEXT, ""]
        val currentStreamUrl = Prefs[Prefs.MANUAL_RPC_STREAM_URL, ""]
        val currentPartyCurrentSize = Prefs[Prefs.MANUAL_RPC_PARTY_CURRENT_SIZE, ""]
        val currentPartyMaxSize = Prefs[Prefs.MANUAL_RPC_PARTY_MAX_SIZE, ""]
        val currentTemplateName = Prefs[Prefs.MANUAL_RPC_TEMPLATE_NAME, TemplateKeys.APP_NAME]
        val currentTemplateDetails = Prefs[Prefs.MANUAL_RPC_TEMPLATE_DETAILS, TemplateKeys.MEDIA_TITLE]
        val currentTemplateState = Prefs[Prefs.MANUAL_RPC_TEMPLATE_STATE, TemplateKeys.MEDIA_ARTIST]
        val currentUseAppsRpc = Prefs[Prefs.MANUAL_RPC_USE_APPS_RPC, false]
        val currentUseMediaRpc = Prefs[Prefs.MANUAL_RPC_USE_MEDIA_RPC, true]

        if (richMediaInfo != null &&
            Prefs[Prefs.scopedKey(Prefs.MANUAL_RPC_HIDE_ON_PAUSE, RPC_INSTANCE_MANUAL), false] &&
            (richMediaInfo.playbackState == PlaybackState.STATE_PAUSED ||
                richMediaInfo.playbackState == PlaybackState.STATE_STOPPED)
        ) {
            if (currentUseAppsRpc) {
                startAppDetectionCoroutine()
            } else if (kizzyRPC?.isRpcRunning() == true) {
                kizzyRPC?.clearPresence()
                lastHadPresence = false
                lastSentPresenceKey = null
                notifyIdleIfNeeded()
            }
            return
        }

        val currentContextIsMedia =
            currentUseMediaRpc && richMediaInfo != null && richMediaInfo.appName != null
        val currentContextIsApp = currentUseAppsRpc && appInfo != null && appInfo.name.isNotEmpty()

        val processor = TemplateProcessor(
            mediaMetadata = rawMediaMetadata,
            mediaPlayerAppName = richMediaInfo?.appName,
            mediaPlayerPackageName = richMediaInfo?.packageName,
            detectedAppInfo = appInfo,
            batteryLevel = currentBatteryLevel(),
            playbackState = richMediaInfo?.playbackState
        )

        var finalSmallImageChannelUrl: String? = null
        val finalName: String?
        val finalDetails: String?
        val finalState: String?
        var finalLargeImage: RpcImage?
        var finalSmallImage: RpcImage?
        val finalLargeText: String?
        val finalSmallText: String?
        val finalTimestamps: Duration?
        val finalEndOffset: Duration?
        val effectivePackageName: String?
        var totalDuration: Duration = Duration.ZERO
        var positionDuration: Duration = Duration.ZERO

        if (currentContextIsMedia) {
            effectivePackageName = richMediaInfo.packageName
            // Compute total and elapsed durations using Duration primitives before deriving scalar fields.
            totalDuration = richMediaInfo.duration.milliseconds.coerceAtLeast(Duration.ZERO)
            positionDuration = richMediaInfo.position.milliseconds
                .coerceAtLeast(Duration.ZERO)
                .let { pos -> if (totalDuration > Duration.ZERO) pos.coerceAtMost(totalDuration) else pos }

            currentMediaProgressSec = positionDuration.inWholeSeconds.toInt()
            currentMediaDurationSec = totalDuration.inWholeSeconds.toInt()
            currentMediaPositionMs = positionDuration.inWholeMilliseconds
            isPaused = richMediaInfo.playbackState != PlaybackState.STATE_PLAYING &&
                richMediaInfo.playbackState != PlaybackState.STATE_BUFFERING &&
                richMediaInfo.playbackState != PlaybackState.STATE_CONNECTING

            if (Prefs[Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE, false]) {
                val titleSource = Prefs[Prefs.MANUAL_RPC_TITLE_SOURCE, "title"]
                finalName = if (titleSource == "artist") richMediaInfo.artist else richMediaInfo.title
                finalDetails = resolveTemplateValue(
                    processor.process(currentTemplateDetails),
                    richMediaInfo.appName
                )
                finalState = resolveTemplateValue(
                    processor.process(currentTemplateState),
                    richMediaInfo.state.takeIf { titleSource != "artist" }
                )
            } else {
                finalName = resolveTemplateValue(
                    processor.process(currentTemplateName),
                    richMediaInfo.appName
                )
                finalDetails = resolveTemplateValue(
                    processor.process(currentTemplateDetails),
                    richMediaInfo.details
                )
                finalState = resolveTemplateValue(
                    processor.process(currentTemplateState),
                    richMediaInfo.state
                )
            }

            val hideCoverArt = Prefs[Prefs.RPC_HIDE_COVER_ART, false]
            val showCoverArt = Prefs[Prefs.MANUAL_RPC_SHOW_COVER_ART, true] && !hideCoverArt
            val showAppIcon = Prefs[Prefs.MANUAL_RPC_SHOW_APP_ICON, false] && !hideCoverArt
            val showChannelIcon = Prefs[Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON, false] && !hideCoverArt
            val showPlaybackState = Prefs[Prefs.MANUAL_RPC_SHOW_PLAYBACK_STATE, true]

            finalLargeImage = when {
                showCoverArt -> richMediaInfo.coverArt ?: richMediaInfo.appIcon
                showAppIcon -> richMediaInfo.appIcon
                else -> null
            }

            finalSmallImage = when {
                showChannelIcon -> {
                    val channelAvatar = resolveChannelAvatar(richMediaInfo) ?: richMediaInfo.smallImage
                    if (channelAvatar != null) {
                        finalSmallImageChannelUrl = richMediaInfo.channelUrl
                    }
                    channelAvatar
                }
                showPlaybackState -> richMediaInfo.playbackStateIcon
                showAppIcon && finalLargeImage != richMediaInfo.appIcon -> richMediaInfo.appIcon
                else -> null
            }

            finalLargeText = richMediaInfo.largeText ?: richMediaInfo.playlistName
            finalSmallText = when {
                finalSmallImage == richMediaInfo.appIcon -> richMediaInfo.appName
                finalSmallImageChannelUrl != null -> richMediaInfo.state?.takeIf { it.isNotEmpty() }
                else -> null
            }

            // Fall back to positionDuration when richMediaInfo.startOffset is absent so Discord renders a live timeline.
            val rawStartOffset: Duration = (richMediaInfo.startOffset ?: positionDuration).coerceAtLeast(Duration.ZERO)
            finalTimestamps = if (!isPaused) resolveTimestamps(rawStartOffset) else null
            finalEndOffset = if (!isPaused && finalTimestamps != null && totalDuration > Duration.ZERO) {
                (totalDuration - finalTimestamps).coerceAtLeast(Duration.ZERO)
            } else {
                null
            }
        } else if (currentContextIsApp) {
            effectivePackageName = appInfo.packageName
            finalName = resolveTemplateValue(processor.process(currentTemplateName), appInfo.name)
            finalDetails = resolveTemplateValue(processor.process(currentTemplateDetails), appInfo.details)
            finalState = resolveTemplateValue(processor.process(currentTemplateState), appInfo.state)
            finalLargeImage = appInfo.largeImage
            finalSmallImage = appInfo.smallImage
            finalLargeText = appInfo.largeText
            finalSmallText = appInfo.smallText
            finalTimestamps = resolveTimestamps(appInfo.startOffset)
            finalEndOffset = null
        } else {
            finalName = null
            finalDetails = null
            finalState = null
            finalLargeImage = null
            finalSmallImage = null
            finalLargeText = null
            finalSmallText = null
            finalTimestamps = null
            finalEndOffset = null
            effectivePackageName = null
        }

        val rpcDataIsEmpty =
            finalName.isNullOrEmpty() && finalDetails.isNullOrEmpty() && finalState.isNullOrEmpty()

        if (rpcDataIsEmpty) {
            if (kizzyRPC?.isRpcRunning() == true) {
                kizzyRPC?.clearPresence()
                lastHadPresence = false
                lastSentPresenceKey = null
                notifyIdleIfNeeded()
            }
            return
        }

        val mediaUrl = rawMediaMetadata?.let {
            metadataResolver.getDirectMediaUrl(it, richMediaInfo?.packageName)
                ?: metadataResolver.getMediaUrl(it, richMediaInfo?.packageName)
        } ?: richMediaInfo?.mediaUrl
        val songLink = YouTubeResolver.primaryMediaUrl(
            mediaUrl,
            richMediaInfo?.albumUrl,
            richMediaInfo?.channelUrl ?: richMediaInfo?.artistUrl,
        )
        val detailsUrl = songLink
            ?: MediaServiceResolver.mediaSearchUrl(
                richMediaInfo?.packageName ?: effectivePackageName ?: "",
                richMediaInfo?.title ?: finalDetails ?: finalName ?: "",
            )
            ?: MediaServiceResolver.browserSearchUrl(
                richMediaInfo?.title ?: finalDetails ?: finalName ?: "",
            )

        val stateUrl = richMediaInfo?.artistUrl
            ?: MediaServiceResolver.artistUrl(
                richMediaInfo?.packageName ?: effectivePackageName,
                richMediaInfo?.artist ?: richMediaInfo?.state ?: "",
            )

        val largeUrl = YouTubeResolver.largeImageUrl(
            mediaUrl,
            richMediaInfo?.albumUrl,
            richMediaInfo?.playlistUrl,
        )
        val smallUrl = MediaServiceResolver.appDownloadUrl(richMediaInfo?.packageName)
        val finalLargeUrl = largeUrl ?: smallUrl

        if (currentLargeImageStr.isNotBlank()) {
            finalLargeImage = currentLargeImageStr.toRpcImage()
        }
        if (currentSmallImageStr.isNotBlank()) {
            finalSmallImage = currentSmallImageStr.toRpcImage()
        }

        val useButtons = Prefs[Prefs.MANUAL_RPC_USE_BUTTONS, false]
        val button1Text = Prefs[Prefs.MANUAL_RPC_BUTTON1_TEXT, ""]
        val button1Url = Prefs[Prefs.MANUAL_RPC_BUTTON1_URL, ""]
        val button2Text = Prefs[Prefs.MANUAL_RPC_BUTTON2_TEXT, ""]
        val button2Url = Prefs[Prefs.MANUAL_RPC_BUTTON2_URL, ""]
        // ManualRpcViewModel stores these scoped by instanceId; read them with the same scope.
        val useCustomAppId = Prefs[Prefs.scopedKey(Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID, currentInstanceId), false]
        val customAppId = Prefs[Prefs.scopedKey(Prefs.MANUAL_RPC_APPLICATION_ID, currentInstanceId), ""]

        val presenceKey = listOf(
            finalName,
            finalDetails,
            finalState,
            currentLargeTextStr.takeIf { it.isNotEmpty() } ?: finalLargeText,
            currentSmallTextStr.takeIf { it.isNotEmpty() } ?: finalSmallText,
            finalLargeImage?.toUrlString() ?: finalLargeImage?.toString(),
            finalSmallImage?.toUrlString() ?: finalSmallImage?.toString(),
            finalSmallImageChannelUrl,
            finalTimestamps?.inWholeMilliseconds?.toString(),
            finalEndOffset?.inWholeMilliseconds?.toString(),
            effectivePackageName,
            richMediaInfo?.playbackState?.toString(),
            currentActivityType,
            currentStatus,
            currentLargeImageStr,
            currentSmallImageStr,
            currentStreamUrl,
            currentPartyCurrentSize,
            currentPartyMaxSize,
            useButtons.toString(),
            button1Text,
            button1Url,
            button2Text,
            button2Url,
            useCustomAppId.toString(),
            customAppId,
        )
        val hasMeaningfulChange = presenceKey != lastSentPresenceKey
        if (!rpcPacer.acquireSendSlot(hasMeaningfulChange = hasMeaningfulChange, forceRefresh = forceRefresh)) {
            return
        }

        val resolvedActivityType = currentActivityType.takeIf { it.isNotEmpty() }?.toIntOrNull()
            ?: ActivityTypeResolver.resolve(
                packageName = effectivePackageName,
                isMusicMetadata = richMediaInfo?.isMusicMetadata == true,
                fallback = Prefs[Prefs.CUSTOM_ACTIVITY_TYPE, ActivityTypeResolver.PLAYING],
                useAutomaticDetection = Prefs[Prefs.AUTO_ACTIVITY_TYPE, true],
            )

        // Give each clone a distinct application name so Discord can show them
        // as separate activities instead of merging identical titles.
        val presenceName = if (currentInstanceId != RPC_INSTANCE_MANUAL) {
            val cloneLabel = Prefs.getHomeRpcInstances()
                .firstOrNull { it.id == currentInstanceId }
                ?.label
                ?.takeIf { it.isNotBlank() }
            if (cloneLabel != null && !(finalName ?: "").contains(cloneLabel)) {
                "${finalName ?: ""} • $cloneLabel"
            } else {
                finalName ?: ""
            }
        } else {
            finalName ?: ""
        }

        val commonRpc = CommonRpc(
            name = presenceName,
            type = resolvedActivityType,
            details = finalDetails,
            state = finalState,
            detailsUrl = detailsUrl,
            stateUrl = stateUrl,
            largeImage = finalLargeImage,
            smallImage = finalSmallImage,
            smallImageChannelUrl = finalSmallImageChannelUrl,
            largeUrl = finalLargeUrl,
            largeText = currentLargeTextStr.takeIf { it.isNotEmpty() } ?: finalLargeText,
            smallText = currentSmallTextStr.takeIf { it.isNotEmpty() } ?: finalSmallText,
            startOffset = finalTimestamps,
            endOffset = finalEndOffset,
            packageName = effectivePackageName ?: "",
            appPackage = effectivePackageName ?: "",
            appName = richMediaInfo?.appName ?: effectivePackageName ?: "",
            playbackState = richMediaInfo?.playbackState,
            mediaUrl = rawMediaMetadata?.let {
                metadataResolver.getMediaUrl(it, richMediaInfo?.packageName)
            },
            partyCurrentSize = currentPartyCurrentSize.toIntOrNull(),
            partyMaxSize = currentPartyMaxSize.toIntOrNull(),
        )

        kizzyRPC?.clearButtons()
        if (useButtons) {
            if (button1Text.isNotEmpty() && button1Url.isNotEmpty()) {
                kizzyRPC?.setButton1(button1Text, button1Url)
            }
            if (button2Text.isNotEmpty() && button2Url.isNotEmpty()) {
                kizzyRPC?.setButton2(button2Text, button2Url)
            }
        } else {
            val buttonMediaUrl = rawMediaMetadata?.let {
                metadataResolver.getMediaUrl(it, richMediaInfo?.packageName)
            } ?: MediaServiceResolver.mediaSearchUrl(
                effectivePackageName,
                finalName.takeIf { !it.isNullOrBlank() } ?: finalDetails,
            ) ?: MediaServiceResolver.browserSearchUrl(
                finalName.takeIf { !it.isNullOrBlank() } ?: finalDetails,
            )
            buttonMediaUrl?.takeIf { it.isNotBlank() }?.let { url ->
                kizzyRPC?.setButton1(
                    MediaServiceResolver.mediaLinkLabel(
                        url,
                        effectivePackageName,
                        commonRpc.type,
                    ),
                    url,
                )
            }
            rawMediaMetadata?.let { metadata ->
                metadataResolver.getArtistUrl(metadata, richMediaInfo?.packageName)?.let { url ->
                    kizzyRPC?.setButton2(
                        MediaServiceResolver.artistButtonLabel(effectivePackageName),
                        url,
                    )
                }
            }
        }

        if (useCustomAppId) {
            kizzyRPC?.setApplicationId(customAppId)
        }
        if (currentStreamUrl.isNotBlank()) {
            kizzyRPC?.setStreamUrl(currentStreamUrl)
        }

        val resolvedStatus = currentStatus.takeIf { it.isNotEmpty() }
        kizzyRPC?.updateRPC(
            commonRpc = commonRpc,
            enableTimestamps = Prefs[Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true],
            status = resolvedStatus,
            forceRefresh = forceRefresh || hasMeaningfulChange,
            priority = 1,
        )
        lastSentPresenceKey = presenceKey
        lastHadPresence = true

        val rpcConfig = RpcConfig(
            name = finalName.orEmpty(),
            details = finalDetails.orEmpty(),
            state = finalState.orEmpty(),
            type = commonRpc.type.toString(),
            timestampsStart = finalTimestamps?.inWholeMilliseconds?.toString().orEmpty(),
            timestampsStop = finalEndOffset?.inWholeMilliseconds?.toString().orEmpty(),
            largeText = finalLargeText.orEmpty(),
            smallText = finalSmallText.orEmpty(),
            detailsUrl = commonRpc.detailsUrl.orEmpty(),
            stateUrl = commonRpc.stateUrl.orEmpty(),
            largeUrl = commonRpc.largeUrl.orEmpty(),
            smallUrl = commonRpc.smallUrl.orEmpty(),
            largeImage = finalLargeImage?.toUrlString().orEmpty(),
            smallImage = finalSmallImageChannelUrl ?: finalSmallImage?.toUrlString().orEmpty(),
            button1 = kizzyRPC?.currentButtons()?.getOrNull(0)?.label.orEmpty(),
            button1link = kizzyRPC?.currentButtons()?.getOrNull(0)?.url.orEmpty(),
            button2 = kizzyRPC?.currentButtons()?.getOrNull(1)?.label.orEmpty(),
            button2link = kizzyRPC?.currentButtons()?.getOrNull(1)?.url.orEmpty(),
            status = resolvedStatus,
            url = currentStreamUrl.ifEmpty { "" },
            partyCurrentSize = currentPartyCurrentSize.ifEmpty { "" },
            partyMaxSize = currentPartyMaxSize.ifEmpty { "" },
        )
        LastPresence.rememberExperimental(rpcConfig)
        rpcManager.setCurrentPresenceConfig(rpcConfig, currentInstanceId)

        val now = System.currentTimeMillis()
        val elapsedSinceNotify = (now - lastNotificationUpdateMs).coerceAtLeast(0L).milliseconds
        if (elapsedSinceNotify >= NOTIFICATION_MIN_INTERVAL) {
            lastNotificationUpdateMs = now
            val notifTitle = finalName.takeIf { !it.isNullOrEmpty() } ?: getString(R.string.app_name_full)
            val notifText = if (totalDuration > Duration.ZERO) {
                val currentStr = formatDuration(positionDuration)
                val totalStr = formatDuration(totalDuration)
                val label = listOfNotNull(finalDetails, finalState).joinToString(" · ")
                if (label.isEmpty()) "$currentStr / $totalStr" else "$label ($currentStr / $totalStr)"
            } else {
                listOfNotNull(finalDetails, finalState).joinToString(" · ")
                    .ifEmpty { getString(R.string.idling_notification) }
            }

            notificationManager.notify(
                Constants.NOTIFICATION_ID_MANUAL_RPC,
                buildServiceNotification(
                    title = notifTitle,
                    contentText = notifText,
                    largeImage = finalLargeImage,
                    progressMax = totalDuration,
                    progress = positionDuration,
                )
            )
        }
    }

    private suspend fun resolveChannelAvatar(richMediaInfo: RichMediaMetadata): RpcImage.ExternalImage? {
        val byChannel = richMediaInfo.channelUrl?.let { channelUrl ->
            YouTubeResolver.lookupChannelAvatarByChannelUrl(channelUrl)
        }
        if (byChannel != null) {
            return RpcImage.ExternalImage(byChannel)
        }
        val byVideo = richMediaInfo.mediaUrl?.let { url ->
            YouTubeResolver.extractVideoId(url)?.let { videoId ->
                YouTubeResolver.lookupChannelAvatar(videoId)
            }
        }
        return byVideo?.let { RpcImage.ExternalImage(it) }
    }

    private fun activeSessionsListener(
        mediaSessions: List<MediaController>?,
        isEvent: Boolean = true,
    ) {
        val mediaEnabled = Prefs[Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc]
        val appsEnabled = Prefs[Prefs.MANUAL_RPC_USE_APPS_RPC, useAppsRpc]
        useMediaRpc = mediaEnabled
        useAppsRpc = appsEnabled

        if (!mediaEnabled) {
            if (appsEnabled && !isMediaSessionActive) {
                startAppDetectionCoroutine()
            } else if (!appsEnabled) {
                launchPresenceUpdate {
                    updatePresence(appInfo = null, richMediaInfo = null, rawMediaMetadata = null, forceRefresh = true)
                }
            }
            return
        }
        logger.d(TAG, "Active media sessions changed (isEvent=$isEvent)")

        currentMediaController?.unregisterCallback(mediaControllerCallback)
        currentMediaController = null

        if (!mediaSessions.isNullOrEmpty()) {
            currentMediaController = mediaSessions.firstOrNull {
                enabledExperimentalApps.contains(it.packageName) || Prefs.isMediaAppEnabled(it.packageName)
            }
            currentMediaController?.registerCallback(mediaControllerCallback)
            isMediaSessionActive = currentMediaController != null
        } else {
            isMediaSessionActive = false
        }

        launchPresenceUpdate {
            val richMediaData = fetchPlayingMediaWithRetry()
            if (richMediaData.appName != null && useMediaRpc) {
                updatePresence(
                    richMediaInfo = richMediaData,
                    rawMediaMetadata = currentMediaController?.metadata,
                    forceRefresh = true,
                )
            } else if (useAppsRpc) {
                startAppDetectionCoroutine()
            }
        }
    }

    private inner class MediaControllerCallback : MediaController.Callback() {
        private fun handleMediaUpdate() {
            if (!Prefs[Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc]) return

            launchPresenceUpdate {
                delay(METADATA_CALLBACK_DEBOUNCE)
                val richMediaData = getCurrentPlayingMediaAll.invoke()
                if (richMediaData.appName != null && Prefs[Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc]) {
                    val freshController = try {
                        mediaSessionManager
                            .getActiveSessions(ComponentName(this@ManualRpcService, NotificationListener::class.java))
                            .firstOrNull { it.packageName == richMediaData.packageName }
                    } catch (_: SecurityException) {
                        null
                    }
                    updatePresence(
                        richMediaInfo = richMediaData,
                        rawMediaMetadata = freshController?.metadata,
                        forceRefresh = true,
                    )
                } else if (Prefs[Prefs.MANUAL_RPC_USE_APPS_RPC, useAppsRpc]) {
                    startAppDetectionCoroutine()
                } else {
                    updatePresence(appInfo = null, richMediaInfo = null, rawMediaMetadata = null, forceRefresh = true)
                }
            }
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            super.onPlaybackStateChanged(state)
            handleMediaUpdate()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            super.onMetadataChanged(metadata)
            handleMediaUpdate()
        }

        override fun onSessionDestroyed() {
            super.onSessionDestroyed()
            currentMediaController?.unregisterCallback(this)
            currentMediaController = null
            isMediaSessionActive = false

            launchPresenceUpdate {
                if (Prefs[Prefs.MANUAL_RPC_USE_APPS_RPC, useAppsRpc]) {
                    startAppDetectionCoroutine()
                } else {
                    updatePresence(appInfo = null, richMediaInfo = null, rawMediaMetadata = null, forceRefresh = true)
                }
            }
        }
    }

    private fun resolveTimestamps(contextTimestamps: Duration?): Duration? {
        if (!Prefs[Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true]) return null
        val sanitizedContext = contextTimestamps?.coerceAtLeast(Duration.ZERO)
        return when (Prefs[Prefs.MANUAL_RPC_TIMESTAMP_MODE, "default"]) {
            "current" -> sanitizedContext
            "custom" -> {
                // Avoid dereferencing a nullable start when only custom end is set.
                val customStart = Prefs[Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START, ""]
                    .toLongOrNull()
                    ?.milliseconds
                    ?.coerceAtLeast(Duration.ZERO)
                customStart
            }
            else -> sanitizedContext
        }
    }

    private fun currentBatteryLevel(): Int? = try {
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
    } catch (_: Exception) {
        null
    }

    private fun resolveTemplateValue(result: String?, fallback: String?): String? {
        val resolved = result?.trim()
        if (resolved == null || resolved.isEmpty() || resolved.startsWith("{")) {
            return fallback
        }
        return resolved
    }

    override fun onDestroy() {
        AppUtils.unregisterRpcService(this)
        PauseRpcHostRegistry.unregister(this)
        if (::mediaSessionManager.isInitialized) {
            try {
                mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            } catch (e: Exception) {
                logger.e(TAG, "removeOnActiveSessionsChangedListener failed: ${e.message}")
            }
        }
        currentMediaController?.unregisterCallback(mediaControllerCallback)
        stopPeriodicRefresh()
        appDetectionJob?.cancel()
        presenceUpdateJob?.cancel()
        clearDetectedAppTimestamp()
        serviceJob.cancel()

        val rpc = kizzyRPC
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
        val manualStillEnabled = RpcManager.RpcType.ManualRpc in rpcManager.activeRpc.value
        if (!explicitStop && manualStillEnabled) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        }
        manualCloneInstanceIds.forEach { CloneNotificationHelper.cancel(notificationManager, it) }
        manualCloneInstanceIds.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // RpcTargetHost implementation — hide-RPC-on-pause coordination
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    override fun isMediaRpcRunning(): Boolean = false

    override suspend fun pauseMediaRpcForPause() {}

    override suspend fun resumeMediaRpcAfterPause() {}

    override fun isManualRpcRunning(): Boolean = kizzyRPC?.isRpcRunning() == true

    override suspend fun pauseManualRpcForMedia() {
        stopPeriodicRefresh()
        appDetectionJob?.cancel()
        appDetectionJob = null
        serviceScope.launch {
            kizzyRPC?.clearPresence()
        }
        try {
            notificationManager.cancel(com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_ID_CUSTOM_RPC)
        } catch (_: Exception) {}
    }

    override suspend fun resumeManualRpcAfterMedia() {
        startPeriodicRefresh()
        serviceScope.launch {
            kizzyRPC?.let { rpc ->
                rpc.build(forceRefresh = true, priority = 1)
            }
        }
    }

    override fun getActiveClonedInstanceIds(): Set<String> = manualCloneInstanceIds.toSet()

    override suspend fun pauseClonedRpcForMedia(instanceId: String) {
        serviceScope.launch {
            multiRpc.customSession(instanceId)?.let { rpc ->
                rpc.clearPresence()
            }
        }
    }

    override suspend fun resumeClonedRpcAfterMedia(instanceId: String) {
        serviceScope.launch {
            multiRpc.customSession(instanceId)?.let { rpc ->
                rpc.build(forceRefresh = true, priority = 1)
            }
        }
    }

    private fun formatDuration(duration: Duration): String {
        val safe = duration.coerceAtLeast(Duration.ZERO)
        return safe.toComponents { hours, minutes, seconds, _ ->
            if (hours > 0) {
                String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
            }
        }
    }
}