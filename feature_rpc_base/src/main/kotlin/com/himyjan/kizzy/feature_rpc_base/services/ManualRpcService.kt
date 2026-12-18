package com.himyjan.kizzy.feature_rpc_base.services

import android.app.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.Process
import com.himyjan.kizzy.data.get_current_data.app.GetCurrentlyRunningApp
import com.himyjan.kizzy.data.get_current_data.media.GetCurrentPlayingMediaAll
import com.himyjan.kizzy.data.get_current_data.media.MetadataResolver
import com.himyjan.kizzy.data.get_current_data.media.RichMediaMetadata
import com.himyjan.kizzy.data.rpc.*
import com.himyjan.kizzy.data.rpc.DynamicActivityDetectionEngine
import com.himyjan.kizzy.data.utils.toRpcImage
import com.himyjan.kizzy.data.utils.toUrlString
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.model.rpc.ActivityParty
import com.himyjan.kizzy.domain.model.rpc.ActivitySecrets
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
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.util.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TAG = "ManualRPC"
private val MIN_RPC_INTERVAL: Duration = 500.milliseconds
private val MAX_RPC_IDLE_INTERVAL: Duration = 14_500.milliseconds
private val NOTIFICATION_MIN_INTERVAL: Duration = 1.seconds
private val MEDIA_RETRY_BASE_DELAY: Duration = 500.milliseconds
private const val MAX_MEDIA_RETRY_ATTEMPTS = 4
private val METADATA_CALLBACK_DEBOUNCE: Duration = 200.milliseconds

/**
 * Foreground service driving Manual RPC presence from active media sessions,
 * detected foreground apps, and template configurations across built-in and cloned instances.
 */
@Suppress("DEPRECATION")
private object ManualRpcSlot { const val ID = "3" }
@AndroidEntryPoint
class ManualRpcService : Service(), RpcTargetHost {

    @Inject
    lateinit var json: Json

    @Inject
    lateinit var multiRpc: MultiRpcManager

    @Inject
    lateinit var getCurrentPlayingMediaAll: GetCurrentPlayingMediaAll

    @Inject
    lateinit var metadataResolver: MetadataResolver

    @Inject
    lateinit var getCurrentlyRunningApp: GetCurrentlyRunningApp

    @Inject
    lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine

    @Inject
    lateinit var logger: Logger

    @Inject
    lateinit var notificationManager: NotificationManager

    @Inject
    lateinit var notificationBuilder: Notification.Builder

    @Inject
    lateinit var rpcManager: RpcManager

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    private val presenceMutex = Mutex()

    private var kizzyRPC: KizzyRPC? = null
    private var lastNotificationUpdateMs: Long = 0L
    private var lastNotificationSignature: String? = null
    private var currentInstanceId: String = RPC_INSTANCE_MANUAL
    private val manualCloneInstanceIds = mutableSetOf<String>()
    private var explicitStop = false

    private lateinit var mediaSessionManager: MediaSessionManager

    private val activeSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { sessions ->
            activeSessionsListener(sessions)
        }

    private data class TrackIdentity(val title: String?, val artist: String?, val durationMs: Long)

    private var currentMediaController: MediaController? = null
    private val mediaControllersByToken = mutableMapOf<String, MediaController>()
    private val mediaControllerCallbacks = mutableMapOf<String, MediaController.Callback>()
    private val lastTrackIdentityByPkg = mutableMapOf<String, TrackIdentity>()
    private val lastFinalNameByKey = mutableMapOf<String, String>()

    private data class InstancePresenceState(
        var lastSentPresenceKey: List<String?>? = null,
        var lastSentKeyWithoutOffsets: List<String?>? = null,
        var lastSentTimestamps: Duration? = null,
        var lastSentEndOffset: Duration? = null,
        var lastHadPresence: Boolean = false,
        var lastResolvedSmallImage: RpcImage? = null,
        var lastResolvedSmallTrackKey: String? = null,
    ) {
        fun reset() {
            lastSentPresenceKey = null
            lastSentKeyWithoutOffsets = null
            lastSentTimestamps = null
            lastSentEndOffset = null
            lastHadPresence = false
            lastResolvedSmallImage = null
            lastResolvedSmallTrackKey = null
        }
    }

    private val instancePresenceStates = mutableMapOf<String, InstancePresenceState>()
    private fun presenceState(instanceId: String = currentInstanceId): InstancePresenceState {
        val key = instanceId.ifBlank { RPC_INSTANCE_MANUAL }
        return instancePresenceStates.getOrPut(key) { InstancePresenceState() }
    }

    private var isMediaSessionActive = false
    private var lastSentPresenceKey: List<String?>?
        get() = presenceState().lastSentPresenceKey
        set(value) { presenceState().lastSentPresenceKey = value }
    private var lastSentKeyWithoutOffsets: List<String?>?
        get() = presenceState().lastSentKeyWithoutOffsets
        set(value) { presenceState().lastSentKeyWithoutOffsets = value }
    private var lastSentTimestamps: Duration?
        get() = presenceState().lastSentTimestamps
        set(value) { presenceState().lastSentTimestamps = value }
    private var lastSentEndOffset: Duration?
        get() = presenceState().lastSentEndOffset
        set(value) { presenceState().lastSentEndOffset = value }
    private val lastNonBlankTitleByPkg = mutableMapOf<String, String>()
    private var lastHadPresence: Boolean
        get() = presenceState().lastHadPresence
        set(value) { presenceState().lastHadPresence = value }
    private var currentMediaProgressSec: Int = 0
    private var currentMediaDurationSec: Int = 0
    private var currentMediaPositionMs: Long = 0L
    private var isPaused: Boolean = false

    private val soundCloudUrlCache = mutableMapOf<String, String?>()

    private val rpcPacer = RpcPacer(
        minIntervalMs = MIN_RPC_INTERVAL.inWholeMilliseconds,
        maxIdleIntervalMs = MAX_RPC_IDLE_INTERVAL.inWholeMilliseconds,
        debugTag = "ManualRpc",
    )


    private var periodicRefreshJob: Job? = null
    private var presenceUpdateJob: Job? = null

    private var useMediaRpc = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, true)
    private var enabledExperimentalApps: List<String> = readEnabledExperimentalApps()
    private var usageAccessWarned = false

    /** Reads a Manual RPC pref scoped to the current instance (built-in or a clone). */
    private fun isOtherMediaRpcActive(): Boolean =
        PauseRpcHostRegistry.current()?.isMediaRpcRunning() == true

    private fun manualPref(key: String, default: String): String =
        Prefs[Prefs.scopedKey(key, currentInstanceId), default]

    private fun manualPref(key: String, default: Boolean): Boolean =
        Prefs[Prefs.scopedKey(key, currentInstanceId), default]

    private fun readEnabledExperimentalApps(): List<String> = try {
        val raw = Prefs[Prefs.ENABLED_EXPERIMENTAL_APPS, "[]"]
        if (raw.isBlank()) emptyList() else json.decodeFromString(raw)
    } catch (_: Exception) {
        emptyList()
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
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
        useMediaRpc = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, true)
        enabledExperimentalApps = apps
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
                        if (richMediaData.appName != null && !isOtherMediaRpcActive()) {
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

        val restartLabel = getString(R.string.restart)
        val stopLabel = getString(R.string.exit)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_manual_rpc),
                    restartLabel,
                    restartPendingIntent,
                ).build()
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_manual_rpc),
                    stopLabel,
                    stopPendingIntent,
                ).build()
            )
        } else {
            @Suppress("DEPRECATION")
            builder.addAction(R.drawable.ic_manual_rpc, restartLabel, restartPendingIntent)
            @Suppress("DEPRECATION")
            builder.addAction(R.drawable.ic_manual_rpc, stopLabel, stopPendingIntent)
        }
        return builder.build()
    }

    private suspend fun postNotificationIfNeeded(
        title: String,
        contentText: String,
        largeImage: RpcImage? = null,
        progressMax: Duration = Duration.ZERO,
        progress: Duration = Duration.ZERO,
        force: Boolean = false,
    ) {
        val signature =
            "$title|$contentText|${largeImage?.toUrlString()}|${progressMax.inWholeSeconds}|${progress.inWholeSeconds}"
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
        var richMediaData = withContext(Dispatchers.IO) {
            getCurrentPlayingMediaAll.invoke()
        }
        var attempt = 1
        while (richMediaData.appName == null && attempt < MAX_MEDIA_RETRY_ATTEMPTS) {
            logger.d(
                TAG,
                "fetchPlayingMediaWithRetry attempt $attempt: appName=${richMediaData.appName}, title=${richMediaData.title}, pkg=${richMediaData.packageName}",
            )
            delay(MEDIA_RETRY_BASE_DELAY * attempt)
            richMediaData = withContext(Dispatchers.IO) {
                getCurrentPlayingMediaAll.invoke()
            }
            attempt++
        }
        return richMediaData
    }

    override fun onCreate() {
        super.onCreate()
        AppUtils.registerRpcService(this)
        PauseRpcHostRegistry.register(this)
        // Rebind the cached session whenever MultiRpcManager creates a fresh transport
        // (e.g. after switching from OAuth2/Gateway to local Discord IPC). Otherwise the
        // service keeps sending presence to a socket that was closed during the switch.
        serviceScope.launch {
            multiRpc.sessionGeneration.collect { generation ->
                if (generation == 0) return@collect
                rebindSession()
            }
        }
    }

    private fun rebindSession() {
        val instanceId = currentInstanceId
        val rebound = if (instanceId != RPC_INSTANCE_MANUAL) {
            multiRpc.existingCustomSession(instanceId)
        } else {
            multiRpc.sessionWithoutBuiltIn(ManualRpcSlot.ID)
        } ?: return
        if (rebound !== kizzyRPC) {
            kizzyRPC = rebound
            // Reset cached presence state on transport rebind so identical presence re-applies cleanly.
            presenceState(instanceId).reset()
            logger.d(TAG, "Rebound Manual RPC to new transport session")
        }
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
            multiRpc.session(ManualRpcSlot.ID)
        }

        if (action == Constants.ACTION_REMOVE_INSTANCE) {
            val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
            if (!instanceId.isNullOrBlank()) {
                instancePresenceStates.remove(instanceId)
                multiRpc.removeInstance(ManualRpcSlot.ID, instanceId)
                manualCloneInstanceIds.remove(instanceId)
                CloneNotificationHelper.cancel(notificationManager, instanceId)
                rpcManager.removePresenceConfig(instanceId)
            }
            if (multiRpc.instanceCount(ManualRpcSlot.ID) == 0) {
                stopPeriodicRefresh()
                rpcManager.removePresenceConfig(currentInstanceId)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            return START_STICKY
        }

        if (action == Constants.ACTION_STOP_SERVICE) {
            explicitStop = true
            stopPeriodicRefresh()
            presenceUpdateJob?.cancel()
            WorkManagerHelper.cancelRpcRecovery(this)
            notificationManager.cancel(Constants.NOTIFICATION_ID_MANUAL_RPC)
            rpcManager.removePresenceConfig(RPC_INSTANCE_MANUAL)
            manualCloneInstanceIds.forEach { id ->
                CloneNotificationHelper.cancel(notificationManager, id)
                rpcManager.removePresenceConfig(id)
            }
            manualCloneInstanceIds.clear()
            instancePresenceStates.clear()
            rpcManager.stopAllInstancesOfType(RpcManager.RpcType.ManualRpc)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        rpcPacer.reset()
        if (action == Constants.ACTION_RESTART_SERVICE) {
            lastSentPresenceKey = null
            lastSentTimestamps = null
            lastSentEndOffset = null
            lastSentKeyWithoutOffsets = null
            lastHadPresence = false
            kizzyRPC = if (currentInstanceId != RPC_INSTANCE_MANUAL) {
                multiRpc.customSession(currentInstanceId)
            } else {
                multiRpc.session(ManualRpcSlot.ID)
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
                multiRpc.addInstance(ManualRpcSlot.ID, instanceId, oauthIndex)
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
            if (useMediaRpc && !isOtherMediaRpcActive() && initialMediaSessions.isNotEmpty()) {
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
                if (useMediaRpc && !isOtherMediaRpcActive()) {
                    val directMedia = fetchPlayingMediaWithRetry()
                    if (directMedia.appName != null) {
                        logger.d(TAG, "Direct media detection found: ${directMedia.title} (${directMedia.packageName})")
                        presenceMutex.withLock {
                            updatePresenceLocked(
                                richMediaInfo = directMedia,
                                rawMediaMetadata = null,
                                forceRefresh = false,
                            )
                        }
                        foundMedia = true
                    }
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


    private fun presenceKeyWithoutOffsets(
        finalName: String?,
        finalDetails: String?,
        finalState: String?,
        resolvedLargeText: String?,
        resolvedSmallText: String?,
        finalLargeImage: RpcImage?,
        finalSmallImage: RpcImage?,
        finalSmallImageChannelUrl: String?,
        effectivePackageName: String?,
        playbackState: Int?,
        currentActivityType: String,
        currentStatus: String,
        currentLargeImageStr: String,
        currentSmallImageStr: String,
        currentStreamUrl: String,
        currentPartyCurrentSize: String,
        currentPartyMaxSize: String,
        useButtons: Boolean,
        button1Text: String,
        button1Url: String,
        button2Text: String,
        button2Url: String,
        useCustomAppId: Boolean,
        customAppId: String
    ): List<String?> = listOf(
        finalName,
        finalDetails,
        finalState,
        resolvedLargeText,
        resolvedSmallText,
        finalLargeImage?.toUrlString() ?: finalLargeImage?.toString(),
        finalSmallImage?.toUrlString() ?: finalSmallImage?.toString(),
        finalSmallImageChannelUrl,
        effectivePackageName,
        playbackState?.toString(),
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
        customAppId
    )

    private fun areOffsetsWithinJitter(a: Duration?, b: Duration?, toleranceMs: Long): Boolean {
        if (a == null && b == null) return true
        if (a == null || b == null) return false
        return kotlin.math.abs((a - b).inWholeMilliseconds) <= toleranceMs
    }

    private fun buildPresenceKey(
        finalName: String?,
        finalDetails: String?,
        finalState: String?,
        resolvedLargeText: String?,
        resolvedSmallText: String?,
        finalLargeImage: RpcImage?,
        finalSmallImage: RpcImage?,
        finalSmallImageChannelUrl: String?,
        finalTimestamps: Duration?,
        finalEndOffset: Duration?,
        effectivePackageName: String?,
        playbackState: Int?,
        currentActivityType: String,
        currentStatus: String,
        currentLargeImageStr: String,
        currentSmallImageStr: String,
        currentStreamUrl: String,
        currentPartyCurrentSize: String,
        currentPartyMaxSize: String,
        useButtons: Boolean,
        button1Text: String,
        button1Url: String,
        button2Text: String,
        button2Url: String,
        useCustomAppId: Boolean,
        customAppId: String
    ): List<String?> = listOf(
        finalName,
        finalDetails,
        finalState,
        resolvedLargeText,
        resolvedSmallText,
        finalLargeImage?.toUrlString() ?: finalLargeImage?.toString(),
        finalSmallImage?.toUrlString() ?: finalSmallImage?.toString(),
        finalSmallImageChannelUrl,
        finalTimestamps?.inWholeMilliseconds?.toString(),
        finalEndOffset?.inWholeMilliseconds?.toString(),
        effectivePackageName,
        playbackState?.toString(),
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
        customAppId
    )

    private data class MediaPresenceFields(
        val effectivePackageName: String?,
        val totalDuration: Duration,
        val positionDuration: Duration,
        val isPaused: Boolean,
        val finalName: String?,
        val finalDetails: String?,
        val finalState: String?,
        val finalLargeImage: RpcImage?,
        val finalSmallImage: RpcImage?,
        val finalSmallImageChannelUrl: String?,
        val finalLargeText: String?,
        val finalSmallText: String?,
        val finalTimestamps: Duration?,
        val finalEndOffset: Duration?
    )

    private suspend fun resolveMediaPresenceFields(
        richMediaInfo: RichMediaMetadata,
        rawMediaMetadata: MediaMetadata?,
        processor: TemplateProcessor,
        currentTemplateName: String,
        currentTemplateDetails: String,
        currentTemplateState: String
    ): MediaPresenceFields {
        val effectivePackageName = richMediaInfo.packageName;
        val totalDuration = richMediaInfo.duration.milliseconds.coerceAtLeast(Duration.ZERO);
        val positionDuration = richMediaInfo.position.milliseconds.coerceAtLeast(Duration.ZERO)
            .let { pos -> if (totalDuration > Duration.ZERO) pos.coerceAtMost(totalDuration) else pos };
        val isPaused =
            richMediaInfo.playbackState != PlaybackState.STATE_PLAYING && richMediaInfo.playbackState != PlaybackState.STATE_BUFFERING && richMediaInfo.playbackState != PlaybackState.STATE_CONNECTING

        val showSongAsTitle = manualPref(Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE, false)
        val titleSource = manualPref(Prefs.MANUAL_RPC_TITLE_SOURCE, "title")
        val mediaPkg = richMediaInfo.packageName.orEmpty()
        val rawTitle = richMediaInfo.title?.takeIf { it.isNotBlank() }
        val artistVal = richMediaInfo.artist?.takeIf { it.isNotBlank() }
        val durationMs = richMediaInfo.duration.coerceAtLeast(0L)
        if (mediaPkg.isNotEmpty()) {
            val prev = lastTrackIdentityByPkg[mediaPkg]
            val trackChanged = prev != null && ((rawTitle != null && prev.title != null && rawTitle != prev.title) || (artistVal != null && prev.artist != null && artistVal != prev.artist && rawTitle == null))
            if (trackChanged) lastNonBlankTitleByPkg.remove(mediaPkg)
            lastTrackIdentityByPkg[mediaPkg] = TrackIdentity(title = rawTitle ?: prev?.title, artist = artistVal ?: prev?.artist, durationMs = if (durationMs > 0L) durationMs else (prev?.durationMs ?: 0L))
        }
        val stableTitle = rawTitle?.also {
            if (mediaPkg.isNotEmpty()) lastNonBlankTitleByPkg[mediaPkg] = it
        } ?: lastNonBlankTitleByPkg[mediaPkg]
        val songTitleFallback = if (titleSource == "artist") richMediaInfo.artist else stableTitle
        val appNameLabel = richMediaInfo.appName?.takeIf { it.isNotBlank() } ?: richMediaInfo.packageName
        val activityLabel = ActivityTypeResolver.activityTypeLabel(ActivityTypeResolver.resolve(packageName = richMediaInfo.packageName, fallback = ActivityTypeResolver.PLAYING))
        val nameFallback = if (showSongAsTitle) songTitleFallback else "$activityLabel $appNameLabel"

        fun String.resolveMediaTokens(): String = this
            .replace(TemplateKeys.MEDIA_TITLE, songTitleFallback.orEmpty())
            .replace(TemplateKeys.MEDIA_ARTIST, richMediaInfo.artist.orEmpty())
            .replace(TemplateKeys.MEDIA_ALBUM, richMediaInfo.album.orEmpty())

        val rawFinalName = resolveTemplateValue(processor.process(currentTemplateName.resolveMediaTokens()), nameFallback)
        val nameCacheKey = if (mediaPkg.isNotEmpty()) "$mediaPkg|$currentTemplateName" else null
        val prevIdentity = if (mediaPkg.isNotEmpty()) lastTrackIdentityByPkg[mediaPkg] else null
        val sameTrack = prevIdentity != null && (rawTitle == null || rawTitle == prevIdentity.title) && (artistVal == null || artistVal == prevIdentity.artist)
        val stabilizedName = if (nameCacheKey != null && sameTrack && !rawFinalName.isNullOrBlank()) lastFinalNameByKey[nameCacheKey] ?: rawFinalName else rawFinalName
        if (nameCacheKey != null && !stabilizedName.isNullOrBlank()) lastFinalNameByKey[nameCacheKey] = stabilizedName
        val (finalName, finalDetails, finalState) = Triple(
            stabilizedName,
            resolveTemplateValue(
                processor.process(currentTemplateDetails.resolveMediaTokens()),
                if (showSongAsTitle) richMediaInfo.appName else richMediaInfo.details,
            ),
            resolveTemplateValue(
                processor.process(currentTemplateState.resolveMediaTokens()),
                if (showSongAsTitle && titleSource == "artist") null else richMediaInfo.state,
            ),
        );
        val hideCoverArt = Prefs[Prefs.RPC_HIDE_COVER_ART, false];
        val showCoverArt = Prefs[Prefs.MANUAL_RPC_SHOW_COVER_ART, true] && !hideCoverArt;
        val showAppIcon = Prefs[Prefs.MANUAL_RPC_SHOW_APP_ICON, false] && !hideCoverArt;
        val showChannelIcon = manualPref(Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON, false) && !hideCoverArt;
        val showPlaybackState = Prefs[Prefs.MANUAL_RPC_SHOW_PLAYBACK_STATE, true];
        val resolvedCoverArt = richMediaInfo.coverArt ?: rawMediaMetadata?.let {
            metadataResolver.getCoverArtUrl(
                it,
                richMediaInfo.packageName
            ) ?: metadataResolver.lookupSoundCloudArtworkUrl(it, richMediaInfo.packageName)
        }?.trim()?.takeIf { it.isNotEmpty() }?.let { RpcImage.ExternalImage(it) };
        val finalLargeImage = when {
            showCoverArt -> resolvedCoverArt ?: richMediaInfo.appIcon
            showAppIcon -> richMediaInfo.appIcon
            else -> null
        }
        val smallTrackKey = "${richMediaInfo.packageName}|${richMediaInfo.title.orEmpty()}|${richMediaInfo.artist.orEmpty()}"
        val pState = presenceState()
        if (pState.lastResolvedSmallTrackKey != smallTrackKey) {
            pState.lastResolvedSmallTrackKey = smallTrackKey
            pState.lastResolvedSmallImage = null
        }
        var finalSmallImageChannelUrl: String? = null
        val finalSmallImage = when {
            showChannelIcon -> {
                val channelAvatar = resolveChannelAvatar(richMediaInfo, rawMediaMetadata)
                    ?: pState.lastResolvedSmallImage
                if (channelAvatar != null) {
                    pState.lastResolvedSmallImage = channelAvatar
                    finalSmallImageChannelUrl = richMediaInfo.channelUrl?.takeIf { isDirectUrl(it) }
                        ?: richMediaInfo.artistUrl?.takeIf { isDirectUrl(it) }
                        ?: pState.lastResolvedSmallImage?.toUrlString()?.takeIf { isDirectUrl(it) }
                }
                channelAvatar
            }
            showPlaybackState -> richMediaInfo.playbackStateIcon
            showAppIcon && finalLargeImage != richMediaInfo.appIcon -> richMediaInfo.appIcon
            else -> null
        }
        val finalLargeText = richMediaInfo.largeText ?: richMediaInfo.playlistName;
        val finalSmallText = when {
            finalSmallImage == richMediaInfo.appIcon -> richMediaInfo.appName
            finalSmallImageChannelUrl != null -> richMediaInfo.state?.takeIf { it.isNotEmpty() }
            else -> null
        }
        val rawStartOffset = (richMediaInfo.startOffset ?: positionDuration).coerceAtLeast(Duration.ZERO)
        val finalTimestamps = if (!isPaused) resolveTimestamps(rawStartOffset) else null
        val finalEndOffset =
            if (!isPaused && finalTimestamps != null && totalDuration > Duration.ZERO) (totalDuration - finalTimestamps).coerceAtLeast(
                Duration.ZERO
            ) else null
        return MediaPresenceFields(
            effectivePackageName,
            totalDuration,
            positionDuration,
            isPaused,
            finalName,
            finalDetails,
            finalState,
            finalLargeImage,
            finalSmallImage,
            finalSmallImageChannelUrl,
            finalLargeText,
            finalSmallText,
            finalTimestamps,
            finalEndOffset
        )
    }

    /**
     * Drops `app-assets/<assetAppId>/...` keys whose owning application ID does not match [activeAppId],
     * preventing Discord from rendering a `[?]` placeholder badge on cross-app asset references.
     */
    private fun sanitizeAppAssetForAppId(image: RpcImage?, activeAppId: String?): RpcImage? {
        val targetAppId = activeAppId?.trim()?.takeIf { it.isNotEmpty() } ?: return image
        val discordImage = image as? RpcImage.DiscordImage ?: return image
        val raw = discordImage.image.trim()
        if (!raw.startsWith("app-assets/", ignoreCase = true)) return image
        val assetAppId = raw.split('/').getOrNull(1)?.trim()
        // Only keep app-assets keys scoped to the active custom application_id.
        return if (assetAppId != null && assetAppId == targetAppId) image else null
    }

    private suspend fun dispatchPresenceUpdate(
        commonRpc: CommonRpc,
        richMediaInfo: RichMediaMetadata?,
        rawMediaMetadata: MediaMetadata?,
        effectivePackageName: String?,
        finalName: String?,
        finalDetails: String?,
        finalTimestamps: Duration?,
        finalEndOffset: Duration?,
        useButtons: Boolean,
        button1Text: String,
        button1Url: String,
        button2Text: String,
        button2Url: String,
        useCustomAppId: Boolean,
        customAppId: String,
        currentActivityType: String,
        currentLargeImageStr: String,
        currentSmallImageStr: String,
        currentPartyCurrentSize: String,
        currentPartyMaxSize: String,
        currentStreamUrl: String,
        currentStatus: String,
        forceRefresh: Boolean,
        hasMeaningfulChange: Boolean,
        presenceKey: List<String?>
    ) {
        kizzyRPC?.clearButtons(); if (useButtons) {
            if (button1Text.isNotEmpty() && button1Url.isNotEmpty()) {
                kizzyRPC?.setButton1(button1Text, button1Url)
            }; if (button2Text.isNotEmpty() && button2Url.isNotEmpty()) {
                kizzyRPC?.setButton2(button2Text, button2Url)
            }
        } else {
            val scPkg = richMediaInfo?.packageName ?: effectivePackageName
            val buttonMediaUrl = commonRpc.mediaUrl?.takeIf { isDirectUrl(it) }
                ?: commonRpc.detailsUrl?.takeIf { isDirectUrl(it) }
                ?: rawMediaMetadata?.let { meta ->
                    metadataResolver.getMediaUrl(meta, richMediaInfo?.packageName)
                        ?: if (MediaServiceResolver.isSoundCloud(scPkg)) {
                        val scKey = "$scPkg|${meta.getString(MediaMetadata.METADATA_KEY_TITLE)}|${meta.getString(MediaMetadata.METADATA_KEY_ARTIST)}|${meta.getLong(MediaMetadata.METADATA_KEY_DURATION)}"
                        if (soundCloudUrlCache.containsKey(scKey)) soundCloudUrlCache[scKey] else metadataResolver.lookupSoundCloudTrackUrlByMetadata(meta).also { soundCloudUrlCache[scKey] = it }
                        } else {
                            null
                        }
                }; buttonMediaUrl?.takeIf { it.isNotBlank() }?.let { url ->
                kizzyRPC?.setButton1(
                    MediaServiceResolver.mediaLinkLabel(
                        url,
                        effectivePackageName,
                        commonRpc.type
                    ), url
                )
            }; rawMediaMetadata?.let { metadata ->
                metadataResolver.getArtistUrl(metadata, richMediaInfo?.packageName)?.let { url ->
                    kizzyRPC?.setButton2(
                        MediaServiceResolver.artistButtonLabel(effectivePackageName),
                        url
                    )
                }
            }
        }; if (useCustomAppId && customAppId.isNotBlank()) {
            kizzyRPC?.setApplicationId(customAppId)
        }; if (currentStreamUrl.isNotBlank()) {
            kizzyRPC?.setStreamUrl(currentStreamUrl)
        };
        val resolvedStatus = currentStatus.takeIf { it.isNotEmpty() }
        // Guard outgoing CommonRpc app-assets against mismatched application_id right before dispatch.
        val dispatchAppId = (if (useCustomAppId && customAppId.isNotBlank()) customAppId.trim() else null)
            ?: commonRpc.applicationId.trim().takeIf { it.isNotEmpty() }
        val safeDispatchLarge = sanitizeAppAssetForAppId(commonRpc.largeImage, dispatchAppId)
        val safeDispatchSmall = sanitizeAppAssetForAppId(commonRpc.smallImage, dispatchAppId)
        val safeCommonRpc = if (safeDispatchLarge != commonRpc.largeImage || safeDispatchSmall != commonRpc.smallImage) {
            commonRpc.copy(
                largeImage = safeDispatchLarge,
                smallImage = safeDispatchSmall,
                smallText = if (safeDispatchSmall != null) commonRpc.smallText else null,
                smallImageChannelUrl = if (safeDispatchSmall != null) commonRpc.smallImageChannelUrl else null
            )
        } else {
            commonRpc
        }
        val sent = kizzyRPC?.updateRPC(
            commonRpc = safeCommonRpc,
            enableTimestamps = Prefs[Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true],
            status = resolvedStatus,
            forceRefresh = forceRefresh || hasMeaningfulChange,
            priority = 1
        ) == true
        if (sent) {
            lastSentPresenceKey = presenceKey
            lastSentKeyWithoutOffsets = presenceKeyWithoutOffsets(
                finalName = finalName,
                finalDetails = finalDetails,
                finalState = commonRpc.state,
                resolvedLargeText = commonRpc.largeText,
                resolvedSmallText = commonRpc.smallText,
                finalLargeImage = commonRpc.largeImage,
                finalSmallImage = commonRpc.smallImage,
                finalSmallImageChannelUrl = commonRpc.smallImageChannelUrl,
                effectivePackageName = effectivePackageName,
                playbackState = richMediaInfo?.playbackState,
                currentActivityType = currentActivityType,
                currentStatus = currentStatus,
                currentLargeImageStr = currentLargeImageStr,
                currentSmallImageStr = currentSmallImageStr,
                currentStreamUrl = currentStreamUrl,
                currentPartyCurrentSize = currentPartyCurrentSize,
                currentPartyMaxSize = currentPartyMaxSize,
                useButtons = useButtons,
                button1Text = button1Text,
                button1Url = button1Url,
                button2Text = button2Text,
                button2Url = button2Url,
                useCustomAppId = useCustomAppId,
                customAppId = customAppId,
            )
            lastSentTimestamps = finalTimestamps
            lastSentEndOffset = finalEndOffset
            lastHadPresence = true
        }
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
                lastSentTimestamps = null
                lastSentEndOffset = null
                lastSentKeyWithoutOffsets = null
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
        val currentTemplateName = manualPref(Prefs.MANUAL_RPC_TEMPLATE_NAME, TemplateKeys.APP_NAME)
        val currentTemplateDetails = manualPref(Prefs.MANUAL_RPC_TEMPLATE_DETAILS, TemplateKeys.MEDIA_TITLE)
        val currentTemplateState = manualPref(Prefs.MANUAL_RPC_TEMPLATE_STATE, TemplateKeys.MEDIA_ARTIST)
        val currentUseMediaRpc = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, true)
        val showAppNameInDetails = manualPref(Prefs.MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS, false)

        if (richMediaInfo != null &&
            manualPref(Prefs.MANUAL_RPC_HIDE_ON_PAUSE, false) &&
            (richMediaInfo.playbackState == PlaybackState.STATE_PAUSED ||
                    richMediaInfo.playbackState == PlaybackState.STATE_STOPPED)
        ) {
            if (kizzyRPC?.isRpcRunning() == true) {
                kizzyRPC?.clearPresence()
                lastHadPresence = false
                lastSentPresenceKey = null
                lastSentTimestamps = null
                lastSentEndOffset = null
                lastSentKeyWithoutOffsets = null
                notifyIdleIfNeeded()
            }
            return
        }

        val currentContextIsMedia =
            currentUseMediaRpc && richMediaInfo != null && richMediaInfo.appName != null

        val processor = TemplateProcessor(
            mediaMetadata = rawMediaMetadata,
            mediaPlayerAppName = richMediaInfo?.appName,
            mediaPlayerPackageName = richMediaInfo?.packageName,
            playbackState = richMediaInfo?.playbackState,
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
            val m = resolveMediaPresenceFields(
                richMediaInfo,
                rawMediaMetadata,
                processor,
                currentTemplateName,
                currentTemplateDetails,
                currentTemplateState
            ); effectivePackageName = m.effectivePackageName; totalDuration = m.totalDuration; positionDuration =
                m.positionDuration; currentMediaProgressSec =
                positionDuration.inWholeSeconds.toInt(); currentMediaDurationSec =
                totalDuration.inWholeSeconds.toInt(); currentMediaPositionMs =
                positionDuration.inWholeMilliseconds; isPaused = m.isPaused; finalName = m.finalName; finalDetails =
                m.finalDetails; finalState = m.finalState; finalLargeImage = m.finalLargeImage; finalSmallImage =
                m.finalSmallImage; finalSmallImageChannelUrl = m.finalSmallImageChannelUrl; finalLargeText =
                m.finalLargeText; finalSmallText = m.finalSmallText; finalTimestamps =
                m.finalTimestamps; finalEndOffset = m.finalEndOffset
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

        val detailsAppName = when {
            currentContextIsMedia -> richMediaInfo.appName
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
                lastSentTimestamps = null
                lastSentEndOffset = null
                lastSentKeyWithoutOffsets = null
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
            null,
            null,
        )
        val detailsUrl = songLink?.takeIf { isDirectUrl(it) }

        val stateUrl = richMediaInfo?.artistUrl?.takeIf { isDirectUrl(it) }

        val directTrackUrl = detailsUrl ?: mediaUrl?.takeIf { isDirectUrl(it) }
        val finalLargeUrl = YouTubeResolver.largeImageUrl(
            mediaUrl,
            richMediaInfo?.albumUrl,
            richMediaInfo?.playlistUrl,
        )?.takeIf { isDirectUrl(it) } ?: directTrackUrl

        if (currentLargeImageStr.isNotBlank()) {
            finalLargeImage = currentLargeImageStr.toRpcImage()
        }
        if (currentSmallImageStr.isNotBlank()) {
            finalSmallImage = currentSmallImageStr.toRpcImage()
        }
        val useButtons = Prefs[Prefs.MANUAL_RPC_USE_BUTTONS, false]
        val button1Text = Prefs[Prefs.MANUAL_RPC_BUTTON1_TEXT, ""]
        val rawButton1Url = Prefs[Prefs.MANUAL_RPC_BUTTON1_URL, ""].trim(); val button1Url = if (rawButton1Url.isEmpty() || rawButton1Url.contains("youtube.com/results?search_query=")) (songLink ?: mediaUrl ?: rawButton1Url) else rawButton1Url
        val button2Text = Prefs[Prefs.MANUAL_RPC_BUTTON2_TEXT, ""]
        val button2Url = Prefs[Prefs.MANUAL_RPC_BUTTON2_URL, ""]
        val useCustomAppId = Prefs[Prefs.scopedKey(Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID, currentInstanceId), false]
        val customAppId = Prefs[Prefs.scopedKey(Prefs.MANUAL_RPC_APPLICATION_ID, currentInstanceId), ""]
        // Guard app-assets keys whenever a non-blank application ID is configured so mismatched app IDs do not show [?].
        val activeCustomAppId = customAppId.trim().takeIf { it.isNotEmpty() }
        val sanitizedLargeImage = sanitizeAppAssetForAppId(finalLargeImage, activeCustomAppId)
        val sanitizedSmallImage = sanitizeAppAssetForAppId(finalSmallImage, activeCustomAppId)
        val effectiveLargeText = if (sanitizedLargeImage != null) finalLargeText else null
        val effectiveSmallText = if (sanitizedSmallImage != null) finalSmallText else null
        finalLargeImage = sanitizedLargeImage
        finalSmallImage = sanitizedSmallImage
        val smallUrl = when {
            finalSmallImage == null -> null
            finalSmallImage == richMediaInfo?.appIcon -> MediaServiceResolver.appDownloadUrl(effectivePackageName)?.takeIf { isDirectUrl(it) }
            else -> finalSmallImageChannelUrl ?: richMediaInfo?.channelUrl?.takeIf { isDirectUrl(it) } ?: stateUrl ?: richMediaInfo?.artistUrl?.takeIf { isDirectUrl(it) }
        }

        val resolvedLargeText = currentLargeTextStr.takeIf { it.isNotEmpty() } ?: finalLargeText
        val resolvedSmallText = currentSmallTextStr.takeIf { it.isNotEmpty() } ?: finalSmallText
        val presenceKey = buildPresenceKey(
            finalName,
            presenceDetails,
            finalState,
            resolvedLargeText,
            resolvedSmallText,
            finalLargeImage,
            finalSmallImage,
            finalSmallImageChannelUrl,
            finalTimestamps,
            finalEndOffset,
            effectivePackageName,
            richMediaInfo?.playbackState,
            currentActivityType,
            currentStatus,
            currentLargeImageStr,
            currentSmallImageStr,
            currentStreamUrl,
            currentPartyCurrentSize,
            currentPartyMaxSize,
            useButtons,
            button1Text,
            button1Url,
            button2Text,
            button2Url,
            useCustomAppId,
            customAppId
        )
        val hasNonTimestampChange = presenceKeyWithoutOffsets(
            finalName = finalName,
            finalDetails = presenceDetails,
            finalState = finalState,
            resolvedLargeText = resolvedLargeText,
            resolvedSmallText = resolvedSmallText,
            finalLargeImage = finalLargeImage,
            finalSmallImage = finalSmallImage,
            finalSmallImageChannelUrl = finalSmallImageChannelUrl,
            effectivePackageName = effectivePackageName,
            playbackState = richMediaInfo?.playbackState,
            currentActivityType = currentActivityType,
            currentStatus = currentStatus,
            currentLargeImageStr = currentLargeImageStr,
            currentSmallImageStr = currentSmallImageStr,
            currentStreamUrl = currentStreamUrl,
            currentPartyCurrentSize = currentPartyCurrentSize,
            currentPartyMaxSize = currentPartyMaxSize,
            useButtons = useButtons,
            button1Text = button1Text,
            button1Url = button1Url,
            button2Text = button2Text,
            button2Url = button2Url,
            useCustomAppId = useCustomAppId,
            customAppId = customAppId,
        ) != lastSentKeyWithoutOffsets
        val timestampToleranceMs = if (hasNonTimestampChange) 1_500L else 15_000L
        val hasTimestampChange = !areOffsetsWithinJitter(lastSentTimestamps, finalTimestamps, timestampToleranceMs) ||
            !areOffsetsWithinJitter(lastSentEndOffset, finalEndOffset, timestampToleranceMs)
        val hasMeaningfulChange = hasNonTimestampChange || hasTimestampChange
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

        // Canonical capability overrides: secrets, party id, flags, parent app id.
        val partyId = manualPref(Prefs.MANUAL_RPC_PARTY_ID, "")
        val secretsJoin = manualPref(Prefs.MANUAL_RPC_SECRETS_JOIN, "")
        val secretsSpectate = manualPref(Prefs.MANUAL_RPC_SECRETS_SPECTATE, "")
        val secretsMatch = manualPref(Prefs.MANUAL_RPC_SECRETS_MATCH, "")
        val flagsStr = manualPref(Prefs.MANUAL_RPC_FLAGS, "")
        val parentAppId = manualPref(Prefs.MANUAL_RPC_PARENT_APP_ID, "")

        val commonRpc = CommonRpc(
            name = presenceName,
            type = resolvedActivityType,
            details = presenceDetails,
            state = finalState,
            detailsUrl = detailsUrl,
            stateUrl = stateUrl,
            largeImage = finalLargeImage,
            smallImage = finalSmallImage,
            smallImageChannelUrl = finalSmallImageChannelUrl,
            largeUrl = finalLargeUrl,
            smallUrl = smallUrl,
            largeText = currentLargeTextStr.takeIf { it.isNotEmpty() } ?: effectiveLargeText,
            smallText = currentSmallTextStr.takeIf { it.isNotEmpty() } ?: effectiveSmallText,
            startOffset = finalTimestamps,
            endOffset = finalEndOffset,
            packageName = effectivePackageName ?: "",
            appPackage = effectivePackageName ?: "",
            appName = richMediaInfo?.appName ?: effectivePackageName ?: "",
            playbackState = richMediaInfo?.playbackState,
            mediaUrl = mediaUrl,
            parentApplicationId = parentAppId.takeIf { it.isNotBlank() } ?: "",
            flags = flagsStr.toIntOrNull() ?: 0,
            party = if (partyId.isNotBlank() || currentPartyCurrentSize.isNotBlank()) {
                ActivityParty(
                    id = partyId.takeIf { it.isNotBlank() } ?: "kizzy",
                    currentSize = currentPartyCurrentSize.toIntOrNull() ?: 0,
                    maxSize = currentPartyMaxSize.toIntOrNull() ?: 0,
                )
            } else null,
            secrets = if (secretsJoin.isNotBlank() || secretsSpectate.isNotBlank() || secretsMatch.isNotBlank()) {
                ActivitySecrets(
                    join = secretsJoin.takeIf { it.isNotBlank() },
                    spectate = secretsSpectate.takeIf { it.isNotBlank() },
                    match = secretsMatch.takeIf { it.isNotBlank() },
                )
            } else null,
            partyCurrentSize = currentPartyCurrentSize.toIntOrNull(),
            partyMaxSize = currentPartyMaxSize.toIntOrNull(),
        )

        dispatchPresenceUpdate(
            commonRpc = commonRpc,
            richMediaInfo = richMediaInfo,
            rawMediaMetadata = rawMediaMetadata,
            effectivePackageName = effectivePackageName,
            finalName = finalName,
            finalDetails = presenceDetails,
            finalTimestamps = finalTimestamps,
            finalEndOffset = finalEndOffset,
            useButtons = useButtons,
            button1Text = button1Text,
            button1Url = button1Url,
            button2Text = button2Text,
            button2Url = button2Url,
            useCustomAppId = useCustomAppId,
            customAppId = customAppId,
            currentActivityType = currentActivityType,
            currentLargeImageStr = currentLargeImageStr,
            currentSmallImageStr = currentSmallImageStr,
            currentPartyCurrentSize = currentPartyCurrentSize,
            currentPartyMaxSize = currentPartyMaxSize,
            currentStreamUrl = currentStreamUrl,
            currentStatus = currentStatus,
            forceRefresh = forceRefresh,
            hasMeaningfulChange = hasMeaningfulChange,
            presenceKey = presenceKey
        )

        val resolvedStatus = currentStatus.takeIf { it.isNotEmpty() }
        val rpcConfig = RpcConfig(
            name = finalName.orEmpty(),
            details = presenceDetails.orEmpty(),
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
            listOfNotNull(presenceDetails, finalState).joinToString(" · ")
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

    private suspend fun resolveChannelAvatar(
        richMediaInfo: RichMediaMetadata,
        rawMediaMetadata: MediaMetadata? = null
    ): RpcImage.ExternalImage? {
        if (rawMediaMetadata != null) {
            val extra = listOfNotNull(richMediaInfo.artistUrl, richMediaInfo.channelUrl, richMediaInfo.mediaUrl)
            val fromResolver = withContext(Dispatchers.IO) {
                metadataResolver.getChannelIconUrl(rawMediaMetadata, richMediaInfo.packageName, extra)
            }?.trim()?.takeIf { it.isNotEmpty() }
            if (fromResolver != null) {
                return RpcImage.ExternalImage(fromResolver)
            }
        }
        val byChannel = richMediaInfo.channelUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { channelUrl ->
            withContext(Dispatchers.IO) {
                YouTubeResolver.lookupChannelAvatarByChannelUrl(channelUrl)
            }
        }?.trim()?.takeIf { it.isNotEmpty() }
        if (byChannel != null) {
            return RpcImage.ExternalImage(byChannel)
        }
        val validVideoId = richMediaInfo.mediaUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { url ->
            YouTubeResolver.extractVideoId(url)?.trim()?.takeIf(YouTubeResolver::isValidVideoId)
        } ?: return null
        val byVideo = withContext(Dispatchers.IO) {
            YouTubeResolver.lookupChannelAvatar(validVideoId)
        }?.trim()?.takeIf { it.isNotEmpty() }
        return byVideo?.let { RpcImage.ExternalImage(it) }
    }

    private fun activeSessionsListener(
        mediaSessions: List<MediaController>?,
        isEvent: Boolean = true,
    ) {
        val mediaEnabled = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc)
        useMediaRpc = mediaEnabled

        if (!mediaEnabled) {
                launchPresenceUpdate {
                    updatePresenceLocked(
                        appInfo = null,
                        richMediaInfo = null,
                        rawMediaMetadata = null,
                        forceRefresh = true
                    )
                }
            return
        }
        logger.d(TAG, "Active media sessions changed (isEvent=$isEvent)")

        syncMediaSessionCallbacks(mediaSessions)

        if (isOtherMediaRpcActive()) return

        launchPresenceUpdate {
            if (isOtherMediaRpcActive()) return@launchPresenceUpdate
            val richMediaData = fetchPlayingMediaWithRetry()
            if (richMediaData.appName != null && useMediaRpc && !isOtherMediaRpcActive()) {
                updatePresenceLocked(
                    richMediaInfo = richMediaData,
                    rawMediaMetadata = currentMediaController?.metadata,
                    forceRefresh = false,
                )
                }
        }
    }

    private fun syncMediaSessionCallbacks(mediaSessions: List<MediaController>?) {
        val matching = mediaSessions.orEmpty().filter { c -> val pkg = c.packageName.orEmpty(); pkg.isNotEmpty() && (enabledExperimentalApps.contains(pkg) || Prefs.isMediaAppEnabled(pkg)) }.associateBy { "${it.packageName}:${it.sessionToken.hashCode()}" }
        for (k in mediaControllersByToken.keys - matching.keys) { mediaControllerCallbacks.remove(k)?.let { cb -> mediaControllersByToken[k]?.unregisterCallback(cb) }; mediaControllersByToken.remove(k) }
        for ((k, c) in matching) { if (!mediaControllersByToken.containsKey(k)) { val cb = MediaControllerCallback(c); mediaControllersByToken[k] = c; mediaControllerCallbacks[k] = cb; c.registerCallback(cb) } }
        currentMediaController = matching.values.firstOrNull()
        isMediaSessionActive = matching.isNotEmpty()
    }

    private fun clearAllMediaSessionCallbacks() {
        mediaControllersByToken.forEach { (k, c) -> mediaControllerCallbacks[k]?.let { cb -> c.unregisterCallback(cb) } }
        mediaControllersByToken.clear(); mediaControllerCallbacks.clear(); lastTrackIdentityByPkg.clear(); lastFinalNameByKey.clear(); currentMediaController = null; isMediaSessionActive = false
    }

    private inner class MediaControllerCallback(
        private val boundController: MediaController? = null,
    ) : MediaController.Callback() {
        private fun handleMediaUpdate() {
            if (!manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc) || isOtherMediaRpcActive()) return

            launchPresenceUpdate {
                delay(METADATA_CALLBACK_DEBOUNCE)
                val richMediaData = withContext(Dispatchers.IO) {
                    getCurrentPlayingMediaAll.invoke()
                }
                if (richMediaData.appName != null && manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc)) {
                    val freshController = try {
                        mediaSessionManager
                            .getActiveSessions(ComponentName(this@ManualRpcService, NotificationListener::class.java))
                            .firstOrNull { it.packageName == richMediaData.packageName }
                    } catch (_: SecurityException) {
                        null
                    }
                    updatePresenceLocked(
                        richMediaInfo = richMediaData,
                        rawMediaMetadata = freshController?.metadata,
                        forceRefresh = false,
                    )
                    } else {
                    updatePresenceLocked(
                        appInfo = null,
                        richMediaInfo = null,
                        rawMediaMetadata = null,
                        forceRefresh = true
                    )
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
            val key = boundController?.let { "${it.packageName}:${it.sessionToken.hashCode()}" }
            if (key != null) { mediaControllerCallbacks.remove(key)?.let { cb -> mediaControllersByToken[key]?.unregisterCallback(cb) }; mediaControllersByToken.remove(key); lastTrackIdentityByPkg.remove(boundController.packageName.orEmpty()) } else { clearAllMediaSessionCallbacks() }
            currentMediaController = mediaControllersByToken.values.firstOrNull()
            isMediaSessionActive = mediaControllersByToken.isNotEmpty()

            launchPresenceUpdate {
                    updatePresenceLocked(
                        appInfo = null,
                        richMediaInfo = null,
                        rawMediaMetadata = null,
                        forceRefresh = true
                    )
                }
        }
    }

    private fun resolveTimestamps(contextTimestamps: Duration?): Duration? {
        if (!Prefs[Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true]) return null
        val sanitizedContext = contextTimestamps?.coerceAtLeast(Duration.ZERO)
        return when (Prefs[Prefs.MANUAL_RPC_TIMESTAMP_MODE, "default"]) {
            "current" -> sanitizedContext
            "custom" -> {
                Prefs[Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START, ""]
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

    private fun isDirectUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.lowercase()
        return !(
            lower.contains("/results?") ||
                lower.contains("/search?") ||
                lower.contains("/search/") ||
                lower.endsWith("/search") ||
                lower.contains("search_query=") ||
                lower.contains("?q=") ||
                lower.contains("&q=") ||
                lower.contains("?keyword=") ||
                lower.contains("&keyword=") ||
                lower.contains("?search=") ||
                lower.contains("&search=")
        )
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
        clearAllMediaSessionCallbacks()
        stopPeriodicRefresh()
        presenceUpdateJob?.cancel()
        presenceUpdateJob = null
        kizzyRPC?.closeRPC()
        kizzyRPC = null
        rpcManager.stopAllInstancesOfType(RpcManager.RpcType.ManualRpc)
        multiRpc.stopSession(ManualRpcSlot.ID)
        val manualStillEnabled = RpcManager.RpcType.ManualRpc in rpcManager.activeRpc.value
        if (!explicitStop && manualStillEnabled) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        }
        manualCloneInstanceIds.forEach { CloneNotificationHelper.cancel(notificationManager, it) }
        manualCloneInstanceIds.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun isMediaRpcRunning(): Boolean = false
    override suspend fun pauseMediaRpcForPause() {}
    override suspend fun resumeMediaRpcAfterPause() {}
    override fun isManualRpcRunning(): Boolean = kizzyRPC?.isRpcRunning() == true

    override suspend fun pauseManualRpcForMedia() {
        stopPeriodicRefresh()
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
