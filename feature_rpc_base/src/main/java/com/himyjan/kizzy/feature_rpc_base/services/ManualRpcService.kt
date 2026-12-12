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
import com.himyjan.kizzy.data.rpc.resolvedPresenceTextOr
import com.himyjan.kizzy.data.rpc.LiveLyricsHolder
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
import java.util.Locale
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
import java.util.concurrent.ConcurrentHashMap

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
 * detected foreground apps, and template configurations across built-in and cloned instances.
 */
@Suppress("DEPRECATION")
@AndroidEntryPoint
class ManualRpcService : Service(), RpcTargetHost {

    @Inject lateinit var json: Json
    @Inject lateinit var multiRpc: MultiRpcManager
    @Inject lateinit var getCurrentPlayingMediaAll: GetCurrentPlayingMediaAll
    @Inject lateinit var metadataResolver: MetadataResolver
    @Inject lateinit var getCurrentlyRunningApp: GetCurrentlyRunningApp
    @Inject lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine
    @Inject lateinit var logger: Logger
    @Inject lateinit var notificationManager: NotificationManager
    @Inject lateinit var notificationBuilder: Notification.Builder
    @Inject lateinit var rpcManager: RpcManager

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    // Serializes presence updates and state transitions so concurrent session callbacks,
    // app-detection ticks, and intent actions never race or overwrite one another.
    private val presenceMutex = Mutex()

    private var kizzyRPC: KizzyRPC? = null
    private var lastNotificationUpdateMs: Long = 0L
    private var lastNotificationSignature: String? = null
    private var currentInstanceId: String = RPC_INSTANCE_MANUAL

    /**
     * Reads a Manual RPC setting for the instance currently being applied.
     *
     * The editor writes every MANUAL_RPC_* value through Prefs.scopedKey(key, instanceId):
     * built-ins keep the plain key while clones get a per-instance key. Reading through the
     * same scoping here is what makes a clone's overrides actually take effect. Always use
     * these helpers instead of Prefs[...] for per-instance Manual RPC settings.
     */
    private fun manualPref(key: String, default: String): String =
        Prefs[Prefs.scopedKey(key, currentInstanceId), default]

    private fun manualPref(key: String, default: Boolean): Boolean =
        Prefs[Prefs.scopedKey(key, currentInstanceId), default]
    private val manualCloneInstanceIds = mutableSetOf<String>()
    private var explicitStop = false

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

    /**
     * Cache for channel-avatar resolution, keyed by the channel URL + media identity.
     *
     * [resolveChannelAvatar] is called on every presence tick (~1-3s). Without this cache,
     * an unchanged song re-runs the avatar lookup each tick — including downloading a
     * 56KB page for non-YouTube channel URLs (e.g. streetvoice.com/zumi). Cache both
     * positive results and misses so an unchanged session resolves the avatar once.
     */
    private data class CachedChannelAvatar(val url: String?, val timestamp: Long)
    private val channelAvatarCache = ConcurrentHashMap<String, CachedChannelAvatar>()

    /** Cached avatar is trusted for 10 min; misses expire quickly so retries can succeed. */
    private val channelAvatarCacheTtlMs = 10L * 60L * 1_000L
    private val channelAvatarNegativeTtlMs = 30L * 1_000L
    /** Last battery level included in a sent presence, used to debounce {{battery}} template updates. */
    private var lastBatteryLevelForPresence: Int? = null
    /** Last rendered lyric line included in a sent presence, used to debounce {{lyrics}} template updates. */
    private var lastLyricLineForPresence: String? = null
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
        val raw = Prefs[Prefs.ENABLED_EXPERIMENTAL_APPS, "[]"]
        if (raw.isBlank()) emptyList() else json.decodeFromString(raw)
    } catch (_: Exception) {
        emptyList()
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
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
        presenceUpdateJob = serviceScope.launch {
            presenceMutex.withLock {
                block()
            }
        }
    }

    private fun startPeriodicRefresh() {
        if (periodicRefreshJob?.isActive == true) return
        periodicRefreshJob = serviceScope.launch {
            while (isActive) {
                delay(MAX_RPC_IDLE_INTERVAL)
                try {
                    presenceMutex.withLock {
                        val richMediaData = withContext(Dispatchers.IO) {
                            getCurrentPlayingMediaAll.invoke()
                        }
                        if (richMediaData.appName != null) {
                            updatePresenceLocked(
                                richMediaInfo = richMediaData,
                                rawMediaMetadata = null,
                                forceRefresh = false,
                            )
                        } else if (lastHadPresence && kizzyRPC?.isRpcRunning() == true) {
                            kizzyRPC?.build(forceRefresh = false, priority = 1)
                        }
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
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val restartIntent = Intent(this, ManualRpcService::class.java).apply {
            action = Constants.ACTION_RESTART_SERVICE
        }
        val restartPendingIntent = PendingIntent.getService(
            this,
            1,
            restartIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = Notification.Builder(this, Constants.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_manual_rpc)
            .setContentTitle(title)
            .setContentText(contentText)
            // Tap the ongoing notification to return to Kizzy, consistent with
            // the Media/App Detection foreground notifications.
            .setContentIntent(appLaunchPendingIntent())
            .setOngoing(true)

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

    private suspend fun postNotificationIfNeeded(
        title: String,
        contentText: String,
        largeImage: RpcImage? = null,
        progressMax: Duration = Duration.ZERO,
        progress: Duration = Duration.ZERO,
        force: Boolean = false,
    ) {
        val signature = "$title|$contentText|${largeImage?.toUrlString()}|${progressMax.inWholeSeconds}|${progress.inWholeSeconds}"
        val now = System.currentTimeMillis()
        val elapsedSinceNotify = (now - lastNotificationUpdateMs).coerceAtLeast(0L).milliseconds
        if (!force && signature == lastNotificationSignature && elapsedSinceNotify < NOTIFICATION_MIN_INTERVAL) {
            return
        }
        if (!force && elapsedSinceNotify < NOTIFICATION_MIN_INTERVAL) {
            return
        }

        lastNotificationUpdateMs = now
        lastNotificationSignature = signature
        notificationManager.notify(
            Constants.NOTIFICATION_ID_MANUAL_RPC,
            buildServiceNotification(
                title = title,
                contentText = contentText,
                largeImage = largeImage,
                progressMax = progressMax,
                progress = progress,
            ),
        )
    }

    private suspend fun notifyIdleIfNeeded() {
        postNotificationIfNeeded(
            title = getString(R.string.service_enabled),
            contentText = getString(R.string.idling_notification),
        )
    }

    private suspend fun fetchPlayingMediaWithRetry(): RichMediaMetadata {
        var richMediaData = runCatching {
            withContext(Dispatchers.IO) { getCurrentPlayingMediaAll.invoke() }
        }.getOrNull() ?: RichMediaMetadata()
        var attempt = 1
        while (richMediaData.appName == null && attempt < MAX_MEDIA_RETRY_ATTEMPTS) {
            logger.d(
                TAG,
                "fetchPlayingMediaWithRetry attempt $attempt: appName=${richMediaData.appName}, title=${richMediaData.title}, pkg=${richMediaData.packageName}",
            )
            delay(MEDIA_RETRY_BASE_DELAY * attempt)
            richMediaData = runCatching {
                withContext(Dispatchers.IO) { getCurrentPlayingMediaAll.invoke() }
            }.getOrNull() ?: RichMediaMetadata()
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
        // The editor sends ACTION_RESTART_SERVICE with EXTRA_INSTANCE_ID so edits to a
        // clone are re-read from that clone's scoped prefs. Keep the id for restarts too;
        // otherwise clone edits silently reloaded and updated the built-in instance.
        val requestedInstanceId = intent?.getStringExtra(Constants.EXTRA_INSTANCE_ID)
            ?.takeIf { it.isNotBlank() }
        currentInstanceId = if (
            (action == Constants.ACTION_ADD_INSTANCE || action == Constants.ACTION_RESTART_SERVICE) &&
            requestedInstanceId != null
        ) {
            requestedInstanceId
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
                stopAppDetectionCoroutine()
                stopPeriodicRefresh()
                rpcManager.removePresenceConfig(currentInstanceId)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            if (useAppsRpc) {
                startAppDetectionCoroutine()
            }
            return START_STICKY
        }

        if (action == Constants.ACTION_STOP_SERVICE) {
            // Guard against re-entrant stop: stopAllInstancesOfType() sends ACTION_STOP_SERVICE
            // again for each active instance, which would cause an infinite loop.
            if (explicitStop) {
                return START_NOT_STICKY
            }
            explicitStop = true
            stopPeriodicRefresh()
            stopAppDetectionCoroutine()
            presenceUpdateJob?.cancel()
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
                try {
                    kizzyRPC?.clearPresence()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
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
                // addInstance() is what actually creates/registers the isolated session.
                // Resolving customSession() before that (at the top of onStartCommand)
                // returned null, so every following updateRPC() was a silent no-op.
                kizzyRPC = multiRpc.customSession(instanceId) ?: kizzyRPC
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
                ComponentName(this, NotificationListener::class.java),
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        Constants.NOTIFICATION_ID_MANUAL_RPC,
                        foregroundNotification,
                        FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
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
                    ComponentName(this@ManualRpcService, NotificationListener::class.java),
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
                        presenceMutex.withLock {
                            updatePresenceLocked(
                                richMediaInfo = directMedia,
                                rawMediaMetadata = null,
                                forceRefresh = true,
                            )
                        }
                        foundMedia = true
                    }
                }
                if (!foundMedia && useAppsRpc) {
                    startAppDetectionCoroutine()
                }
            }

            startPeriodicRefresh()
            if (lastHadPresence) kizzyRPC?.build(priority = 1)
        }

        return START_STICKY
    }

    override fun onTaskRemoved(intent: Intent?) {
        super.onTaskRemoved(intent)
        logger.d(TAG, "onTaskRemoved: user swiped app from Recents")
        if (!explicitStop) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        } else {
            logger.d(TAG, "onTaskRemoved: explicit stop, skipping RPC recovery scheduling")
        }
    }

    private fun startAppDetectionCoroutine() {
        if (appDetectionJob?.isActive == true) return

        appDetectionJob = serviceScope.launch {
            var currentPackageName = ""
            var nextDelay: Duration = APP_DETECTION_INTERVAL

            while (isActive) {
                var presenceChanged = false
                try {
                    refreshCachedPrefs()

                    if (!useAppsRpc || !hasUsageAccess()) {
                        nextDelay = nextDelay.saturatingBackoff(APP_DETECTION_MAX_IDLE_INTERVAL)
                        delay(nextDelay)
                        continue
                    }

                    val currentApp = withContext(Dispatchers.IO) {
                        getCurrentlyRunningApp()
                    }
                    if (currentApp.name.isNotEmpty() && currentApp.packageName != currentPackageName) {
                        val (aiApp, gameApp) = withContext(Dispatchers.IO) {
                            Pair(
                                dynamicActivityDetectionEngine.identifyAiApp(currentApp.packageName),
                                dynamicActivityDetectionEngine.identifyGame(currentApp.packageName),
                            )
                        }
                        val shouldShow = aiApp != null ||
                            gameApp != null ||
                            enabledExperimentalApps.contains(currentApp.packageName)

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
                            presenceMutex.withLock {
                                updatePresenceLocked(appInfo = appInfo, forceRefresh = true)
                            }
                        } else if ((!isMediaSessionActive || !useMediaRpc) && currentPackageName.isNotEmpty()) {
                            currentPackageName = ""
                            presenceChanged = true
                            clearDetectedAppTimestamp()
                            presenceMutex.withLock {
                                updatePresenceLocked(CommonRpc(), forceRefresh = true)
                            }
                        }
                    } else if (currentApp.name.isEmpty() && currentPackageName.isNotEmpty()) {
                        currentPackageName = ""
                        presenceChanged = true
                        clearDetectedAppTimestamp()
                        presenceMutex.withLock {
                            updatePresenceLocked(CommonRpc(), forceRefresh = true)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e(TAG, "Detection cycle failed: ${e.message}")
                }

                nextDelay = if (presenceChanged) {
                    APP_DETECTION_INTERVAL
                } else {
                    nextDelay.saturatingBackoff(APP_DETECTION_MAX_IDLE_INTERVAL)
                }
                delay(nextDelay)
            }
        }
    }

    private fun stopAppDetectionCoroutine() {
        appDetectionJob?.cancel()
        appDetectionJob = null
        clearDetectedAppTimestamp()
    }

    private fun Duration.saturatingBackoff(maxCap: Duration): Duration {
        val safeSelf = coerceAtLeast(Duration.ZERO)
        if (safeSelf >= maxCap) return maxCap
        val doubled = safeSelf * 2
        return if (doubled < safeSelf || doubled > maxCap) maxCap else doubled
    }

    private suspend fun updatePresenceLocked(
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

        val currentActivityType = manualPref(Prefs.MANUAL_RPC_ACTIVITY_TYPE, "")
        val currentStatus = manualPref(Prefs.MANUAL_RPC_STATUS, "online")
        val currentLargeImageStr = manualPref(Prefs.MANUAL_RPC_LARGE_IMAGE, "")
        val currentSmallImageStr = manualPref(Prefs.MANUAL_RPC_SMALL_IMAGE, "")
        // The editor labels these fields "Large text" / "Small text" but stores them under
        // the Custom-RPC-style keys ALBUM_NAME / PLAYBACK_STATUS_TEXT. Older presets used
        // MANUAL_RPC_LARGE_TEXT / SMALL_TEXT, so accept both; the editor's key wins when
        // both hold a value. Without this, typing into the editor fields had no effect.
        val currentLargeTextStr = manualPref(Prefs.MANUAL_RPC_ALBUM_NAME, "")
            .takeIf { it.isNotBlank() } ?: manualPref(Prefs.MANUAL_RPC_LARGE_TEXT, "")
        val currentSmallTextStr = manualPref(Prefs.MANUAL_RPC_PLAYBACK_STATUS_TEXT, "")
            .takeIf { it.isNotBlank() } ?: manualPref(Prefs.MANUAL_RPC_SMALL_TEXT, "")
        val currentStreamUrl = manualPref(Prefs.MANUAL_RPC_STREAM_URL, "")
        // Advanced Custom-RPC-style fields. All read through manualPref so a clone's
        // saved value overrides the built-in one instead of the global key.
        val currentPlatform = manualPref(Prefs.MANUAL_RPC_PLATFORM, "")
        val currentDetailsUrl = manualPref(Prefs.MANUAL_RPC_DETAILS_URL, "")
        val currentStateUrl = manualPref(Prefs.MANUAL_RPC_STATE_URL, "")
        val currentLargeUrl = manualPref(Prefs.MANUAL_RPC_LARGE_URL, "")
        val currentSmallUrl = manualPref(Prefs.MANUAL_RPC_SMALL_URL, "")
        // Party is a per-instance override (see manualPref), so clones get their own values.
        val currentPartyCurrentSize = manualPref(Prefs.MANUAL_RPC_PARTY_CURRENT_SIZE, "")
        val currentPartyMaxSize = manualPref(Prefs.MANUAL_RPC_PARTY_MAX_SIZE, "")
        val currentTemplateName = manualPref(Prefs.MANUAL_RPC_TEMPLATE_NAME, TemplateKeys.APP_NAME)
        val currentTemplateDetails = manualPref(Prefs.MANUAL_RPC_TEMPLATE_DETAILS, TemplateKeys.MEDIA_TITLE)
        val currentTemplateState = manualPref(Prefs.MANUAL_RPC_TEMPLATE_STATE, TemplateKeys.MEDIA_ARTIST)
        val currentUseAppsRpc = manualPref(Prefs.MANUAL_RPC_USE_APPS_RPC, false)
        val currentUseMediaRpc = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, true)
        val showLyrics = manualPref(Prefs.MANUAL_RPC_SHOW_LYRICS, false)
        val showAlbumName = manualPref(Prefs.MANUAL_RPC_SHOW_ALBUM_NAME, true)
        // Per-instance via manualPref: the editor writes a scoped key for clones, so
        // a clone can enable this independently of the built-in Manual RPC instance.
        val showAppNameInDetails = manualPref(Prefs.MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS, false)

        if (richMediaInfo != null &&
            manualPref(Prefs.MANUAL_RPC_HIDE_ON_PAUSE, false) &&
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

        // Show Lyrics was read but never applied: {{lyrics}} was silently stripped.
        val currentLyricLine = if (showLyrics) LiveLyricsHolder.state.value.lyricLine else null
        val processor = TemplateProcessor(
            mediaMetadata = rawMediaMetadata,
            mediaPlayerAppName = richMediaInfo?.appName,
            mediaPlayerPackageName = richMediaInfo?.packageName,
            detectedAppInfo = appInfo,
            batteryLevel = currentBatteryLevel(),
            playbackState = richMediaInfo?.playbackState,
            lyricLine = currentLyricLine,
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

            if (manualPref(Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE, false)) {
                val titleSource = manualPref(Prefs.MANUAL_RPC_TITLE_SOURCE, "title")
                finalName = if (titleSource == "artist") richMediaInfo.artist else richMediaInfo.title
                finalDetails = resolveTemplateValue(
                    processor.process(currentTemplateDetails),
                    richMediaInfo.appName,
                )
                finalState = resolveTemplateValue(
                    processor.process(currentTemplateState),
                    richMediaInfo.state.takeIf { titleSource != "artist" },
                )
            } else {
                finalName = resolveTemplateValue(
                    processor.process(currentTemplateName),
                    richMediaInfo.appName,
                )
                finalDetails = resolveTemplateValue(
                    processor.process(currentTemplateDetails),
                    richMediaInfo.details,
                )
                finalState = resolveTemplateValue(
                    processor.process(currentTemplateState),
                    richMediaInfo.state,
                )
            }

            val hideCoverArt = Prefs[Prefs.RPC_HIDE_COVER_ART, false]
            // An old mutual-exclusivity rule turned cover art off with Show App Icon and
            // made the app logo replace the track thumbnail. Cover art is primary again.
            val showCoverArt = (!hideCoverArt) &&
                (manualPref(Prefs.MANUAL_RPC_SHOW_COVER_ART, true) ||
                    manualPref(Prefs.MANUAL_RPC_SHOW_APP_ICON, false))
            val showAppIcon = manualPref(Prefs.MANUAL_RPC_SHOW_APP_ICON, false)
            val showChannelIcon = manualPref(Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON, false) && !hideCoverArt
            val showPlaybackState = manualPref(Prefs.MANUAL_RPC_SHOW_PLAYBACK_STATE, true)

            finalLargeImage = when {
                showCoverArt -> richMediaInfo.coverArt
                    ?: if (showAppIcon) richMediaInfo.appIcon else null
                showAppIcon -> richMediaInfo.appIcon
                else -> null
            }

            finalSmallImage = when {
                showChannelIcon -> {
                    val channelAvatar = resolveChannelAvatar(richMediaInfo) ?: richMediaInfo.smallImage
                    if (channelAvatar != null) {
                        // The small image is the channel avatar, so make its click target the
                        // channel page (a direct link), not the avatar asset URL. Fall back to
                        // the artist page and then the cached channel URL when needed.
                        finalSmallImageChannelUrl = richMediaInfo.channelUrl?.takeIf { it.isNotBlank() }
                            ?: richMediaInfo.artistUrl?.takeIf { it.isNotBlank() }
                            ?: richMediaInfo.smallImageChannelUrl
                    }
                    channelAvatar
                }
                showPlaybackState -> richMediaInfo.playbackStateIcon
                showAppIcon && finalLargeImage != richMediaInfo.appIcon -> richMediaInfo.appIcon
                else -> null
            }

            // Media album/playlist text is only a fallback; custom Large text wins.
            finalLargeText = if (showAlbumName) {
                richMediaInfo.largeText ?: richMediaInfo.playlistName
            } else {
                null
            }
            finalSmallText = when {
                finalSmallImage == richMediaInfo.appIcon -> richMediaInfo.appName
                finalSmallImageChannelUrl != null -> richMediaInfo.state?.takeIf { it.isNotEmpty() }
                else -> null
            }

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

        // Media RPC appends " • <app name>" to the details line when enabled.
        // Manual RPC used to ignore this setting entirely, so the toggle in the
        // editor did nothing (for both built-in and cloned instances). Derive the
        // app name from the context actually being displayed to avoid leaking a
        // stale media app name when an app-detection presence is active.
        val detailsAppName = when {
            currentContextIsMedia -> richMediaInfo.appName
            currentContextIsApp -> appInfo.name
            else -> null
        }?.takeIf { it.isNotBlank() }
        val presenceDetails = if (showAppNameInDetails && detailsAppName != null) {
            listOfNotNull(finalDetails?.takeIf { it.isNotBlank() }, detailsAppName)
                .joinToString(" • ")
        } else {
            finalDetails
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
            runCatching {
                metadataResolver.getDirectMediaUrl(it, richMediaInfo?.packageName)
                    ?: metadataResolver.getMediaUrl(it, richMediaInfo?.packageName)
            }.getOrNull()
        } ?: richMediaInfo?.mediaUrl
        val songLink = YouTubeResolver.primaryMediaUrl(
            mediaUrl,
            richMediaInfo?.albumUrl,
            richMediaInfo?.channelUrl ?: richMediaInfo?.artistUrl,
        )
        // Media-derived links are fallbacks: each Custom-RPC-style URL field overrides
        // its media counterpart when the user saved a non-blank value.
        val mediaDetailsUrl = songLink
            ?: MediaServiceResolver.mediaSearchUrl(
                richMediaInfo?.packageName ?: effectivePackageName ?: "",
                richMediaInfo?.title ?: finalDetails ?: finalName ?: "",
            )
            ?: MediaServiceResolver.browserSearchUrl(
                richMediaInfo?.title ?: finalDetails ?: finalName ?: "",
            )
        val detailsUrl = currentDetailsUrl.takeIf { it.isNotBlank() } ?: mediaDetailsUrl

        val mediaStateUrl = richMediaInfo?.artistUrl
            ?: MediaServiceResolver.artistUrl(
                richMediaInfo?.packageName ?: effectivePackageName,
                richMediaInfo?.artist ?: richMediaInfo?.state ?: "",
            )
        val stateUrl = currentStateUrl.takeIf { it.isNotBlank() } ?: mediaStateUrl

        val mediaLargeUrl = YouTubeResolver.largeImageUrl(
            mediaUrl,
            richMediaInfo?.albumUrl,
            richMediaInfo?.playlistUrl,
        )
        val resolvedLargeUrl = currentLargeUrl.takeIf { it.isNotBlank() } ?: mediaLargeUrl
        // When the channel avatar is displayed as the small image, its click target must be
        // the channel page itself. smallImageChannelUrl can hold the avatar image URL when
        // no artist/channel page was resolved, so prefer the explicit channel fields.
        val showChannelIcon = manualPref(Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON, false) && !Prefs[Prefs.RPC_HIDE_COVER_ART, false]
        val mediaSmallUrl = if (showChannelIcon) {
            richMediaInfo?.channelUrl?.takeIf { it.isNotBlank() }
                ?: mediaStateUrl?.takeIf { it.isNotBlank() }
                ?: richMediaInfo?.smallImageChannelUrl
                ?: MediaServiceResolver.appDownloadUrl(richMediaInfo?.packageName)
        } else {
            richMediaInfo?.smallImageChannelUrl
                ?: MediaServiceResolver.appDownloadUrl(richMediaInfo?.packageName)
        }
        val smallUrl = currentSmallUrl.takeIf { it.isNotBlank() } ?: mediaSmallUrl
        val finalLargeUrl = resolvedLargeUrl ?: smallUrl

        if (currentLargeImageStr.isNotBlank()) {
            finalLargeImage = currentLargeImageStr.toRpcImage()
        }
        if (currentSmallImageStr.isNotBlank()) {
            finalSmallImage = currentSmallImageStr.toRpcImage()
        }

        val useButtons = manualPref(Prefs.MANUAL_RPC_USE_BUTTONS, false)
        val button1Text = manualPref(Prefs.MANUAL_RPC_BUTTON1_TEXT, "")
        val button1Url = manualPref(Prefs.MANUAL_RPC_BUTTON1_URL, "")
        val button2Text = manualPref(Prefs.MANUAL_RPC_BUTTON2_TEXT, "")
        val button2Url = manualPref(Prefs.MANUAL_RPC_BUTTON2_URL, "")
        val useCustomAppId = manualPref(Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID, false)
        val customAppId = manualPref(Prefs.MANUAL_RPC_APPLICATION_ID, "")

        val presenceKey = listOf(
            finalName?.replace(Regex("\\b\\d+%\\b"), "{{battery}}"),
            finalDetails?.replace(Regex("\\b\\d+%\\b"), "{{battery}}"),
            finalState?.replace(Regex("\\b\\d+%\\b"), "{{battery}}"),
            currentLargeTextStr.takeIf { it.isNotEmpty() } ?: finalLargeText?.replace(Regex("\\b\\d+%\\b"), "{{battery}}"),
            currentSmallTextStr.takeIf { it.isNotEmpty() } ?: finalSmallText?.replace(Regex("\\b\\d+%\\b"), "{{battery}}"),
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
            currentPlatform,
            currentDetailsUrl,
            currentStateUrl,
            currentLargeUrl,
            currentSmallUrl,
            // Lyrics can change without any media metadata change.
            currentLyricLine,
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
            // Platform is another Custom-RPC-style field that was saved but ignored.
            platform = currentPlatform.takeIf { it.isNotBlank() },
            details = presenceDetails,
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
            mediaUrl = runCatching {
                rawMediaMetadata?.let {
                    metadataResolver.getMediaUrl(it, richMediaInfo?.packageName)
                }
            }.getOrNull(),
            partyCurrentSize = currentPartyCurrentSize.toIntOrNull(),
            partyMaxSize = currentPartyMaxSize.toIntOrNull(),
        )

        // Resolve both button URLs before setting, so setButtons() can add them
        // atomically without a window where only one button exists.
        var b1Label: String? = null
        var b1Url: String? = null
        var b2Label: String? = null
        var b2Url: String? = null

        if (useButtons) {
            if (button1Text.isNotEmpty() && button1Url.isNotEmpty()) {
                b1Label = button1Text
                b1Url = button1Url
            }
            if (button2Text.isNotEmpty() && button2Url.isNotEmpty()) {
                b2Label = button2Text
                b2Url = button2Url
            }
        } else {
            val buttonMediaUrl = runCatching {
                rawMediaMetadata?.let {
                    metadataResolver.getMediaUrl(it, richMediaInfo?.packageName)
                }
            }.getOrNull() ?: MediaServiceResolver.mediaSearchUrl(
                effectivePackageName,
                finalName.takeIf { !it.isNullOrBlank() } ?: finalDetails,
            ) ?: MediaServiceResolver.browserSearchUrl(
                finalName.takeIf { !it.isNullOrBlank() } ?: finalDetails,
            )
            buttonMediaUrl?.takeIf { it.isNotBlank() }?.let { url ->
                b1Label = MediaServiceResolver.mediaLinkLabel(
                    url,
                    effectivePackageName,
                    commonRpc.type,
                )
                b1Url = url
            }
            rawMediaMetadata?.let { metadata ->
                runCatching {
                    metadataResolver.getArtistUrl(metadata, richMediaInfo?.packageName)?.let { url ->
                        b2Label = MediaServiceResolver.artistButtonLabel(effectivePackageName)
                        b2Url = url
                    }
                }
            }
        }

        kizzyRPC?.setButtons(b1Label, b1Url, b2Label, b2Url)

        if (useCustomAppId && customAppId.isNotBlank()) {
            kizzyRPC?.setApplicationId(customAppId)
        }
        if (currentStreamUrl.isNotBlank()) {
            kizzyRPC?.setStreamUrl(currentStreamUrl)
        }

        if (b1Label == null && b2Label == null) {
            kizzyRPC?.setButtons(
                Prefs[Prefs.RPC_DEFAULT_BUTTON1_LABEL, ""].takeIf { it.isNotBlank() },
                Prefs[Prefs.RPC_DEFAULT_BUTTON1_URL, ""].takeIf { it.isNotBlank() },
                Prefs[Prefs.RPC_DEFAULT_BUTTON2_LABEL, ""].takeIf { it.isNotBlank() },
                Prefs[Prefs.RPC_DEFAULT_BUTTON2_URL, ""].takeIf { it.isNotBlank() },
            )
        }

        val resolvedStatus = currentStatus.takeIf { it.isNotEmpty() }
        kizzyRPC?.updateRPC(
            commonRpc = commonRpc,
            enableTimestamps = manualPref(Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true),
            status = resolvedStatus,
            forceRefresh = forceRefresh || hasMeaningfulChange,
            priority = 1,
        )
        lastSentPresenceKey = presenceKey
        lastHadPresence = true
        // Remember the battery level and lyric line included in this presence send so
        // that subsequent {{battery}} / {{lyrics}} template updates within a short
        // interval are debounced by the presence key comparison above.
        lastBatteryLevelForPresence = currentBatteryLevel()
        lastLyricLineForPresence = LiveLyricsHolder.state.value.lyricLine

        val rpcConfig = RpcConfig(
            name = finalName.orEmpty(),
            details = presenceDetails.orEmpty(),
            state = finalState.orEmpty(),
            type = commonRpc.type.toString(),
            timestampsStart = finalTimestamps?.inWholeMilliseconds?.toString().orEmpty(),
            timestampsStop = finalEndOffset?.inWholeMilliseconds?.toString().orEmpty(),
            // Record the values actually sent, including custom text overrides.
            largeText = commonRpc.largeText.orEmpty(),
            smallText = commonRpc.smallText.orEmpty(),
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
            url = currentStreamUrl,
            partyCurrentSize = currentPartyCurrentSize,
            partyMaxSize = currentPartyMaxSize,
        )
        LastPresence.rememberExperimental(rpcConfig)
        rpcManager.setCurrentPresenceConfig(rpcConfig, currentInstanceId)

        val notifTitle = finalName.takeIf { !it.isNullOrEmpty() } ?: getString(R.string.app_name_full)
        val notifText = if (totalDuration > Duration.ZERO) {
            val currentStr = formatDuration(positionDuration)
            val totalStr = formatDuration(totalDuration)
            val label = listOfNotNull(presenceDetails, finalState).joinToString(" · ")
            if (label.isEmpty()) "$currentStr / $totalStr" else "$label ($currentStr / $totalStr)"
        } else {
            listOfNotNull(finalDetails, finalState).joinToString(" · ")
                .ifEmpty { getString(R.string.idling_notification) }
        }

        postNotificationIfNeeded(
            title = notifTitle,
            contentText = notifText,
            largeImage = finalLargeImage,
            progressMax = totalDuration,
            progress = positionDuration,
            force = hasMeaningfulChange,
        )
    }

    private suspend fun resolveChannelAvatar(richMediaInfo: RichMediaMetadata): RpcImage.ExternalImage? {
        // YouTube-specific resolvers only work on YouTube URLs. For other providers
        // (e.g. streetvoice.com/zumi) we would download a large page and never find a
        // yt3 avatar, so skip entirely and let the caller fall back to smallImage.
        val channelUrl = richMediaInfo.channelUrl?.trim()?.takeIf {
            it.isNotEmpty() && YouTubeResolver.isYoutubeFamilyUrl(it)
        }
        val videoId = richMediaInfo.mediaUrl?.trim()?.let { url ->
            YouTubeResolver.extractVideoId(url)?.trim()?.takeIf(YouTubeResolver::isValidVideoId)
        }
        // If neither source is a resolvable YouTube URL, there is nothing to look up.
        if (channelUrl == null && videoId == null) return null

        // Cache key identifies the avatar source. An unchanged song/channel resolves once;
        // positive results live 10 min, misses 30 s so transient failures can recover.
        val key = listOf(channelUrl, videoId).joinToString("|")
        val now = System.currentTimeMillis()
        channelAvatarCache[key]?.let { cached ->
            val ttl = if (cached.url == null) channelAvatarNegativeTtlMs else channelAvatarCacheTtlMs
            if (now - cached.timestamp <= ttl) {
                return cached.url?.takeIf { it.isNotEmpty() }?.let { RpcImage.ExternalImage(it) }
            }
            channelAvatarCache.remove(key, cached)
        }

        val resolved = resolveChannelAvatarUncached(channelUrl, videoId)
        channelAvatarCache[key] = CachedChannelAvatar(resolved, System.currentTimeMillis())
        return resolved?.let { RpcImage.ExternalImage(it) }
    }

    private suspend fun resolveChannelAvatarUncached(
        channelUrl: String?,
        videoId: String?,
    ): String? {
        val byChannel = channelUrl?.let { url ->
            withContext(Dispatchers.IO) {
                YouTubeResolver.lookupChannelAvatarByChannelUrl(url)
            }
        }?.trim()?.takeIf { it.isNotEmpty() }
        if (byChannel != null) return byChannel

        if (videoId == null) return null
        return withContext(Dispatchers.IO) {
            YouTubeResolver.lookupChannelAvatar(videoId)
        }?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun activeSessionsListener(
        mediaSessions: List<MediaController>?,
        isEvent: Boolean = true,
    ) {
        val mediaEnabled = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc)
        val appsEnabled = manualPref(Prefs.MANUAL_RPC_USE_APPS_RPC, useAppsRpc)
        useMediaRpc = mediaEnabled
        useAppsRpc = appsEnabled

        if (!mediaEnabled) {
            if (appsEnabled && !isMediaSessionActive) {
                startAppDetectionCoroutine()
            } else if (!appsEnabled) {
                launchPresenceUpdate {
                    updatePresenceLocked(appInfo = null, richMediaInfo = null, rawMediaMetadata = null, forceRefresh = true)
                }
            }
            return
        }
        logger.d(TAG, "Active media sessions changed (isEvent=$isEvent)")

        // Release the old controller; the controller matching the actually-playing package
        // is selected inside launchPresenceUpdate below so a package switch updates the
        // presence instead of staying pinned to the first session that happened to be
        // registered (both apps can be active=true at once).
        currentMediaController?.unregisterCallback(mediaControllerCallback)
        currentMediaController = null

        launchPresenceUpdate {
            val richMediaData = fetchPlayingMediaWithRetry()
            // Select the controller for the app that's actually playing, not just the
            // first enabled session. When the user switches media apps, getCurrentPlayingMediaAll
            // reports the new package while currentMediaController still points at the old one.
            val playingPackage = richMediaData.packageName
            if (playingPackage.isNotBlank() &&
                currentMediaController?.packageName != playingPackage) {
                selectMediaController(playingPackage)
            }
            if (richMediaData.appName != null && useMediaRpc) {
                updatePresenceLocked(
                    richMediaInfo = richMediaData,
                    rawMediaMetadata = currentMediaController?.metadata,
                    forceRefresh = true,
                )
            } else if (useAppsRpc) {
                startAppDetectionCoroutine()
            }
        }
    }

    /**
     * Binds [currentMediaController] to the enabled media session for [targetPackage].
     * Falls back to the first enabled session when the target is no longer active, so a
     * package switch (e.g. Morphe YouTube -> stock YouTube) actually changes the presence.
     */
    private fun selectMediaController(
        targetPackage: String?,
        sessions: List<MediaController>? = null,
    ) {
        val available = sessions ?: try {
            mediaSessionManager.getActiveSessions(
                ComponentName(this@ManualRpcService, NotificationListener::class.java),
            )
        } catch (_: SecurityException) {
            emptyList()
        }
        if (!available.isNullOrEmpty()) {
            currentMediaController = available.firstOrNull {
                (targetPackage == null || it.packageName == targetPackage) &&
                    (enabledExperimentalApps.contains(it.packageName) || Prefs.isMediaAppEnabled(it.packageName))
            }
        } else {
            currentMediaController = null
        }
        currentMediaController?.registerCallback(mediaControllerCallback)
        isMediaSessionActive = currentMediaController != null
    }

    private inner class MediaControllerCallback : MediaController.Callback() {
        private fun handleMediaUpdate() {
            if (!manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc)) return

            launchPresenceUpdate {
                delay(METADATA_CALLBACK_DEBOUNCE)
                // MediaSessionManager.getActiveSessions() can throw TransactionTooLargeException
                // when many sessions are active or during rapid song changes. Swallow the
                // failure so a transient binder error doesn't freeze the presence on the
                // previous song — the next media event or periodic refresh retries.
                val richMediaData = runCatching {
                    withContext(Dispatchers.IO) { getCurrentPlayingMediaAll.invoke() }
                }.getOrNull() ?: return@launchPresenceUpdate
                // When the media app changes, getCurrentPlayingMediaAll reports the new app
                // while currentMediaController still points at the previous session, so the
                // resolved metadata stays stale. Re-select the controller that matches the
                // actual playing package before reading its metadata.
                val playingPackage = richMediaData.packageName
                if (playingPackage.isNotBlank() &&
                    currentMediaController?.packageName != playingPackage) {
                    selectMediaController(playingPackage)
                }
                if (richMediaData.appName != null && manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc)) {
                    // Use the already-registered controller's metadata instead of a second
                    // getActiveSessions() query. A separate query can return null metadata
                    // between media-session updates even when richMediaData (built from the
                    // same session via GetCurrentPlayingMediaAll) is valid, which caused
                    // {{media_title}} to intermittently resolve and then get stripped —
                    // making the presence loop between "{{media_title}}{{battery}}" and
                    // just "{{battery}}". Consistent with activeSessionsListener() which
                    // uses currentMediaController?.metadata.
                    updatePresenceLocked(
                        richMediaInfo = richMediaData,
                        rawMediaMetadata = currentMediaController?.metadata,
                        forceRefresh = true,
                    )
                } else if (manualPref(Prefs.MANUAL_RPC_USE_APPS_RPC, useAppsRpc)) {
                    startAppDetectionCoroutine()
                } else {
                    updatePresenceLocked(appInfo = null, richMediaInfo = null, rawMediaMetadata = null, forceRefresh = true)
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
                if (manualPref(Prefs.MANUAL_RPC_USE_APPS_RPC, useAppsRpc)) {
                    startAppDetectionCoroutine()
                } else {
                    updatePresenceLocked(appInfo = null, richMediaInfo = null, rawMediaMetadata = null, forceRefresh = true)
                }
            }
        }
    }

    private fun resolveTimestamps(contextTimestamps: Duration?): Duration? {
        if (!manualPref(Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true)) return null
        val sanitizedContext = contextTimestamps?.coerceAtLeast(Duration.ZERO)
        return when (manualPref(Prefs.MANUAL_RPC_TIMESTAMP_MODE, "default")) {
            "current" -> sanitizedContext
            "custom" -> {
                manualPref(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START, "")
                    .toLongOrNull()
                    ?.milliseconds
                    ?.coerceAtLeast(Duration.ZERO)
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

    private fun resolveTemplateValue(result: String?, fallback: String?): String? =
        result.resolvedPresenceTextOr(fallback)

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
        stopAppDetectionCoroutine()
        presenceUpdateJob?.cancel()
        presenceUpdateJob = null
        serviceScope.cancel()

        val rpc = kizzyRPC
        kizzyRPC = null
        if (rpc != null) {
            CoroutineScope(Dispatchers.IO).launch {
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
        val manualStillEnabled = RpcManager.RpcType.ManualRpc in rpcManager.activeRpc.value
        if (!explicitStop && manualStillEnabled) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        }
        manualCloneInstanceIds.forEach { CloneNotificationHelper.cancel(notificationManager, it) }
        manualCloneInstanceIds.clear()
        channelAvatarCache.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun isMediaRpcRunning(): Boolean = false
    override suspend fun pauseMediaRpcForPause() {}
    override suspend fun resumeMediaRpcAfterPause() {}
    override fun isManualRpcRunning(): Boolean = kizzyRPC?.isRpcRunning() == true

    override suspend fun pauseManualRpcForMedia() {
        stopPeriodicRefresh()
        stopAppDetectionCoroutine()
        try {
            kizzyRPC?.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        try {
            notificationManager.cancel(Constants.NOTIFICATION_ID_MANUAL_RPC)
        } catch (_: Exception) {
        }
    }

    override suspend fun resumeManualRpcAfterMedia() {
        startPeriodicRefresh()
        if (useAppsRpc) {
            startAppDetectionCoroutine()
        }
        try {
            kizzyRPC?.build(forceRefresh = true, priority = 1)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    override fun getActiveClonedInstanceIds(): Set<String> = manualCloneInstanceIds.toSet()

    override suspend fun pauseClonedRpcForMedia(instanceId: String) {
        try {
            multiRpc.customSession(instanceId)?.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    override suspend fun resumeClonedRpcAfterMedia(instanceId: String) {
        try {
            multiRpc.customSession(instanceId)?.build(forceRefresh = true, priority = 1)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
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