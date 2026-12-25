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
import android.net.Uri
import androidx.core.net.toUri
import android.os.BatteryManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.himyjan.kizzy.data.get_current_data.app.GetCurrentlyRunningApp
import com.himyjan.kizzy.data.get_current_data.media.GetCurrentPlayingMediaAll
import com.himyjan.kizzy.data.get_current_data.media.MetadataResolver
import com.himyjan.kizzy.data.get_current_data.media.RichMediaMetadata
import com.himyjan.kizzy.data.rpc.*
import com.himyjan.kizzy.data.rpc.DynamicActivityDetectionEngine
import com.himyjan.kizzy.data.utils.toDiscordRpcAsset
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

    @Inject
    lateinit var stateStore: ManualRpcStateStore

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    private val presenceMutex = Mutex()

    private var lastNotificationUpdateMs: Long = 0L
    private var lastNotificationSignature: String? = null
    /** Per-clone notification throttles — a clone's presence must not gate another clone's notification. */
    private val cloneNotificationUpdateMs = mutableMapOf<String, Long>()
    private val cloneNotificationSignature = mutableMapOf<String, String?>()
    /** UI/notification focus only — never used by presence dispatch. */
    private var focusedInstanceId: String = RPC_INSTANCE_MANUAL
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
        /** Canonical channel/video identity whose [lastResolvedSmallImage] was resolved. */
        var lastResolvedSmallChannelKey: String? = null,
        /** Direct channel link locked together with [lastResolvedSmallImage] for this track. */
        var lastResolvedSmallChannelUrl: String? = null,
    ) {
        fun reset() {
            lastSentPresenceKey = null
            lastSentKeyWithoutOffsets = null
            lastSentTimestamps = null
            lastSentEndOffset = null
            lastHadPresence = false
            lastResolvedSmallImage = null
            lastResolvedSmallTrackKey = null
            lastResolvedSmallChannelKey = null
            lastResolvedSmallChannelUrl = null
        }
    }

    private val instancePresenceStates = mutableMapOf<String, InstancePresenceState>()
    private fun presenceState(instanceId: String = focusedInstanceId): InstancePresenceState {
        val key = instanceId.ifBlank { RPC_INSTANCE_MANUAL }
        return instancePresenceStates.getOrPut(key) { InstancePresenceState() }
    }

    /**
     * Guards all mutations of the focus id, the clone-id set and per-instance presence state.
     * A plain JVM monitor (not a Mutex) is used because lifecycle paths (onStartCommand /
     * onDestroy) are non-suspend while the fan-out wrapper is suspend; the protected critical
     * sections contain only simple field reads/writes (no suspend calls), so synchronized()
     * is safe in both contexts.
     */
    private val serviceStateLock = Any()

    /**
     * Publishes an immutable snapshot to the process-scoped [ManualRpcStateStore].
     * Must be called with [serviceStateLock] held; reads only in-memory state.
     */
    private fun publishServiceStateLocked() {
        val active = targetInstances()
        val focus = if (focusedInstanceId in active) focusedInstanceId else active.firstOrNull() ?: RPC_INSTANCE_MANUAL
        focusedInstanceId = focus
        stateStore.update(ManualRpcServiceState(activeInstanceIds = active, focusedInstanceId = focus))
    }

    /** Self-contained per-instance execution context passed through fan-out (no mutable swap). */
    private data class ManualRpcTarget(val instanceId: String, val session: KizzyRPC)

    /**
     * Resolves all active Manual RPC instance ids for fan-out dispatch.
     * Deterministic order: built-in primary first, then clones in insertion order.
     *
     * The built-in is included only when it is active; every tracked clone is included.
     * [focusedInstanceId] is used only as a UI/notification focus target, never as the
     * sole dispatch target.
     */
    private fun targetInstances(): List<String> {
        val builtInActive = rpcManager.activeInstances.value.contains(RPC_INSTANCE_MANUAL)
        val result = linkedSetOf<String>()
        if (builtInActive) result += RPC_INSTANCE_MANUAL
        result += manualCloneInstanceIds
        // Fallback: if the manager state has not caught up yet, still dispatch to the
        // focused instance so a freshly-started clone is not skipped.
        if (result.isEmpty()) result += focusedInstanceId
        return result.toList()
    }

    /**
     * Resolves the [KizzyRPC] session for [instanceId] without clobbering siblings.
     * Built-in uses the dedicated Manual slot; clones use their own custom session.
     */
    private fun sessionFor(instanceId: String): KizzyRPC? =
        if (instanceId == RPC_INSTANCE_MANUAL) {
            multiRpc.session(ManualRpcSlot.ID)
        } else {
            multiRpc.customSession(instanceId)
        }

    /**
     * Fan-out wrapper: runs [updatePresenceLocked] once per active instance.
     *
     * For each instance it temporarily focuses [focusedInstanceId] and [kizzyRPC] so the
     * existing per-instance prefs ([manualPref]), dedup state ([presenceState]) and session
     * all resolve to that instance, then restores the UI focus afterwards. Failures are
     * isolated per instance via [runCatching] so one reconnecting socket cannot block the
     * rest. Widget/REST side-effects stay outside this gateway path (see widget hooks in
     * [dispatchPresenceUpdate] which run in their own coroutine).
     */
    /**
     * Snapshots active instance ids under [serviceStateLock], resolves each session OUTSIDE
     * the lock (avoids nested MultiRpcManager lock), then dispatches with an explicit
     * [instanceId]/[session] pair. No mutable focus swap and no finally-restore needed.
     */
    private suspend fun updatePresenceAcrossInstances(
        appInfo: CommonRpc? = null,
        richMediaInfo: RichMediaMetadata? = null,
        rawMediaMetadata: MediaMetadata? = null,
        forceRefresh: Boolean = false,
        onlyInstanceId: String? = null,
    ) {
        val instanceIds = synchronized(serviceStateLock) { targetInstances() }
            .let { all -> if (onlyInstanceId == null) all else all.filter { it == onlyInstanceId } }
        if (instanceIds.isEmpty()) return

        val targets = instanceIds.mapNotNull { id ->
            val session = runCatching { sessionFor(id) }
                .onFailure { e -> logger.e(TAG, "Failed resolving session for instance=$id: ${e.message}") }
                .getOrNull() ?: return@mapNotNull null
            ManualRpcTarget(id, session)
        }

        for (target in targets) {
            runCatching {
                updatePresenceLocked(
                    instanceId = target.instanceId,
                    session = target.session,
                    appInfo = appInfo,
                    richMediaInfo = richMediaInfo,
                    rawMediaMetadata = rawMediaMetadata,
                    forceRefresh = forceRefresh,
                )
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logger.e(TAG, "Presence dispatch failed for instance=${target.instanceId}: ${e.message}")
            }
        }
    }

    /**
     * Re-applies one instance's presence from scratch (used by the notification Restart
     * action): clears that instance's dedup/pacing only, then forces a single-instance
     * fan-out so sibling instances are not disturbed.
     */
    private fun forceRepublishInstance(instanceId: String) {
        presenceState(instanceId).reset()
        pacerFor(instanceId).reset()
        serviceScope.launch {
            presenceMutex.withLock {
                val rich = runCatching { withContext(Dispatchers.IO) { getCurrentPlayingMediaAll.invoke() } }
                    .getOrNull()
                updatePresenceAcrossInstances(
                    richMediaInfo = rich?.takeIf { it.appName != null && !isOtherMediaRpcActive() },
                    rawMediaMetadata = null,
                    forceRefresh = true,
                    onlyInstanceId = instanceId,
                )
            }
        }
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

    /**
     * UNLIMITED parallel pacers — one per instance, created lazily on first dispatch.
     *
     * A single shared pacer let the first dispatched instance consume the send slot and
     * made every clone look "unchanged", so clones silently skipped their presence update.
     * There is no cap on the number of pacers (or sessions): each built-in/clone gets its
     * own transport in MultiRpcManager and its own pacing state, so any number of Manual
     * RPC instances can publish independently in parallel. Pacers are evicted when an
     * instance is removed and cleared on teardown, so long-running unbounded clone churn
     * does not leak. Mirrors CustomRpcService.pacerFor().
     */
    private val instancePacers = mutableMapOf<String, RpcPacer>()

    /** Returns the dedicated pacer for [instanceId], creating it on first use. */
    private fun pacerFor(instanceId: String): RpcPacer = synchronized(serviceStateLock) {
        instancePacers.getOrPut(instanceId) {
            RpcPacer(
                minIntervalMs = MIN_RPC_INTERVAL.inWholeMilliseconds,
                maxIdleIntervalMs = MAX_RPC_IDLE_INTERVAL.inWholeMilliseconds,
                debugTag = "ManualRpc:$instanceId",
            )
        }
    }

    /** Resets pacing for every instance (used on a deliberate service start). */
    private fun resetAllPacers() = synchronized(serviceStateLock) {
        instancePacers.values.forEach { it.reset() }
    }

    /** Resets per-instance dedup state — used on transport rebind and service restart. */
    private fun resetAllPresenceStates() = synchronized(serviceStateLock) {
        instancePresenceStates.values.forEach { it.reset() }
    }

    /** `true` when any instance currently has published presence (focus-independent). */
    private fun anyPresence(): Boolean = synchronized(serviceStateLock) {
        instancePresenceStates.values.any { it.lastHadPresence }
    }

    /** Re-applies the last payload on every active instance's own session. */
    private suspend fun rebuildActiveSessions(forceRefresh: Boolean, priority: Int = 1) {
        synchronized(serviceStateLock) { targetInstances() }.forEach { id ->
            runCatching {
                val session = sessionFor(id)
                if (session?.isRpcRunning() == true) {
                    session.build(forceRefresh = forceRefresh, priority = priority)
                }
            }.onFailure { e -> logger.d(TAG, "Rebuild failed for instance=$id: ${e.message}") }
        }
    }


    private var periodicRefreshJob: Job? = null
    private var presenceUpdateJob: Job? = null

    private var useMediaRpc = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, true)
    private var enabledExperimentalApps: List<String> = readEnabledExperimentalApps()
    private var usageAccessWarned = false

    private fun isOtherMediaRpcActive(): Boolean =
        PauseRpcHostRegistry.current()?.isMediaRpcRunning() == true

    /** Focus-only helper (UI/command paths). Never used inside fan-out dispatch. */
    private fun manualPref(key: String, default: String): String = manualPref(key, default, focusedInstanceId)
    private fun manualPref(key: String, default: Boolean): Boolean = manualPref(key, default, focusedInstanceId)

    /** Explicit-instance pref read used by fan-out dispatch — no implicit focus read. */
    private fun manualPref(key: String, default: String, instanceId: String): String =
        Prefs[Prefs.scopedKey(key, instanceId), default]
    private fun manualPref(key: String, default: Boolean, instanceId: String): Boolean =
        Prefs[Prefs.scopedKey(key, instanceId), default]
    private fun manualPref(key: String, default: Int, instanceId: String): Int =
        Prefs[Prefs.scopedKey(key, instanceId), default]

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
                            updatePresenceAcrossInstances(
                                richMediaInfo = richMediaData,
                                rawMediaMetadata = null,
                                forceRefresh = false,
                            )
                        } else if (anyPresence()) {
                            rebuildActiveSessions(forceRefresh = false)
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
            .setContentIntent(appLaunchPendingIntent(Constants.NOTIFICATION_ID_MANUAL_RPC))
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
        // Only skip when the exact same content was just posted within the min interval.
        // A different signature (e.g. idling → live song) must always update so the
        // notification never gets stuck on "Idling..." after presence becomes available.
        if (!force && signature == lastNotificationSignature && elapsedSinceNotify < NOTIFICATION_MIN_INTERVAL) {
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

    /**
     * Posts a REAL per-clone notification showing the same presence data (title, details,
     * artwork and progress) as the built-in foreground notification. Actions are scoped to
     * this instance: Restart re-applies its presence, Exit removes only this clone.
     *
     * Throttles are keyed by instance id so one clone's unchanged presence never suppresses
     * another clone's notification update.
     */
    private suspend fun postCloneNotificationIfNeeded(
        instanceId: String,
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
        val lastMs = synchronized(serviceStateLock) { cloneNotificationUpdateMs[instanceId] ?: 0L }
        val elapsed = (now - lastMs).coerceAtLeast(0L).milliseconds
        val sameSignature = synchronized(serviceStateLock) { cloneNotificationSignature[instanceId] } == signature
        // Only skip when the exact same content was just posted within the min interval.
        // A different signature (e.g. idling → live song) must always update per-instance
        // so a clone's notification never gets stuck on "Idling..." after presence exists.
        if (!force && sameSignature && elapsed < NOTIFICATION_MIN_INTERVAL) return

        val notificationId = CloneNotificationHelper.notificationIdFor(instanceId)
        val restartIntent = Intent(this, ManualRpcService::class.java).apply {
            action = Constants.ACTION_RESTART_SERVICE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        val restartPending = PendingIntent.getService(
            this, notificationId + 1, restartIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val exitIntent = Intent(this, ManualRpcService::class.java).apply {
            action = Constants.ACTION_REMOVE_INSTANCE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        val exitPending = PendingIntent.getService(
            this, notificationId + 2, exitIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val appIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val appPending = PendingIntent.getActivity(
            this, notificationId + 3, appIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = Notification.Builder(this, Constants.CHANNEL_ID_RPC_INSTANCES)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_manual_rpc)
            .setOngoing(true)
            .setContentIntent(appPending)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_manual_rpc),
                    getString(R.string.restart), restartPending,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_manual_rpc),
                    getString(R.string.exit), exitPending,
                ).build(),
            )
        if (largeImage != null) builder.setLargeIcon(largeImage, this)
        val safeMaxSec = progressMax.coerceAtLeast(Duration.ZERO).inWholeSeconds.toInt()
        val safeProgressSec = progress.coerceAtLeast(Duration.ZERO).inWholeSeconds.toInt().coerceAtMost(safeMaxSec)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && safeMaxSec > 0) {
            builder.setProgress(safeMaxSec, safeProgressSec, false)
        }
        synchronized(serviceStateLock) {
            cloneNotificationUpdateMs[instanceId] = now
            cloneNotificationSignature[instanceId] = signature
        }
        notificationManager.notify(notificationId, builder.build())
    }

    /** Routes a presence notification to the built-in foreground slot or the clone's own slot. */
    private suspend fun postPresenceNotification(
        instanceId: String,
        title: String,
        contentText: String,
        largeImage: RpcImage? = null,
        progressMax: Duration = Duration.ZERO,
        progress: Duration = Duration.ZERO,
        force: Boolean = false,
    ) {
        if (instanceId == RPC_INSTANCE_MANUAL) {
            postNotificationIfNeeded(title, contentText, largeImage, progressMax, progress, force)
        } else {
            postCloneNotificationIfNeeded(instanceId, title, contentText, largeImage, progressMax, progress, force)
        }
    }

    /** Idle notification for the instance being dispatched (never the focus instance). */
    private suspend fun notifyIdleIfNeeded(instanceId: String = RPC_INSTANCE_MANUAL) {
        postPresenceNotification(
            instanceId = instanceId,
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
        // Rebind only when the transport actually changes (e.g. OAuth2/Gateway -> local IPC).
        // Reacting to every session-generation bump tore down and rebuilt manual_rpc twice
        // for a single local session, stacking SET_ACTIVITY frames and tripping the ACK
        // timeout mid-playback. StateFlow conflates repeated equal transport values.
        serviceScope.launch {
            multiRpc.sessionTransport.collect { transport ->
                if (transport.isBlank()) return@collect
                rebindSession()
            }
        }
    }

    /**
     * Handles a transport generation bump (OAuth2/Gateway/local IPC switch).
     *
     * Sessions are resolved explicitly per instance on every dispatch, so there is no
     * cached pointer to rebind. Instead we clear ALL per-instance dedup/pacing state so
     * identical presence re-applies on the fresh sockets — otherwise clones silently
     * vanish after a transport switch because their cached keys suppress the re-send.
     */
    private fun rebindSession() {
        resetAllPresenceStates()
        resetAllPacers()
        logger.d(TAG, "Manual RPC transport changed: reset per-instance dedup and pacing")
        serviceScope.launch {
            presenceMutex.withLock {
                val rich = runCatching { withContext(Dispatchers.IO) { getCurrentPlayingMediaAll.invoke() } }
                    .getOrNull()
                updatePresenceAcrossInstances(
                    richMediaInfo = rich?.takeIf { it.appName != null && !isOtherMediaRpcActive() },
                    rawMediaMetadata = null,
                    forceRefresh = true,
                )
            }
        }
    }

    /** Closes and removes a single instance's transport, tolerating teardown failures. */
    private fun closeSessionSafely(instanceId: String) {
        runCatching { multiRpc.removeInstance(ManualRpcSlot.ID, instanceId) }
            .onFailure { e -> logger.e(TAG, "Failed to close RPC session for instance=$instanceId: ${e.message}") }
        runCatching { multiRpc.closeCustomSession(instanceId) }
            .onFailure { e -> logger.e(TAG, "Failed to close custom session for instance=$instanceId: ${e.message}") }
    }

    /**
     * Targeted cleanup for a single removed clone. Snapshots remaining ids + next focus
     * under the lock, cleans per-instance state, closes only that session, cancels only
     * its notification, and reassigns focus if the removed id was current.
     */
    private fun handleRemoveInstance(instanceId: String?) {
        if (instanceId.isNullOrBlank()) return
        val nextFocusId: String
        synchronized(serviceStateLock) {
            manualCloneInstanceIds.remove(instanceId)
            instancePresenceStates.remove(instanceId)
            instancePacers.remove(instanceId)
            cloneNotificationUpdateMs.remove(instanceId)
            cloneNotificationSignature.remove(instanceId)
            val remaining = targetInstances()
            nextFocusId = if (focusedInstanceId == instanceId) {
                remaining.firstOrNull() ?: RPC_INSTANCE_MANUAL
            } else {
                focusedInstanceId
            }
            focusedInstanceId = nextFocusId
            // Mirror the survivor set/focus to the process-scoped store so Compose
            // updates immediately (focus automatically falls back into the active set).
            publishServiceStateLocked()
        }
        runCatching { CloneNotificationHelper.cancel(notificationManager, instanceId) }
            .onFailure { e -> logger.e(TAG, "Failed to cancel clone notification for $instanceId: ${e.message}") }
        closeSessionSafely(instanceId)
        // Focus reassignment is metadata only; the surviving clones keep their own sessions.
        rpcManager.removePresenceConfig(instanceId)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        // Targeted clone removal: clean only the requested instance's state/session and
        // reassign focus to a surviving instance if the removed one was the focus.
        if (action == Constants.ACTION_REMOVE_INSTANCE) {
            handleRemoveInstance(intent.getStringExtra(Constants.EXTRA_INSTANCE_ID))
            // Decide from the service's own authoritative active set, NOT from
            // MultiRpcManager.instanceCount(): the built-in slot can be absent while
            // clones are alive (and vice versa). Removing one instance must never tear
            // down the shared service while a sibling — built-in or clone — is active.
            val hasRemainingInstance = synchronized(serviceStateLock) {
                manualCloneInstanceIds.isNotEmpty() ||
                    rpcManager.activeInstances.value.contains(RPC_INSTANCE_MANUAL)
            }
            if (!hasRemainingInstance) {
                stopPeriodicRefresh()
                synchronized(serviceStateLock) {
                    rpcManager.removePresenceConfig(focusedInstanceId)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            return START_STICKY
        }

        val focusId = if (action == Constants.ACTION_ADD_INSTANCE) {
            intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                ?.takeIf { it.isNotBlank() } ?: RPC_INSTANCE_MANUAL
        } else {
            RPC_INSTANCE_MANUAL
        }
        // Focus is metadata only — sessions are resolved explicitly per instance at
        // dispatch time, so no shared session pointer is cached here.
        synchronized(serviceStateLock) { focusedInstanceId = focusId }

        if (action == Constants.ACTION_STOP_SERVICE) {
            explicitStop = true
            stopPeriodicRefresh()
            presenceUpdateJob?.cancel()
            WorkManagerHelper.cancelRpcRecovery(this)
            notificationManager.cancel(Constants.NOTIFICATION_ID_MANUAL_RPC)
            val idsToClean = synchronized(serviceStateLock) {
                val ids = manualCloneInstanceIds.toList()
                manualCloneInstanceIds.clear()
                instancePresenceStates.clear()
                publishServiceStateLocked()
                ids
            }
            idsToClean.forEach { id ->
                CloneNotificationHelper.cancel(notificationManager, id)
                rpcManager.removePresenceConfig(id)
            }
            rpcManager.removePresenceConfig(RPC_INSTANCE_MANUAL)
            rpcManager.stopAllInstancesOfType(RpcManager.RpcType.ManualRpc)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        resetAllPacers()
        if (action == Constants.ACTION_RESTART_SERVICE) {
            val restartId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                ?.takeIf { it.isNotBlank() } ?: synchronized(serviceStateLock) { focusedInstanceId }
            // Notification Restart is instance-scoped: rebind focus for UI metadata and
            // re-apply ONLY that instance's presence, leaving sibling clones untouched.
            synchronized(serviceStateLock) { focusedInstanceId = restartId }
            forceRepublishInstance(restartId)
        }

        Prefs[Prefs.ACTIVE_RPC_TYPE] = RpcManager.RpcType.ManualRpc.name

        if (action == Constants.ACTION_ADD_INSTANCE) {
            val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
            if (!instanceId.isNullOrBlank()) {
                synchronized(serviceStateLock) {
                    focusedInstanceId = instanceId
                    // The built-in lives in RpcManager's active set (targetInstances());
                    // tracking it as a clone would make "close built-in" count as a
                    // surviving clone and keep a dead slot in the snapshot.
                    if (instanceId != RPC_INSTANCE_MANUAL) {
                        manualCloneInstanceIds.add(instanceId)
                    }
                    publishServiceStateLocked()
                }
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
                            updatePresenceAcrossInstances(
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
            if (anyPresence()) rebuildActiveSessions(forceRefresh = true)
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
        currentLargeImageStr.toDiscordRpcAsset(),
        currentSmallImageStr.toDiscordRpcAsset(),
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
        currentLargeImageStr.toDiscordRpcAsset(),
        currentSmallImageStr.toDiscordRpcAsset(),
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
        instanceId: String,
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

        val showSongAsTitle = manualPref(Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE, false, instanceId)
        val titleSource = manualPref(Prefs.MANUAL_RPC_TITLE_SOURCE, "title", instanceId)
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
        // Match the known-good 972bd49 wire behavior: activity.name is the plain app name.
        // Prefixing the activity verb ("Listening <app>") changed the value Discord's local
        // Social SDK treats as the registered application name and stopped the activity from
        // rendering, even though SET_ACTIVITY was ACKed.
        val nameFallback = if (showSongAsTitle) songTitleFallback else appNameLabel

        // Resolve {{media_*}} tokens from the live rich-media snapshot as well as raw
        // MediaMetadata, so overridden templates update immediately whenever media data
        // changes — even if the platform omits raw MediaMetadata or a specific key.
        fun String.resolveMediaTokens(): String = this
            .replace(TemplateKeys.MEDIA_TITLE, rawTitle ?: richMediaInfo.title.orEmpty())
            .replace(TemplateKeys.MEDIA_ARTIST, richMediaInfo.artist.orEmpty())
            .replace(TemplateKeys.MEDIA_AUTHOR, richMediaInfo.artist.orEmpty())
            .replace(TemplateKeys.MEDIA_ALBUM, richMediaInfo.album.orEmpty())
            .replace(TemplateKeys.APP_NAME, appNameLabel.orEmpty())

        val rawFinalName = resolveTemplateValue(processor.process(currentTemplateName.resolveMediaTokens()), nameFallback)
        val nameCacheKey = if (mediaPkg.isNotEmpty()) "$mediaPkg|$currentTemplateName" else null
        // Only stabilize blank/single-frame metadata gaps. Returning a cached name for a
        // non-blank resolved value kept {{ }} template overrides stale after media updates.
        val stabilizedName = rawFinalName?.takeIf { it.isNotBlank() }
            ?: if (nameCacheKey != null) lastFinalNameByKey[nameCacheKey] else null
        if (nameCacheKey != null && !stabilizedName.isNullOrBlank()) lastFinalNameByKey[nameCacheKey] = stabilizedName
        val (finalName, finalDetails, finalState) = Triple(
            stabilizedName,
            resolveTemplateValue(
                processor.process(currentTemplateDetails.resolveMediaTokens()),
                richMediaInfo.details,
            ),
            resolveTemplateValue(
                processor.process(currentTemplateState.resolveMediaTokens()),
                if (showSongAsTitle && titleSource == "artist") null else richMediaInfo.state,
            ),
        );
        val hideCoverArt = manualPref(Prefs.RPC_HIDE_COVER_ART, false, instanceId);
        val showCoverArt = manualPref(Prefs.MANUAL_RPC_SHOW_COVER_ART, true, instanceId) && !hideCoverArt;
        val showAppIcon = manualPref(Prefs.MANUAL_RPC_SHOW_APP_ICON, false, instanceId) && !hideCoverArt;
        // Read with the instance being dispatched, not the focused one. The UI writes
        // this flag with Prefs.scopedKey(instanceId); a focus-only read makes the
        // channel icon appear only after another icon toggle happens to re-sync focus.
        val showChannelIcon = manualPref(Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON, false, instanceId) && !hideCoverArt;
        // Default matches the Manual RPC UI (false): a user who never touched the toggle
        // must not silently get a playback icon that outranks an enabled channel icon.
        val showPlaybackState = manualPref(Prefs.MANUAL_RPC_SHOW_PLAYBACK_STATE, false, instanceId);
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
        // Small image is a 1-of-3 choice: app icon, playback state, or channel icon.
        // Explicit overrides win first, and the click URL is decoupled from the image:
        // an image override without a URL override must not inherit a stale link.
        val smallImageOverride = manualPref(Prefs.MANUAL_RPC_SMALL_IMAGE, "", instanceId)
            .trim().takeIf { it.isNotBlank() }?.toRpcImage()
        val smallUrlOverride = manualPref(Prefs.MANUAL_RPC_SMALL_URL, "", instanceId)
            .trim().takeIf { it.isNotBlank() && isHttpsUrl(it) }

        val activeSmallMode = when {
            smallImageOverride != null -> "override"
            // An explicitly enabled channel icon wins over the other small-image modes;
            // the UI toggles are mutually exclusive, but persisted prefs may predate that.
            showChannelIcon -> "channel"
            showAppIcon -> "app_icon"
            showPlaybackState -> "playback"
            else -> "none"
        }
        Log.d("ManualRpcService", "instanceId=$instanceId activeSmallMode=$activeSmallMode smallImageOverride=$smallImageOverride showChannelIcon=$showChannelIcon")
        // Key the cached resolved small image by track + active mode + overrides so a
        // skipped RpcPacer tick cannot reuse a bitmap from a different mode.
        val smallTrackKey = "${richMediaInfo.packageName}|${richMediaInfo.title.orEmpty()}|" +
            "${richMediaInfo.artist.orEmpty()}|$activeSmallMode|${smallImageOverride ?: ""}|${smallUrlOverride ?: ""}"
        val pState = presenceState(instanceId)
        if (pState.lastResolvedSmallTrackKey != smallTrackKey) {
            pState.lastResolvedSmallTrackKey = smallTrackKey
            pState.lastResolvedSmallImage = null
            pState.lastResolvedSmallChannelKey = null
            pState.lastResolvedSmallChannelUrl = null
            // Restore the locked avatar/channel link after a process or transport restart so
            // the small icon never flashes an unrelated avatar for the first few ticks.
            if (Prefs[Prefs.MANUAL_RPC_LAST_CHANNEL_TRACK_KEY, ""] == smallTrackKey) {
                val savedAvatar = Prefs[Prefs.MANUAL_RPC_LAST_CHANNEL_AVATAR, ""].trim()
                val savedChannelUrl = Prefs[Prefs.MANUAL_RPC_LAST_CHANNEL_URL, ""].trim()
                if (savedAvatar.isNotEmpty() && isChannelDirectLink(savedChannelUrl)) {
                    pState.lastResolvedSmallImage = RpcImage.ExternalImage(savedAvatar)
                    pState.lastResolvedSmallChannelKey = savedChannelUrl
                    pState.lastResolvedSmallChannelUrl = savedChannelUrl
                }
            }
        }
        var finalSmallImageChannelUrl: String? = null
        val finalSmallImage = when (activeSmallMode) {
            "override" -> smallImageOverride
            "app_icon" -> richMediaInfo.appIcon.also {
                if (it != null) {
                    finalSmallImageChannelUrl = MediaServiceResolver.appDownloadUrl(effectivePackageName)
                        ?.takeIf { url -> isDirectUrl(url) }
                }
            }
            "playback" -> richMediaInfo.playbackStateIcon
            "channel" -> {
                // Lock both the avatar and its channel click link to the *track* identity
                // for the whole song. Async YouTube avatar / channel lookups can resolve a
                // different uploader on later ticks; keying the lock by a volatile
                // channelUrl (or falling back to the video id) invalidates it every tick
                // and makes the small icon switch in a loop while the song never changed.
                val lockedAvatar = pState.lastResolvedSmallImage
                val lockedChannelUrl = pState.lastResolvedSmallChannelUrl
                if (lockedAvatar != null && isChannelDirectLink(lockedChannelUrl)) {
                    finalSmallImageChannelUrl = lockedChannelUrl
                    lockedAvatar
                } else {
                    val resolved = resolveChannelAvatar(richMediaInfo, rawMediaMetadata)
                    val channelUrl = listOfNotNull(richMediaInfo.channelUrl, richMediaInfo.artistUrl)
                        .firstOrNull { isChannelDirectLink(it) }
                    if (resolved != null && channelUrl != null) {
                        pState.lastResolvedSmallImage = resolved
                        pState.lastResolvedSmallChannelKey = channelUrl
                        pState.lastResolvedSmallChannelUrl = channelUrl
                        finalSmallImageChannelUrl = channelUrl
                        Prefs[Prefs.MANUAL_RPC_LAST_CHANNEL_TRACK_KEY] = smallTrackKey
                        Prefs[Prefs.MANUAL_RPC_LAST_CHANNEL_AVATAR] = resolved.image
                        Prefs[Prefs.MANUAL_RPC_LAST_CHANNEL_URL] = channelUrl
                        resolved
                    } else {
                        // Never show an avatar whose channel link could not be verified;
                        // a later tick usually resolves the channel link and locks the pair.
                        null
                    }
                }
            }
            else -> null
        }
        // Every small image must have a valid direct click link for all 40 hosts. Fall back
        // to the track/album/playlist/channel link when the selected mode resolved none.
        val fallbackSmallLink = listOfNotNull(
            richMediaInfo.mediaUrl,
            richMediaInfo.albumUrl,
            richMediaInfo.playlistUrl,
            richMediaInfo.channelUrl,
            richMediaInfo.artistUrl,
        ).map { it.trim() }.firstOrNull { isDirectUrl(it) }
        // Override click URL replaces the mode URL; an image-only override clears the link.
        finalSmallImageChannelUrl = smallUrlOverride
            ?: if (smallImageOverride != null) null else (finalSmallImageChannelUrl ?: if (finalSmallImage != null) fallbackSmallLink else null)
        val finalLargeText = richMediaInfo.largeText ?: richMediaInfo.playlistName;
        val finalSmallText = when {
            finalSmallImage == richMediaInfo.appIcon -> richMediaInfo.appName
            finalSmallImageChannelUrl != null -> richMediaInfo.state?.takeIf { it.isNotEmpty() }
            else -> null
        }
        val rawStartOffset = (richMediaInfo.startOffset ?: positionDuration).coerceAtLeast(Duration.ZERO)
        val finalTimestamps = if (!isPaused) resolveTimestamps(rawStartOffset, instanceId) else null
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
        instanceId: String,
        session: KizzyRPC,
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
        // Dedup commits belong to THIS instance, never the UI focus instance.
        val state = presenceState(instanceId)
        session.clearButtons(); if (useButtons) {
            if (button1Text.isNotEmpty() && button1Url.isNotEmpty()) {
                session.setButton1(button1Text, button1Url)
            }; if (button2Text.isNotEmpty() && button2Url.isNotEmpty()) {
                session.setButton2(button2Text, button2Url)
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
                session.setButton1(
                    MediaServiceResolver.mediaLinkLabel(
                        url,
                        effectivePackageName,
                        commonRpc.type
                    ), url
                )
            }; rawMediaMetadata?.let { metadata ->
                metadataResolver.getArtistUrl(metadata, richMediaInfo?.packageName)?.let { url ->
                    session.setButton2(
                        MediaServiceResolver.artistButtonLabel(effectivePackageName),
                        url
                    )
                }
            }
        }; if (useCustomAppId && customAppId.isNotBlank()) {
            session.setApplicationId(customAppId)
        }; if (currentStreamUrl.isNotBlank()) {
            session.setStreamUrl(currentStreamUrl)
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
        val sent = session.updateRPC(
            commonRpc = safeCommonRpc,
            enableTimestamps = manualPref(Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true, instanceId),
            status = resolvedStatus,
            forceRefresh = forceRefresh || hasMeaningfulChange,
            priority = 1
        ) == true
        if (sent) {
            state.lastSentPresenceKey = presenceKey
            state.lastSentKeyWithoutOffsets = presenceKeyWithoutOffsets(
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
            state.lastSentTimestamps = finalTimestamps
            state.lastSentEndOffset = finalEndOffset
            state.lastHadPresence = true
        }
    }

    private suspend fun updatePresenceLocked(
        instanceId: String,
        session: KizzyRPC,
        appInfo: CommonRpc? = null,
        richMediaInfo: RichMediaMetadata? = null,
        rawMediaMetadata: MediaMetadata? = null,
        forceRefresh: Boolean = false,
    ) {
        // Per-instance dedup: fan-out passes an explicit instanceId, so all dedup reads
        // and writes MUST be keyed by it. The focus-only property delegates suppressed
        // clones by comparing against the built-in's cached key.
        val state = presenceState(instanceId)
        val currentUseMediaRpc = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, true, instanceId)
        // Only a MEDIA-driven instance clears when no media is available. An instance whose
        // media-data toggle is OFF must fall through to its static override config instead.
        if (richMediaInfo == null && appInfo == null && currentUseMediaRpc) {
            if (state.lastHadPresence) {
                logger.d(TAG, "No media data available - clearing Discord presence")
                session.clearPresence()
                state.lastHadPresence = false
                state.lastSentPresenceKey = null
                state.lastSentTimestamps = null
                state.lastSentEndOffset = null
                state.lastSentKeyWithoutOffsets = null
            }
            return
        }

        val currentActivityType = manualPref(Prefs.MANUAL_RPC_ACTIVITY_TYPE, "", instanceId)
        val currentStatus = manualPref(Prefs.MANUAL_RPC_STATUS, "online", instanceId)
        val currentLargeImageStr = manualPref(Prefs.MANUAL_RPC_LARGE_IMAGE, "", instanceId)
        val currentSmallImageStr = manualPref(Prefs.MANUAL_RPC_SMALL_IMAGE, "", instanceId)
        val currentLargeTextStr = manualPref(Prefs.MANUAL_RPC_LARGE_TEXT, "", instanceId)
        val currentSmallTextStr = manualPref(Prefs.MANUAL_RPC_SMALL_TEXT, "", instanceId)
        val currentStreamUrl = manualPref(Prefs.MANUAL_RPC_STREAM_URL, "", instanceId)
        val currentPartyCurrentSize = manualPref(Prefs.MANUAL_RPC_PARTY_CURRENT_SIZE, "", instanceId)
        val currentPartyMaxSize = manualPref(Prefs.MANUAL_RPC_PARTY_MAX_SIZE, "", instanceId)
        // Default the name template to the media title when "show song as title" is on so
        // the activity name carries the song title; details also keeps the song title.
        val defaultNameTemplate = if (manualPref(Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE, false, instanceId)) {
            TemplateKeys.MEDIA_TITLE
        } else {
            TemplateKeys.APP_NAME
        }
        val currentTemplateName = manualPref(Prefs.MANUAL_RPC_TEMPLATE_NAME, defaultNameTemplate, instanceId)
        val currentTemplateDetails = manualPref(Prefs.MANUAL_RPC_TEMPLATE_DETAILS, TemplateKeys.MEDIA_TITLE, instanceId)
        val currentTemplateState = manualPref(Prefs.MANUAL_RPC_TEMPLATE_STATE, TemplateKeys.MEDIA_ARTIST, instanceId)
        val showAppNameInDetails = manualPref(Prefs.MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS, false, instanceId)

        if (richMediaInfo != null &&
            manualPref(Prefs.MANUAL_RPC_HIDE_ON_PAUSE, false, instanceId) &&
            (richMediaInfo.playbackState == PlaybackState.STATE_PAUSED ||
                    richMediaInfo.playbackState == PlaybackState.STATE_STOPPED)
        ) {
            if (session.isRpcRunning() == true) {
                session.clearPresence()
                state.lastHadPresence = false
                state.lastSentPresenceKey = null
                state.lastSentTimestamps = null
                state.lastSentEndOffset = null
                state.lastSentKeyWithoutOffsets = null
                notifyIdleIfNeeded(instanceId)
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
                instanceId,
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
            // Static override config: the per-instance "Media data" toggle is OFF (or no
            // media app was detected), so publish the configured name/details/state and
            // capability overrides instead of clearing the clone's presence.
            val instanceLabel = Prefs.getHomeRpcInstances()
                .firstOrNull { it.id == instanceId }
                ?.label?.takeIf { it.isNotBlank() }
                ?: if (instanceId == RPC_INSTANCE_MANUAL) getString(R.string.manual_rpc) else instanceId
            finalName = resolveTemplateValue(processor.process(currentTemplateName), instanceLabel)
            finalDetails = resolveTemplateValue(processor.process(currentTemplateDetails), null)
            finalState = resolveTemplateValue(processor.process(currentTemplateState), null)
            finalLargeImage = currentLargeImageStr.toRpcImage()
            finalSmallImage = currentSmallImageStr.toRpcImage()
            finalLargeText = currentLargeTextStr.takeIf { it.isNotBlank() }
            finalSmallText = currentSmallTextStr.takeIf { it.isNotBlank() }
            val timestampsEnabled = manualPref(Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true, instanceId)
            val customTimestamps = timestampsEnabled &&
                manualPref(Prefs.MANUAL_RPC_TIMESTAMP_MODE, "default", instanceId) == "custom"
            finalTimestamps = if (customTimestamps) {
                manualPref(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START, "", instanceId)
                    .toLongOrNull()?.milliseconds?.coerceAtLeast(Duration.ZERO)
            } else null
            finalEndOffset = if (customTimestamps) {
                manualPref(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_END, "", instanceId)
                    .toLongOrNull()?.milliseconds?.coerceAtLeast(Duration.ZERO)
            } else null
            effectivePackageName = null
        }

        val detailsAppName = when {
            currentContextIsMedia -> richMediaInfo.appName
            else -> null
        }?.takeIf { it.isNotBlank() }
        val presenceDetails = if (showAppNameInDetails && detailsAppName != null &&
            !(manualPref(Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE, false, instanceId) && finalDetails == detailsAppName)
        ) {
            listOfNotNull(finalDetails?.takeIf { it.isNotBlank() }, detailsAppName)
                .joinToString(" • ")
        } else {
            finalDetails
        }

        val rpcDataIsEmpty =
            finalName.isNullOrEmpty() && finalDetails.isNullOrEmpty() && finalState.isNullOrEmpty()

        if (rpcDataIsEmpty) {
            if (session.isRpcRunning() == true) {
                session.clearPresence()
                state.lastHadPresence = false
                state.lastSentPresenceKey = null
                state.lastSentTimestamps = null
                state.lastSentEndOffset = null
                state.lastSentKeyWithoutOffsets = null
                notifyIdleIfNeeded(instanceId)
            }
            return
        }

        // The media-RPC payload builder already resolved the exact YouTube track (including
        // the authoritative active queue item id), so prefer it over a fresh title search
        // that can match a different song with the same title.
        val payloadMediaUrl = richMediaInfo?.mediaUrl?.takeIf { isDirectUrl(it) }
        val mediaUrl = if (MediaServiceResolver.isYouTube(richMediaInfo?.packageName) && payloadMediaUrl != null) {
            payloadMediaUrl
        } else {
            rawMediaMetadata?.let {
                metadataResolver.getDirectMediaUrl(it, richMediaInfo?.packageName)
                    ?: metadataResolver.getMediaUrl(it, richMediaInfo?.packageName)
            } ?: payloadMediaUrl
        }
        val songLink = YouTubeResolver.primaryMediaUrl(
            mediaUrl,
            null,
            null,
        )
        // Every clickable slot must carry a valid direct URL for all 40 supported hosts.
        // The payload builder already resolved direct click links for all 40 hosts; reuse
        // those first, then fall back to the track URL and the host's own service URL.
        // Best practice: for hosts with no dedicated resolver and no URL in metadata, the
        // service homepage is the final fallback — never a fabricated search URL and never
        // a per-host HTML scraper (fragile, auth-walled, high maintenance). See MediaClickLinks.
        val serviceUrl = MediaServiceResolver.service(effectivePackageName)?.channelUrl
        val fallbackClickUrl = listOfNotNull(
            songLink,
            mediaUrl,
            richMediaInfo?.detailsUrl,
            richMediaInfo?.mediaUrl,
            richMediaInfo?.albumUrl,
            richMediaInfo?.playlistUrl,
            richMediaInfo?.channelUrl,
            richMediaInfo?.artistUrl,
            serviceUrl,
        ).map { it.trim() }.firstOrNull { isDirectUrl(it) }
        // The details line is the song title, so its click target must be the track itself.
        // Album/playlist/channel/service links belong to the state/large-image slots.
        val detailsUrl = songLink?.takeIf { isDirectUrl(it) }
            ?: mediaUrl?.takeIf { isDirectUrl(it) }
            ?: richMediaInfo?.detailsUrl?.takeIf { isDirectUrl(it) }

        // State text links to the direct channel URL — the same target as the channel icon.
        // Artist URL is only a fallback when no channel URL exists.
        val stateUrl = richMediaInfo?.channelUrl?.takeIf { isDirectUrl(it) }
            ?: richMediaInfo?.stateUrl?.takeIf { isDirectUrl(it) }
            ?: richMediaInfo?.artistUrl?.takeIf { isDirectUrl(it) }
            ?: fallbackClickUrl

        // When the large hover text is an album name, bind the large click link to the
        // direct album URL so the album name text opens the album. The track/video link
        // remains on detailsUrl. Playlist text uses the playlist URL.
        val albumTextUrl = richMediaInfo?.albumUrl?.takeIf { isDirectUrl(it) }
            ?.takeIf { !richMediaInfo.largeTextIsPlaylist && !richMediaInfo.largeText.isNullOrBlank() }
        val playlistTextUrl = richMediaInfo?.playlistUrl?.takeIf { isDirectUrl(it) }
            ?.takeIf { richMediaInfo.largeTextIsPlaylist }
        // Large-image click link: album/playlist text link first, then track/video -> playlist -> album.
        val defaultLargeUrl = listOfNotNull(
            albumTextUrl,
            playlistTextUrl,
            songLink?.takeIf { isDirectUrl(it) },
            mediaUrl?.takeIf { isDirectUrl(it) },
            richMediaInfo?.playlistUrl?.takeIf { isDirectUrl(it) },
            richMediaInfo?.albumUrl?.takeIf { isDirectUrl(it) },
            fallbackClickUrl,
        ).firstOrNull()
        val largeImageOverride = currentLargeImageStr.trim().takeIf { it.isNotBlank() }?.toRpcImage()
        val largeUrlOverride = manualPref(Prefs.MANUAL_RPC_LARGE_URL, "", instanceId)
            .trim().takeIf { it.isNotBlank() && isHttpsUrl(it) }
        // Override wins; an image-only override clears the link so no stale link is inherited.
        val finalLargeUrl = largeUrlOverride
            ?: if (largeImageOverride != null) null else defaultLargeUrl

        if (largeImageOverride != null) {
            finalLargeImage = largeImageOverride
        }
        if (currentSmallImageStr.isNotBlank()) {
            finalSmallImage = currentSmallImageStr.toRpcImage()
        }
        val useButtons = manualPref(Prefs.MANUAL_RPC_USE_BUTTONS, false, instanceId)
        val button1Text = manualPref(Prefs.MANUAL_RPC_BUTTON1_TEXT, "", instanceId)
        val rawButton1Url = manualPref(Prefs.MANUAL_RPC_BUTTON1_URL, "", instanceId).trim(); val button1Url = if (rawButton1Url.isEmpty() || rawButton1Url.contains("youtube.com/results?search_query=")) (songLink ?: mediaUrl ?: rawButton1Url) else rawButton1Url
        val button2Text = manualPref(Prefs.MANUAL_RPC_BUTTON2_TEXT, "", instanceId)
        val button2Url = manualPref(Prefs.MANUAL_RPC_BUTTON2_URL, "", instanceId)
        val useCustomAppId = Prefs[Prefs.scopedKey(Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID, instanceId), false]
        val customAppId = Prefs[Prefs.scopedKey(Prefs.MANUAL_RPC_APPLICATION_ID, instanceId), ""]
        // Guard app-assets keys whenever a non-blank application ID is configured so mismatched app IDs do not show [?].
        val activeCustomAppId = customAppId.trim().takeIf { it.isNotEmpty() }
        val sanitizedLargeImage = sanitizeAppAssetForAppId(finalLargeImage, activeCustomAppId)
        val sanitizedSmallImage = sanitizeAppAssetForAppId(finalSmallImage, activeCustomAppId)
        val effectiveLargeText = if (sanitizedLargeImage != null) finalLargeText else null
        val effectiveSmallText = if (sanitizedSmallImage != null) finalSmallText else null
        finalLargeImage = sanitizedLargeImage
        finalSmallImage = sanitizedSmallImage
        // The click URL was resolved together with the 1-of-3 small-image mode (including
        // explicit overrides) and carried in finalSmallImageChannelUrl. Do not re-derive it
        // from the image here — that would reintroduce stale cross-mode links.
        val smallUrl = if (finalSmallImage == null) null else finalSmallImageChannelUrl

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
        ) != state.lastSentKeyWithoutOffsets
        val timestampToleranceMs = if (hasNonTimestampChange) 1_500L else 15_000L
        val hasTimestampChange = !areOffsetsWithinJitter(state.lastSentTimestamps, finalTimestamps, timestampToleranceMs) ||
            !areOffsetsWithinJitter(state.lastSentEndOffset, finalEndOffset, timestampToleranceMs)
        val hasMeaningfulChange = hasNonTimestampChange || hasTimestampChange
        if (!pacerFor(instanceId).acquireSendSlot(hasMeaningfulChange = hasMeaningfulChange, forceRefresh = forceRefresh)) {
            return
        }

        val resolvedActivityType = currentActivityType.takeIf { it.isNotEmpty() }?.toIntOrNull()
            ?: ActivityTypeResolver.resolve(
                packageName = effectivePackageName,
                isMusicMetadata = richMediaInfo?.isMusicMetadata == true,
                fallback = manualPref(
                    Prefs.CUSTOM_ACTIVITY_TYPE,
                    ActivityTypeResolver.PLAYING,
                    instanceId,
                ),
                useAutomaticDetection = manualPref(Prefs.AUTO_ACTIVITY_TYPE, true, instanceId),
            )

        val presenceName = if (instanceId != RPC_INSTANCE_MANUAL) {
            val cloneLabel = Prefs.getHomeRpcInstances()
                .firstOrNull { it.id == instanceId }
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
        val partyId = manualPref(Prefs.MANUAL_RPC_PARTY_ID, "", instanceId)
        val secretsJoin = manualPref(Prefs.MANUAL_RPC_SECRETS_JOIN, "", instanceId)
        val secretsSpectate = manualPref(Prefs.MANUAL_RPC_SECRETS_SPECTATE, "", instanceId)
        val secretsMatch = manualPref(Prefs.MANUAL_RPC_SECRETS_MATCH, "", instanceId)
        val flagsStr = manualPref(Prefs.MANUAL_RPC_FLAGS, "", instanceId)
        val parentAppId = manualPref(Prefs.MANUAL_RPC_PARENT_APP_ID, "", instanceId)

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
            // With an explicit large-click override, clear the default media URL so
            // KizzyRPC's stream/large-link resolution prefers largeUrl (the override).
            mediaUrl = if (largeUrlOverride != null) null else mediaUrl,
            albumUrl = (richMediaInfo?.albumUrl ?: richMediaInfo?.playlistUrl ?: fallbackClickUrl)?.takeIf { isDirectUrl(it) },
            playlistUrl = richMediaInfo?.playlistUrl?.takeIf { isDirectUrl(it) },
            channelUrl = stateUrl,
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
            instanceId = instanceId,
            session = session,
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
            button1 = session.currentButtons()?.getOrNull(0)?.label.orEmpty(),
            button1link = session.currentButtons()?.getOrNull(0)?.url.orEmpty(),
            button2 = session.currentButtons()?.getOrNull(1)?.label.orEmpty(),
            button2link = session.currentButtons()?.getOrNull(1)?.url.orEmpty(),
            status = resolvedStatus,
            url = currentStreamUrl,
            partyCurrentSize = currentPartyCurrentSize,
            partyMaxSize = currentPartyMaxSize,
        )
        LastPresence.rememberExperimental(rpcConfig)
        rpcManager.setCurrentPresenceConfig(rpcConfig, instanceId)

        val notifTitle = finalName.takeIf { !it.isNullOrEmpty() } ?: getString(R.string.app_name_full)
        val notifText = if (totalDuration > Duration.ZERO) {
            val currentStr = formatDuration(positionDuration)
            val totalStr = formatDuration(totalDuration)
            val label = listOfNotNull(presenceDetails, finalState).joinToString(" · ")
            if (label.isEmpty()) "$currentStr / $totalStr" else "$label ($currentStr / $totalStr)"
        } else {
            val label = listOfNotNull(presenceDetails, finalState).joinToString(" · ")
            if (label.isNotEmpty()) label
            else finalName?.takeIf { it.isNotBlank() }  // show title when no details/state
                ?: getString(R.string.idling_notification)
        }

        postPresenceNotification(
            instanceId = instanceId,
            title = notifTitle,
            contentText = notifText,
            largeImage = finalLargeImage,
            progressMax = totalDuration,
            progress = positionDuration,
            force = hasMeaningfulChange,
        )
    }

    /** True for a usable channel/artist direct link (never a video or search URL). */
    private fun isChannelDirectLink(url: String?): Boolean {
        val clean = url?.trim() ?: return false
        if (!isDirectUrl(clean)) return false
        return if (YouTubeResolver.isYoutubeFamilyUrl(clean)) {
            YouTubeResolver.extractChannelUrl(clean) != null
        } else {
            true
        }
    }

    private suspend fun resolveChannelAvatar(
        richMediaInfo: RichMediaMetadata,
        rawMediaMetadata: MediaMetadata? = null
    ): RpcImage.ExternalImage? {
        // Prefer the avatar of the canonical channel direct link so the small icon always
        // matches its click target, even when the video was uploaded by a different channel.
        val directChannelUrl = listOfNotNull(richMediaInfo.channelUrl, richMediaInfo.artistUrl)
            .firstOrNull { isChannelDirectLink(it) }
        if (directChannelUrl != null) {
            withContext(Dispatchers.IO) {
                YouTubeResolver.lookupChannelAvatarByChannelUrl(directChannelUrl)
            }?.trim()?.takeIf { it.isNotEmpty() }?.let { return RpcImage.ExternalImage(it) }
        }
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
        // Each instance owns its media-data flag. Never clear every instance based on
        // the focus instance's toggle — that let a UI focus change hijack sibling clones.
        useMediaRpc = manualPref(Prefs.MANUAL_RPC_USE_MEDIA_RPC, useMediaRpc)
        logger.d(TAG, "Active media sessions changed (isEvent=$isEvent)")

        syncMediaSessionCallbacks(mediaSessions)

        if (isOtherMediaRpcActive()) return

        launchPresenceUpdate {
            if (isOtherMediaRpcActive()) return@launchPresenceUpdate
            val richMediaData = fetchPlayingMediaWithRetry()
            if (richMediaData.appName != null && !isOtherMediaRpcActive()) {
                updatePresenceAcrossInstances(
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
            if (isOtherMediaRpcActive()) return

            launchPresenceUpdate {
                delay(METADATA_CALLBACK_DEBOUNCE)
                val richMediaData = withContext(Dispatchers.IO) {
                    getCurrentPlayingMediaAll.invoke()
                }
                if (richMediaData.appName != null) {
                    val freshController = try {
                        mediaSessionManager
                            .getActiveSessions(ComponentName(this@ManualRpcService, NotificationListener::class.java))
                            .firstOrNull { it.packageName == richMediaData.packageName }
                    } catch (_: SecurityException) {
                        null
                    }
                    updatePresenceAcrossInstances(
                        richMediaInfo = richMediaData,
                        rawMediaMetadata = freshController?.metadata,
                        forceRefresh = false,
                    )
                    } else {
                    updatePresenceAcrossInstances(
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
                    updatePresenceAcrossInstances(
                        appInfo = null,
                        richMediaInfo = null,
                        rawMediaMetadata = null,
                        forceRefresh = true
                    )
                }
        }
    }

    private fun resolveTimestamps(contextTimestamps: Duration?, instanceId: String): Duration? {
        if (!manualPref(Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS, true, instanceId)) return null
        val sanitizedContext = contextTimestamps?.coerceAtLeast(Duration.ZERO)
        return when (manualPref(Prefs.MANUAL_RPC_TIMESTAMP_MODE, "default", instanceId)) {
            "current" -> sanitizedContext
            "custom" -> {
                manualPref(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START, "", instanceId)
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
        val trimmed = url.trim()
        // Only HTTP(S) links are valid click targets; drop malformed/non-web values before
        // they reach the presence payload.
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) return false
        val lower = trimmed.lowercase()
        // YouTube family links must point to a concrete video/channel/playlist, never a
        // bare homepage or a fabricated youtu.be/<artist-name> link.
        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed) &&
            YouTubeResolver.toRpcUrl(trimmed) == null &&
            !lower.contains("/browse/")
        ) return false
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

    /**
     * Click links (large/small/state URLs) must be ordinary `https://` URLs — never an
     * `mp:` asset key. The raw link is kept verbatim; only the scheme is validated here.
     */
    private fun isHttpsUrl(url: String?): Boolean =
        url?.trim()?.let { it.toUri().scheme == "https" } == true

    private fun resolveTemplateValue(result: String?, fallback: String?): String? {
        val resolved = result?.trim()
        if (resolved == null || resolved.isEmpty() || resolved.startsWith("{")) {
            return fallback
        }
        return resolved
    }

    override fun onDestroy() {
        // Snapshot every active id and clear mutable focus/dedup state under the lock so
        // no in-flight fan-out mutates maps during teardown.
        val targets: List<String>
        synchronized(serviceStateLock) {
            targets = (targetInstances() + manualCloneInstanceIds + listOfNotNull(focusedInstanceId))
                .distinct()
            manualCloneInstanceIds.clear()
            instancePresenceStates.clear()
            // Unbounded clone churn must not leak per-instance pacing/notification state.
            instancePacers.clear()
            cloneNotificationUpdateMs.clear()
            cloneNotificationSignature.clear()
            focusedInstanceId = RPC_INSTANCE_MANUAL
            stateStore.clear()
        }

        // Cancel background fan-out/media coroutines before closing transports.
        stopPeriodicRefresh()
        presenceUpdateJob?.cancel()
        presenceUpdateJob = null
        serviceScope.coroutineContext.cancelChildren()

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

        // Close every session (not just kizzyRPC) with per-instance error isolation.
        targets.forEach { id ->
            runCatching { CloneNotificationHelper.cancel(notificationManager, id) }
                .onFailure { e -> logger.e(TAG, "Failed cancel notification for $id: ${e.message}") }
            closeSessionSafely(id)
        }
        runCatching {
            rpcManager.stopAllInstancesOfType(RpcManager.RpcType.ManualRpc)
            multiRpc.stopSession(ManualRpcSlot.ID)
        }.onFailure { e -> logger.e(TAG, "Failed stopping Manual RPC sessions: ${e.message}") }

        val manualStillEnabled = RpcManager.RpcType.ManualRpc in rpcManager.activeRpc.value
        if (!explicitStop && manualStillEnabled) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun isMediaRpcRunning(): Boolean = false
    override suspend fun pauseMediaRpcForPause() {}
    override suspend fun resumeMediaRpcAfterPause() {}
    override fun isManualRpcRunning(): Boolean =
        multiRpc.activeSlots().contains(ManualRpcSlot.ID)

    override suspend fun pauseManualRpcForMedia() {
        stopPeriodicRefresh()
        val targets = synchronized(serviceStateLock) { targetInstances() }
        targets.forEach { id ->
            runCatching { sessionFor(id)?.clearPresence() }
                .onFailure { e -> if (e is CancellationException) throw e }
        }
        try {
            notificationManager.cancel(Constants.NOTIFICATION_ID_MANUAL_RPC)
        } catch (_: Exception) {
        }
    }

    override suspend fun resumeManualRpcAfterMedia() {
        startPeriodicRefresh()
        val targets = synchronized(serviceStateLock) { targetInstances() }
        targets.forEach { id ->
            runCatching { sessionFor(id)?.build(forceRefresh = true, priority = 1) }
                .onFailure { e -> if (e is CancellationException) throw e }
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

    companion object {
        /** Intent action aliases for [ManualRpcRepository] and tests. */
        const val ACTION_ADD_INSTANCE = Constants.ACTION_ADD_INSTANCE
        const val ACTION_REMOVE_INSTANCE = Constants.ACTION_REMOVE_INSTANCE
        const val ACTION_RESTART_SERVICE = Constants.ACTION_RESTART_SERVICE
        const val EXTRA_INSTANCE_ID = Constants.EXTRA_INSTANCE_ID
    }
}
