package com.himyjan.kizzy.feature_rpc_base.services

import java.util.concurrent.ConcurrentHashMap

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.PowerManager.WakeLock
import android.os.Process
import android.os.Trace
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.himyjan.kizzy.data.get_current_data.app.GetCurrentlyRunningApp
import com.himyjan.kizzy.data.get_current_data.media.GetCurrentPlayingMedia
import com.himyjan.kizzy.data.get_current_data.media.MetadataResolver
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.data.rpc.DynamicActivityDetectionEngine
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MediaServiceResolver
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.data.utils.toUrlString
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.model.rpc.RpcButtons
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.enhanced.rpc.pause.MediaPauseBridge
import com.himyjan.kizzy.enhanced.rpc.pause.PauseRpcHostRegistry
import com.himyjan.kizzy.enhanced.rpc.pause.RpcTargetHost
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.BuildConfig
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.security.KizzyStateRepository
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LASTFM_API_KEY
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LASTFM_SECRET
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LIBREFM_API_KEY
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LIBREFM_SECRET
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFMandLibreFM
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFMandLibreFMApiClient
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFmException
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LibreFMandLibreFM
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.ListenBrainz
import com.himyjan.kizzy.preference.WidgetConfig
import com.himyjan.kizzy.preference.WidgetPatchRequest
import com.himyjan.kizzy.data.rpc.widget.WidgetUpdater
import com.himyjan.kizzy.data.rpc.widget.WidgetUpdateResult
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.Prefs.ENABLE_PROFILE_WIDGETS
import com.himyjan.kizzy.preference.Prefs.MEDIA_RPC_ARTIST_LINK
import com.himyjan.kizzy.preference.Prefs.MEDIA_RPC_ENABLE_TIMESTAMPS
import com.himyjan.kizzy.preference.Prefs.MEDIA_RPC_MEDIA_BUTTON
import com.himyjan.kizzy.preference.Prefs.TOKEN
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import com.himyjan.kizzy.preference.WidgetPrefs
import com.himyjan.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import io.ktor.client.HttpClient
import jakarta.inject.Inject
import java.util.Locale
import kotlinx.serialization.json.JsonPrimitive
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

private const val MEDIA_RPC = "MediaRPC"
private val MIN_RPC_INTERVAL: Duration = 500.milliseconds
private val MAX_RPC_IDLE_INTERVAL: Duration = 14_500.milliseconds
private val NOTIFICATION_UPDATE_MIN_INTERVAL: Duration = 1.seconds
private val TIMELINE_JUMP_TOLERANCE: Duration = 3.seconds
private val WAKELOCK_LEASE_DURATION: Duration = 10.seconds
private val SCROBBLE_RETRY_BACKOFF: Duration = 60.seconds
private val SESSION_CHANGE_DEBOUNCE: Duration = 300.milliseconds
private val SESSION_APPLY_DELAY: Duration = 250.milliseconds
private val PLAYBACK_STATE_DEBOUNCE: Duration = 100.milliseconds
private val METADATA_STATE_DEBOUNCE: Duration = 150.milliseconds
private val APP_DETECTION_POLL_INTERVAL: Duration = 2.seconds
private val MIN_SCROBBLE_TRACK_DURATION: Duration = 30.seconds
private val MAX_SCROBBLE_THRESHOLD: Duration = 240.seconds
private val rpcButtonsJson = Json { ignoreUnknownKeys = true }

/**
 * Foreground service publishing Discord Rich Presence for active media playback,
 * priority foreground apps, and scrobble targets (Last.fm, Libre.fm, ListenBrainz).
 */
@AndroidEntryPoint
class MediaRpcService : Service(), RpcTargetHost {

    @Inject lateinit var multiRpc: MultiRpcManager
    @Inject lateinit var getCurrentPlayingMedia: GetCurrentPlayingMedia
    @Inject lateinit var logger: Logger
    @Inject lateinit var stateRepository: KizzyStateRepository
    @Inject lateinit var metadataResolver: MetadataResolver
    @Inject lateinit var kizzyRepository: KizzyRepository
    @Inject lateinit var getCurrentlyRunningApp: GetCurrentlyRunningApp
    @Inject lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine
    @Inject lateinit var rpcManager: RpcManager
    @Inject lateinit var notificationManager: NotificationManager
    @Inject lateinit var widgetHttpClient: HttpClient

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)
    /** Dedicated coroutine scope for widget PATCH updates so widget failures never block RPC. */
    private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var kizzyRPC: KizzyRPC? = null
    private var currentInstanceId: String? = null
    private lateinit var mediaPauseBridge: MediaPauseBridge
    private val activeInstanceIds = LinkedHashSet<String>()

    private var wakeLock: WakeLock? = null
    private var usageAccessWarned = false
    private lateinit var widgetUpdater: WidgetUpdater

    private var activeScrobbleTrack: String? = null
    private var lastFmScrobbledIdentity: String? = null
    private var listenBrainzScrobbledIdentity: String? = null
    private var lastFmNowPlayingIdentity: String? = null
    private var listenBrainzNowPlayingIdentity: String? = null
    private var lastFmScrobbleInFlight: String? = null
    private var listenBrainzScrobbleInFlight: String? = null
    private var lastFmTrackStartTimestamp: Long = 0
    private var lastFmScrobbleRetryAfter: Long = 0
    private var listenBrainzScrobbleRetryAfter: Long = 0
    private var lastFmNowPlayingInFlight: String? = null
    private var listenBrainzNowPlayingInFlight: String? = null
    private var lastFmNowPlayingRetryAfter: Long = 0
    private var listenBrainzNowPlayingRetryAfter: Long = 0
    private var listenBrainzMissingTokenLogged = false
    private var libreFmScrobbledIdentity: String? = null
    private var libreFmNowPlayingIdentity: String? = null
    private var libreFmScrobbleInFlight: String? = null
    private var libreFmNowPlayingInFlight: String? = null
    private var libreFmScrobbleRetryAfter: Long = 0
    private var libreFmNowPlayingRetryAfter: Long = 0

    private val lastFmAuth = LastFmAuthState(
        name = "LastFM",
        client = LastFMandLibreFM,
        enabledPreference = Prefs.LASTFM_ENABLED,
        apiKeyPreference = Prefs.LASTFM_API_KEY,
        secretPreference = Prefs.LASTFM_SECRET,
        usernamePreference = Prefs.LASTFM_USERNAME,
        passwordPreference = Prefs.LASTFM_PASSWORD,
        sessionKeyPreference = Prefs.LASTFM_SESSION_KEY,
    )
    private val libreFmAuth = LastFmAuthState(
        name = "LibreFM",
        client = LibreFMandLibreFM,
        enabledPreference = Prefs.LIBREFM_ENABLED,
        apiKeyPreference = Prefs.LIBREFM_API_KEY,
        secretPreference = Prefs.LIBREFM_SECRET,
        usernamePreference = Prefs.LIBREFM_USERNAME,
        passwordPreference = Prefs.LIBREFM_PASSWORD,
        sessionKeyPreference = Prefs.LIBREFM_SESSION_KEY,
    )

    private data class LastFmAuthState(
        val name: String,
        val client: LastFMandLibreFMApiClient,
        val enabledPreference: String,
        val apiKeyPreference: String = "",
        val secretPreference: String = "",
        val usernamePreference: String,
        val passwordPreference: String,
        val sessionKeyPreference: String,
        var retryAfter: Long = 0,
        var missingConfigLogged: Boolean = false,
        val mutex: Mutex = Mutex(),
    )

    private var isPaused = false
    private var explicitStop = false

    private fun readInstanceBool(instanceId: String?, prefKey: String, default: Boolean): Boolean =
        if (instanceId == null || instanceId == RPC_INSTANCE_MEDIA) {
            Prefs[prefKey, default]
        } else {
            Prefs[Prefs.scopedKey(prefKey, instanceId), default]
        }

    private fun readInstanceInt(instanceId: String?, prefKey: String, default: Int): Int =
        if (instanceId == null || instanceId == RPC_INSTANCE_MEDIA) {
            Prefs[prefKey, default]
        } else {
            Prefs[Prefs.scopedKey(prefKey, instanceId), default]
        }

    private fun targetInstances(): List<String?> {
        val tracked = activeInstanceIds.map { id -> if (id == RPC_INSTANCE_MEDIA) null else id }
        return if (tracked.isEmpty()) listOf(currentInstanceId) else tracked
    }

    private suspend fun withWakeLock(block: suspend () -> Unit) {
        val lock = wakeLock
        val acquired = if (lock != null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    lock.acquire(WAKELOCK_LEASE_DURATION.inWholeMilliseconds)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        } else {
            false
        }
        try {
            block()
        } finally {
            if (acquired && lock != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        if (lock.isHeld) lock.release()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private var currentPackageName: String? = null
    private var lastKnownTrackTitle: String? = null
    private var lastKnownTrackArtist: String? = null

    private var lastSentName: String? = null
    private var lastSentDetails: String? = null
    private var lastSentState: String? = null
    private var lastSentStartOffset: Duration? = null
    private var lastSentStopOffset: Duration? = null
    private var lastSentLargeImageUrl: String? = null
    private var lastRawLargeImage: RpcImage? = null
    private val lastExtraInstanceMedia = mutableMapOf<String?, CommonRpc>()
    private var lastSentSmallImageUrl: String? = null
    private var lastSentPackageName: String? = null
    private var lastPresenceUpdateTime: Long = 0L
    private data class DispatchedPresenceSnapshot(
        val name: String,
        val type: Int,
        val details: String?,
        val state: String?,
        val largeImage: String?,
        val smallImage: String?,
        val largeText: String?,
        val smallText: String?,
        val startMs: Long?,
        val endMs: Long?,
        val enableTimestamps: Boolean,
        val dispatchedAtMs: Long,
    )
    // Thread-safe map of last sent snapshots per RPC instance key so bursts are deduplicated without cross-thread races.
    private val lastDispatchedByInstance = ConcurrentHashMap<String, DispatchedPresenceSnapshot>()

    // Set when a session closes/clears/rebinds so the next reopened presence update bypasses burst/pacer suppression.
    @Volatile
    private var pendingReopenForceRefresh = false

    /**
     * Clears cached presence snapshots so closing and reopening a session with identical
     * track metadata is not treated as a duplicate burst or unchanged idle update.
     */
    private fun clearDispatchedSnapshots(instanceId: String? = null) {
        if (instanceId != null) {
            lastDispatchedByInstance.entries.removeIf { (key, _) -> key.startsWith("$instanceId:") || key == instanceId }
        } else {
            lastDispatchedByInstance.clear()
        }
    }

    private var nullSessionRetryJob: Job? = null

    private var detectedAppPackage: String? = null
    private var detectedAppStartMs: Long? = null
    private var activeAppOverride: Boolean = false

    private val rpcPacer = RpcPacer(
        minIntervalMs = MIN_RPC_INTERVAL.inWholeMilliseconds,
        maxIdleIntervalMs = MAX_RPC_IDLE_INTERVAL.inWholeMilliseconds,
        debugTag = MEDIA_RPC,
    )

    private var lastNotificationUpdateTime: Long = 0L
    private var lastNotificationSignature: String? = null
    private var lastPlaybackStateCode: Int? = null
    private var lastMetadataSignature: String? = null
    private var lastMetadataAlbum: String? = null

    private val presenceUpdateMutex = Mutex()
    private var timelineJob: Job? = null
    private var appDetectionJob: Job? = null
    private var sessionDebounceJob: Job? = null
    private var sessionApplyJob: Job? = null
    private var callbackDebounceJob: Job? = null
    private var pendingCallbackForceRefresh: Boolean = false

    private fun scheduleDebouncedPresenceUpdate(
        delayDuration: Duration,
        forceRefresh: Boolean,
        alsoUpdatePauseButton: Boolean = false,
    ) {
        pendingCallbackForceRefresh = pendingCallbackForceRefresh || forceRefresh
        callbackDebounceJob?.cancel()
        callbackDebounceJob = serviceScope.launch {
            delay(delayDuration)
            val shouldForce = pendingCallbackForceRefresh
            pendingCallbackForceRefresh = false
            updatePresence(forceRefresh = shouldForce)
            if (alsoUpdatePauseButton) {
                updateNotificationPauseButton(force = true)
            }
        }
    }

    private val sessionImageCache = MediaSessionImageCache()
    private lateinit var mediaSessionManager: MediaSessionManager

    private val activeSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { sessions ->
            activeSessionsListener(sessions)
        }

    private var currentMediaController: MediaController? = null
    private val mediaControllersByToken = mutableMapOf<String, MediaController>()
    private val mediaControllerCallbacks = mutableMapOf<String, MediaController.Callback>()
    private var currentMediaTitle: String? = null
    private var currentMediaArtist: String? = null
    private var currentMediaCoverArt: Bitmap? = null
    private var currentMediaProgressSec: Int = 0
    private var currentMediaDurationSec: Int = 0
    private var currentMediaPositionMs: Long = 0
    private var lastSentProgressSec: Int = -1

    private fun syncMediaSessionCallbacks(mediaSessions: List<MediaController>?) {
        val controllers = mediaSessions.orEmpty().associateBy { "${it.packageName}:${it.sessionToken.hashCode()}" }
        for (k in mediaControllersByToken.keys - controllers.keys) { mediaControllerCallbacks.remove(k)?.let { cb -> mediaControllersByToken[k]?.unregisterCallback(cb) }; mediaControllersByToken.remove(k) }
        for ((k, c) in controllers) { if (!mediaControllersByToken.containsKey(k)) { val cb = createMediaControllerCallback(c); mediaControllersByToken[k] = c; mediaControllerCallbacks[k] = cb; c.registerCallback(cb) } }
    }

    private fun clearAllMediaSessionCallbacks() {
        mediaControllersByToken.forEach { (k, c) -> mediaControllerCallbacks[k]?.let { cb -> c.unregisterCallback(cb) } }
        mediaControllersByToken.clear(); mediaControllerCallbacks.clear(); currentMediaController = null
    }

    private fun createMediaControllerCallback(boundController: MediaController? = null): MediaController.Callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            super.onPlaybackStateChanged(state)
            mediaPauseBridge.onPlaybackStateChanged(state)

            val stateCode = state?.state
            if (stateCode == lastPlaybackStateCode) return
            lastPlaybackStateCode = stateCode

            val newPaused = when (stateCode) {
                PlaybackState.STATE_PLAYING,
                PlaybackState.STATE_BUFFERING,
                PlaybackState.STATE_CONNECTING -> false
                else -> true
            }
            val pausedChanged = isPaused != newPaused
            if (pausedChanged) {
                isPaused = newPaused
                stateRepository.setPaused(isPaused)
                logger.d(MEDIA_RPC, "Playback state changed: paused=$isPaused")
                updateNotificationPauseButton(force = true)
            }

            scheduleDebouncedPresenceUpdate(
                delayDuration = PLAYBACK_STATE_DEBOUNCE,
                forceRefresh = pausedChanged,
            )
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            super.onMetadataChanged(metadata)

            val signature = buildString {
                append(metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)).append('|')
                append(metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)).append('|')
                append(metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)).append('|')
                append(metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)).append('|')
                append(metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)).append('|')
                append(metadata?.getString(MediaMetadata.METADATA_KEY_ART_URI))
            }
            if (signature == lastMetadataSignature) {
                logger.d(MEDIA_RPC, "Metadata unchanged, skipping redundant update")
                return
            }
            lastMetadataSignature = signature

            val newTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            val newArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            val newAlbum = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)
            val trackChanged = newTitle != currentMediaTitle ||
                newArtist != currentMediaArtist ||
                newAlbum != lastMetadataAlbum

            lastMetadataAlbum = newAlbum
            currentMediaTitle = newTitle
            currentMediaArtist = newArtist

            scheduleDebouncedPresenceUpdate(
                delayDuration = METADATA_STATE_DEBOUNCE,
                forceRefresh = trackChanged,
                alsoUpdatePauseButton = true,
            )
        }

        override fun onSessionDestroyed() {
            super.onSessionDestroyed()
            val key = boundController?.let { "${it.packageName}:${it.sessionToken.hashCode()}" }
            if (key != null) { mediaControllerCallbacks.remove(key)?.let { cb -> mediaControllersByToken[key]?.unregisterCallback(cb) }; mediaControllersByToken.remove(key) }
            if (currentMediaController == boundController) { currentMediaController = null }
            mediaPauseBridge.onSessionDestroyed()

            callbackDebounceJob?.cancel()
            pendingReopenForceRefresh = true
            clearDispatchedSnapshots()
            callbackDebounceJob = serviceScope.launch {
                updatePresence(forceRefresh = true)
            }
        }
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
        activeAppOverride = false
    }

    private suspend fun tryPublishPriorityAppActivity(forceRefresh: Boolean): Boolean {
        if (!hasUsageAccess()) {
            if (activeAppOverride) {
                clearDetectedAppTimestamp()
            }
            return false
        }

        if (!readInstanceBool(currentInstanceId, Prefs.MEDIA_RPC_USE_APPS_RPC, false)) {
            if (activeAppOverride) {
                clearDetectedAppTimestamp()
            }
            return false
        }

        val runningApp = withContext(Dispatchers.IO) {
            getCurrentlyRunningApp()
        }
        if (runningApp.name.isEmpty() || runningApp.packageName in AppDetectionRpcService.EXCLUDED_APPS) {
            if (activeAppOverride) {
                clearDetectedAppTimestamp()
                return true
            }
            return false
        }

        val (isGameApp, isAiApp, enabledApps, cloneLabel) = withContext(Dispatchers.IO) {
            val game = dynamicActivityDetectionEngine.identifyGame(runningApp.packageName) != null
            val ai = dynamicActivityDetectionEngine.identifyAiApp(runningApp.packageName) != null
            val apps = runCatching {
                Json.decodeFromString<List<String>>(Prefs[Prefs.ENABLED_APPS, "[]"])
            }.getOrDefault(emptyList())
            val label = if (currentInstanceId != null && currentInstanceId != RPC_INSTANCE_MEDIA) {
                Prefs.getHomeRpcInstances()
                    .firstOrNull { it.id == currentInstanceId }
                    ?.label
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            Quad(game, ai, apps, label)
        }

        val shouldShow = isGameApp || isAiApp || runningApp.packageName in enabledApps
        if (!shouldShow) {
            if (activeAppOverride) {
                clearDetectedAppTimestamp()
                return true
            }
            return false
        }

        val nowMs = System.currentTimeMillis()
        val appChanged = runningApp.packageName != detectedAppPackage || !activeAppOverride
        activeAppOverride = true
        val appLabel = runningApp.name.takeIf { it.isNotBlank() } ?: runningApp.packageName
        val activityType = ActivityTypeResolver.resolve(
            packageName = runningApp.packageName,
            fallback = ActivityTypeResolver.PLAYING,
        )
        val activityLabel = ActivityTypeResolver.activityTypeLabel(activityType)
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
        val startMs = resolveAppStartTimestamp(runningApp.packageName)
        val elapsedOffset: Duration = (nowMs - startMs).coerceAtLeast(0L).milliseconds

        val presenceName = if (cloneLabel != null && !appLabel.contains(cloneLabel)) {
            "$activityLabel $appLabel • $cloneLabel"
        } else {
            "$activityLabel $appLabel"
        }

        if (rpcPacer.acquireSendSlot(hasMeaningfulChange = appChanged, forceRefresh = forceRefresh || appChanged)) {
            kizzyRPC?.apply {
                setName(presenceName)
                setDetails(details)
                setState(state)
                setStartOffsetMs(elapsedOffset.inWholeMilliseconds)
                setStatus(Prefs[Prefs.CUSTOM_ACTIVITY_STATUS, "online"])
                setLargeImage(runningApp.largeImage)
                clearButtons()
            }
            // Force refresh on session reopen/rebind so priority app activity is not dropped downstream.
            val prioForceRefresh = forceRefresh || pendingReopenForceRefresh
            kizzyRPC?.updateRPC(
                CommonRpc(
                    name = presenceName,
                    type = ActivityTypeResolver.resolve(
                        packageName = runningApp.packageName,
                        fallback = Prefs[Prefs.CUSTOM_ACTIVITY_TYPE, ActivityTypeResolver.PLAYING],
                        useAutomaticDetection = Prefs[Prefs.AUTO_ACTIVITY_TYPE, true],
                    ),
                    details = details,
                    state = state,
                    largeImage = runningApp.largeImage,
                    startOffset = elapsedOffset,
                    packageName = runningApp.packageName,
                    appPackage = runningApp.packageName,
                ),
                enableTimestamps = readInstanceBool(currentInstanceId, MEDIA_RPC_ENABLE_TIMESTAMPS, true),
                forceRefresh = prioForceRefresh,
            )
            if (prioForceRefresh) pendingReopenForceRefresh = false
        }
        return true
    }

    @Suppress("DEPRECATION")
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
                MEDIA_RPC,
                "Usage Access permission not granted - app detection will not work. " +
                    "Grant it in Settings > Apps > Kizzy > Usage access.",
            )
        }
        return granted
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                Constants.NOTIFICATION_CHANNEL_ID,
                "Kizzy Media RPC",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Media Rich Presence notification channel"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()

        if (!BuildConfig.ENABLE_USAGE_ACCESS) {
            logger.w(
                MEDIA_RPC,
                "ENABLE_USAGE_ACCESS is false — Media RPC running without Usage Access. " +
                    "App detection via PACKAGE_USAGE_STATS will be skipped; " +
                    "media session polling via Notification Listener is unaffected.",
            )
        }

        activeInstanceIds.add(RPC_INSTANCE_MEDIA)
        mediaPauseBridge = MediaPauseBridge(applicationContext)
        AppUtils.registerRpcService(this)
        PauseRpcHostRegistry.register(this)
        MediaSessionImageCache.register(sessionImageCache)
        createNotificationChannel()
        setupWakeLock()

        val basicNotification = NotificationCompat.Builder(
            this,
            Constants.NOTIFICATION_CHANNEL_ID,
        )
            .setSmallIcon(R.drawable.ic_media_rpc)
            .setContentTitle("Rich Presence Active")
            .setContentText("Starting...")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    Constants.NOTIFICATION_ID_MEDIA_RPC,
                    basicNotification,
                    FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(
                    Constants.NOTIFICATION_ID_MEDIA_RPC,
                    basicNotification,
                )
            }
        } catch (e: Exception) {
            logger.e(MEDIA_RPC, "Failed to start foreground for MediaRpcService: ${e.message}")
        }

        widgetUpdater = WidgetUpdater(widgetHttpClient)

        val token = Prefs[TOKEN, ""]
        if (token.isBlank()) {
            logger.d(MEDIA_RPC, "onCreate: token currently empty, waiting for refreshFromPrefs()")
        }
        Prefs[Prefs.MEDIA_RPC_ENABLED] = true
        Prefs[Prefs.ACTIVE_RPC_TYPE] = RpcManager.RpcType.MediaRpc.name

        mediaSessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        try {
            mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            mediaSessionManager.addOnActiveSessionsChangedListener(
                activeSessionsChangedListener,
                ComponentName(this, NotificationListener::class.java),
            )
        } catch (e: SecurityException) {
            logger.w(MEDIA_RPC, "No notification access for active media sessions: ${e.message}")
        }

        val sessions: List<MediaController> = try {
            mediaSessionManager.getActiveSessions(ComponentName(this, NotificationListener::class.java))
        } catch (_: SecurityException) {
            emptyList()
        }
        activeSessionsListener(sessions, isEvent = false)

        // Rebind the cached session when MultiRpcManager creates a fresh transport so
        // presence keeps flowing after switching login method (OAuth2/Gateway/local IPC).
        serviceScope.launch {
            multiRpc.sessionGeneration.collect { generation ->
                if (generation == 0) return@collect
                // Clear stale cached reference on method switch so dispatch lazily creates the new transport session.
                val rebound = multiRpc.sessionWithoutBuiltIn("1")
                if (rebound !== kizzyRPC) {
                    kizzyRPC = rebound
                    clearDispatchedSnapshots()
                    pendingReopenForceRefresh = true
                    if (rebound != null) {
                        logger.d(MEDIA_RPC, "Rebound Media RPC to new transport session")
                    }
                }
                serviceScope.launch { withWakeLock { updatePresence(forceRefresh = true) } }
            }
        }
    }

    private fun startTimelineUpdates() {
        stopTimelineUpdates()
        timelineJob = serviceScope.launch {
            while (isActive) {
                delay(MAX_RPC_IDLE_INTERVAL)
                if (!isPaused && kizzyRPC?.isRpcRunning() == true) {
                    withWakeLock {
                        updatePresence(forceRefresh = false)
                    }
                }
            }
        }
    }

    private fun stopTimelineUpdates() {
        timelineJob?.cancel()
        timelineJob = null
    }

    private fun startAppDetectionCoroutine() {
        if (appDetectionJob?.isActive == true) return

        val useAppsRpc = readInstanceBool(currentInstanceId, Prefs.MEDIA_RPC_USE_APPS_RPC, false)
        if (!useAppsRpc) {
            logger.d(MEDIA_RPC, "App detection disabled; not starting polling loop")
            return
        }
        logger.d(MEDIA_RPC, "Starting app detection coroutine")

        appDetectionJob = serviceScope.launch {
            val ownJob = coroutineContext[Job]
            try {
                while (isActive) {
                    try {
                        if (!readInstanceBool(currentInstanceId, Prefs.MEDIA_RPC_USE_APPS_RPC, false)) {
                            logger.d(MEDIA_RPC, "App detection disabled; stopping polling loop")
                            break
                        }

                        val hadOverride = activeAppOverride
                        val overrideApplied = tryPublishPriorityAppActivity(forceRefresh = false)
                        if (hadOverride && !overrideApplied) {
                            updatePresence(forceRefresh = true)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.e(MEDIA_RPC, "App detection cycle failed: ${e.message}")
                    }
                    delay(APP_DETECTION_POLL_INTERVAL)
                }
            } finally {
                if (appDetectionJob === ownJob) appDetectionJob = null
            }
        }
    }

    private fun stopAppDetectionCoroutine() {
        appDetectionJob?.cancel()
        appDetectionJob = null
        clearDetectedAppTimestamp()
    }

    private suspend fun updatePresence(forceRefresh: Boolean = false) {
        presenceUpdateMutex.withLock {
            updatePresenceLocked(forceRefresh)
        }
    }

    private suspend fun ensureLastFmCompatibleSession(auth: LastFmAuthState): Boolean =
        auth.mutex.withLock {
            if (!Prefs[auth.enabledPreference, false]) return@withLock false

            val configuredKey = Prefs[auth.apiKeyPreference, ""]
            val configuredSecret = Prefs[auth.secretPreference, ""]
            val defaultKey = when (auth.client::class.simpleName) {
                "LastFM" -> DEFAULT_LASTFM_API_KEY
                "LibreFM" -> DEFAULT_LIBREFM_API_KEY
                else -> ""
            }
            val defaultSecret = when (auth.client::class.simpleName) {
                "LastFM" -> DEFAULT_LASTFM_SECRET
                "LibreFM" -> DEFAULT_LIBREFM_SECRET
                else -> ""
            }
            val apiKey = configuredKey.takeIf { it.isNotBlank() } ?: defaultKey
            val apiSecret = configuredSecret.takeIf { it.isNotBlank() } ?: defaultSecret
            if (apiKey.isBlank() || apiSecret.isBlank()) {
                auth.client.sessionKey = null
                if (!auth.missingConfigLogged) {
                    logger.w(auth.name, "Scrobbling is enabled, but API key or secret is not configured")
                    auth.missingConfigLogged = true
                }
                return@withLock false
            }

            auth.missingConfigLogged = false
            auth.client.init(apiKey, apiSecret)
            val savedSessionKey = Prefs[auth.sessionKeyPreference, ""]
            if (savedSessionKey.isNotBlank()) {
                auth.client.sessionKey = savedSessionKey
                return@withLock true
            }
            auth.client.sessionKey = null

            val now = System.currentTimeMillis()
            if (now < auth.retryAfter) return@withLock false

            val username = Prefs[auth.usernamePreference, ""]
            val password = Prefs[auth.passwordPreference, ""]
            if (username.isBlank() || password.isBlank()) {
                logger.w(auth.name, "Scrobbling is enabled, but username or password is missing")
                auth.retryAfter = now + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                return@withLock false
            }

            val session = try {
                withContext(Dispatchers.IO) {
                    auth.client.getMobileSession(username, password)
                }
            } catch (e: LastFmException) {
                logger.e(auth.name, "Authentication failed: ${e.message}")
                null
            }
            if (session == null) {
                logger.w(auth.name, "Could not obtain a scrobbling session; retrying in one minute")
                auth.retryAfter = now + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                return@withLock false
            }

            auth.client.sessionKey = session.key
            Prefs[auth.sessionKeyPreference] = session.key
            auth.retryAfter = 0
            true
        }

    private suspend fun invalidateLastFmCompatibleSessionIfRejected(
        auth: LastFmAuthState,
        error: Exception,
    ): Boolean {
        if ((error as? LastFmException)?.code != 9) return false
        auth.mutex.withLock {
            auth.client.sessionKey = null
            Prefs[auth.sessionKeyPreference] = ""
            auth.retryAfter = 0
        }
        return true
    }

    private fun updateScrobblers(playingMedia: CommonRpc) {
        val metadata = currentMediaController
            ?.takeIf { it.packageName == playingMedia.appPackage }
            ?.metadata
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(playingMedia.name, playingMedia.details)
                .firstOrNull { it.isNotBlank() && it != playingMedia.appName }
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val artist = metadata?.let { metadataResolver.getArtistOrAuthor(it) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: playingMedia.state?.trim()?.takeIf { it.isNotEmpty() }
        if (title == null || artist == null) return

        val identity = "$artist\u001f$title"
        val nowMs = System.currentTimeMillis()
        val nowDuration: Duration = nowMs.milliseconds
        val playbackState = currentMediaController?.playbackState
        val playbackStateCode = playbackState?.state ?: playingMedia.playbackState
        val isPlaying = !isPaused &&
            (playbackStateCode == PlaybackState.STATE_PLAYING ||
                (playbackStateCode == null && playingMedia.startOffset != null))
        val metadataDuration: Duration = (metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
            .takeIf { it > 0L }
            ?.milliseconds
            ?: Duration.ZERO
        val trackedDuration: Duration = currentMediaDurationSec.seconds
        val trackDuration: Duration = maxOf(trackedDuration, metadataDuration)
        val timelineStartOffset: Duration? = playingMedia.startOffset?.coerceAtLeast(Duration.ZERO)
        val reportedPosition: Duration = (playbackState?.position ?: 0L)
            .takeIf { it > 0L }
            ?.milliseconds
            ?: Duration.ZERO

        if (activeScrobbleTrack != identity) {
            activeScrobbleTrack = identity
            lastFmTrackStartTimestamp = timelineStartOffset
                ?.let { (nowDuration - it).inWholeSeconds }
                ?: ((nowMs / 1000L) - reportedPosition.inWholeSeconds)
            lastFmScrobbledIdentity = null
            libreFmScrobbledIdentity = null
            listenBrainzScrobbledIdentity = null
            lastFmNowPlayingIdentity = null
            libreFmNowPlayingIdentity = null
            listenBrainzNowPlayingIdentity = null
            lastFmScrobbleRetryAfter = 0
            libreFmScrobbleRetryAfter = 0
            listenBrainzScrobbleRetryAfter = 0
            lastFmNowPlayingRetryAfter = 0
            libreFmNowPlayingRetryAfter = 0
            listenBrainzNowPlayingRetryAfter = 0
        }

        val elapsedDuration: Duration = timelineStartOffset?.coerceAtLeast(Duration.ZERO)
            ?: if (isPlaying) {
                val sinceTrackStart: Duration =
                    ((nowMs / 1000L) - lastFmTrackStartTimestamp).coerceAtLeast(0L).seconds
                maxOf(reportedPosition, sinceTrackStart)
            } else {
                reportedPosition
            }
        val durationSec = trackDuration.inWholeSeconds.toInt()

        val album = metadata?.let { metadataResolver.getAlbum(it) }
        val trackNumber = metadata?.getLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER)
            ?.takeIf { it > 0L }
            ?.toInt()
        val lastFmEnabled = Prefs[lastFmAuth.enabledPreference, false]
        val libreFmEnabled = Prefs[libreFmAuth.enabledPreference, false]
        val listenBrainzEnabled = Prefs[Prefs.LISTENBRAINZ_ENABLED, false]

        if (!lastFmEnabled) {
            lastFmNowPlayingIdentity = null
        } else if (isPlaying && lastFmNowPlayingIdentity != identity &&
            lastFmNowPlayingInFlight != identity && nowMs >= lastFmNowPlayingRetryAfter
        ) {
            lastFmNowPlayingInFlight = identity
            lastFmNowPlayingIdentity = identity
            serviceScope.launch {
                try {
                    if (ensureLastFmCompatibleSession(lastFmAuth)) {
                        val sent = withContext(Dispatchers.IO) {
                            lastFmAuth.client.updateNowPlaying(
                                artist, title, album, trackNumber, durationSec.takeIf { it > 0 },
                            )
                        }
                        if (!sent) throw IllegalStateException("Last.fm did not accept the now-playing update")
                        logger.d("LastFM", "Now-playing updated for $artist - $title")
                    } else {
                        lastFmNowPlayingIdentity = null
                        lastFmNowPlayingRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e("LastFM", "Now-playing update failed: ${e.message}")
                    val sessionRejected = invalidateLastFmCompatibleSessionIfRejected(lastFmAuth, e)
                    lastFmNowPlayingIdentity = null
                    lastFmNowPlayingRetryAfter =
                        if (sessionRejected) 0 else System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                } finally {
                    if (lastFmNowPlayingInFlight == identity) lastFmNowPlayingInFlight = null
                }
            }
        }

        val scrobbleThreshold: Duration = if (trackDuration > Duration.ZERO) {
            minOf(trackDuration / 2, MAX_SCROBBLE_THRESHOLD)
        } else {
            MAX_SCROBBLE_THRESHOLD
        }
        val eligibleToScrobble = isPlaying &&
            (trackDuration == Duration.ZERO || trackDuration >= MIN_SCROBBLE_TRACK_DURATION) &&
            elapsedDuration >= scrobbleThreshold

        if (lastFmEnabled && eligibleToScrobble &&
            lastFmScrobbledIdentity != identity && lastFmScrobbleInFlight != identity &&
            nowMs >= lastFmScrobbleRetryAfter
        ) {
            lastFmScrobbleInFlight = identity
            serviceScope.launch {
                try {
                    if (!ensureLastFmCompatibleSession(lastFmAuth)) {
                        lastFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        return@launch
                    }
                    val sent = withContext(Dispatchers.IO) {
                        lastFmAuth.client.scrobble(
                            artist = artist,
                            track = title,
                            timestamp = lastFmTrackStartTimestamp,
                            album = album,
                            trackNumber = trackNumber,
                            duration = durationSec.takeIf { it > 0 },
                        )
                    }
                    if (sent) {
                        lastFmScrobbledIdentity = identity
                        logger.d("LastFM", "Scrobbled $artist - $title")
                    } else {
                        lastFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        logger.w("LastFM", "Scrobble failed for $artist - $title")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val sessionRejected = invalidateLastFmCompatibleSessionIfRejected(lastFmAuth, e)
                    lastFmScrobbleRetryAfter =
                        if (sessionRejected) 0 else System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    logger.e("LastFM", "Scrobble failed: ${e.message}")
                } finally {
                    if (lastFmScrobbleInFlight == identity) lastFmScrobbleInFlight = null
                }
            }
        }

        if (!libreFmEnabled) {
            libreFmNowPlayingIdentity = null
        } else if (isPlaying && libreFmNowPlayingIdentity != identity &&
            libreFmNowPlayingInFlight != identity && nowMs >= libreFmNowPlayingRetryAfter
        ) {
            libreFmNowPlayingInFlight = identity
            libreFmNowPlayingIdentity = identity
            serviceScope.launch {
                try {
                    if (ensureLastFmCompatibleSession(libreFmAuth)) {
                        val sent = withContext(Dispatchers.IO) {
                            libreFmAuth.client.updateNowPlaying(
                                artist, title, album, trackNumber, durationSec.takeIf { it > 0 },
                            )
                        }
                        if (!sent) throw IllegalStateException("Libre.fm did not accept the now-playing update")
                        logger.d("LibreFM", "Now-playing updated for $artist - $title")
                    } else {
                        libreFmNowPlayingIdentity = null
                        libreFmNowPlayingRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e("LibreFM", "Now-playing update failed: ${e.message}")
                    val sessionRejected = invalidateLastFmCompatibleSessionIfRejected(libreFmAuth, e)
                    libreFmNowPlayingIdentity = null
                    libreFmNowPlayingRetryAfter =
                        if (sessionRejected) 0 else System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                } finally {
                    if (libreFmNowPlayingInFlight == identity) libreFmNowPlayingInFlight = null
                }
            }
        }

        if (libreFmEnabled && eligibleToScrobble &&
            libreFmScrobbledIdentity != identity && libreFmScrobbleInFlight != identity &&
            nowMs >= libreFmScrobbleRetryAfter
        ) {
            libreFmScrobbleInFlight = identity
            serviceScope.launch {
                try {
                    if (!ensureLastFmCompatibleSession(libreFmAuth)) {
                        libreFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        return@launch
                    }
                    val sent = withContext(Dispatchers.IO) {
                        libreFmAuth.client.scrobble(
                            artist = artist,
                            track = title,
                            timestamp = lastFmTrackStartTimestamp,
                            album = album,
                            trackNumber = trackNumber,
                            duration = durationSec.takeIf { it > 0 },
                        )
                    }
                    if (sent) {
                        libreFmScrobbledIdentity = identity
                        logger.d("LibreFM", "Scrobbled $artist - $title")
                    } else {
                        libreFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        logger.w("LibreFM", "Scrobble failed for $artist - $title")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val sessionRejected = invalidateLastFmCompatibleSessionIfRejected(libreFmAuth, e)
                    libreFmScrobbleRetryAfter =
                        if (sessionRejected) 0 else System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    logger.e("LibreFM", "Scrobble failed: ${e.message}")
                } finally {
                    if (libreFmScrobbleInFlight == identity) libreFmScrobbleInFlight = null
                }
            }
        }

        if (!listenBrainzEnabled) {
            listenBrainzNowPlayingIdentity = null
            return
        }

        val userToken = Prefs[Prefs.LISTENBRAINZ_USER_TOKEN, ""]
        if (userToken.isBlank()) {
            if (!listenBrainzMissingTokenLogged) {
                logger.w("ListenBrainz", "Scrobbling is enabled, but the user token is missing")
                listenBrainzMissingTokenLogged = true
            }
            listenBrainzNowPlayingIdentity = null
            return
        }
        listenBrainzMissingTokenLogged = false
        ListenBrainz.init(userToken)

        if (isPlaying && listenBrainzNowPlayingIdentity != identity &&
            listenBrainzNowPlayingInFlight != identity && nowMs >= listenBrainzNowPlayingRetryAfter
        ) {
            listenBrainzNowPlayingInFlight = identity
            listenBrainzNowPlayingIdentity = identity
            serviceScope.launch {
                try {
                    val sent = withContext(Dispatchers.IO) {
                        ListenBrainz.updateNowPlaying(artist, title, album, durationSec.takeIf { it > 0 })
                    }
                    if (!sent) throw IllegalStateException("ListenBrainz did not accept the now-playing update")
                    logger.d("ListenBrainz", "Now-playing updated for $artist - $title")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e("ListenBrainz", "Now-playing update failed: ${e.message}")
                    listenBrainzNowPlayingIdentity = null
                    listenBrainzNowPlayingRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                } finally {
                    if (listenBrainzNowPlayingInFlight == identity) listenBrainzNowPlayingInFlight = null
                }
            }
        }

        if (eligibleToScrobble && listenBrainzScrobbledIdentity != identity &&
            listenBrainzScrobbleInFlight != identity && nowMs >= listenBrainzScrobbleRetryAfter
        ) {
            listenBrainzScrobbleInFlight = identity
            serviceScope.launch {
                try {
                    val sent = withContext(Dispatchers.IO) {
                        ListenBrainz.scrobble(
                            artist = artist,
                            track = title,
                            timestamp = lastFmTrackStartTimestamp,
                            album = album,
                            duration = durationSec.takeIf { it > 0 },
                        )
                    }
                    if (sent) {
                        listenBrainzScrobbledIdentity = identity
                        logger.d("ListenBrainz", "Scrobbled $artist - $title")
                    } else {
                        listenBrainzScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        logger.w("ListenBrainz", "Scrobble failed for $artist - $title")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    listenBrainzScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    logger.e("ListenBrainz", "Scrobble failed: ${e.message}")
                } finally {
                    if (listenBrainzScrobbleInFlight == identity) listenBrainzScrobbleInFlight = null
                }
            }
        }
    }

    private suspend fun updatePresenceLocked(forceRefresh: Boolean = false) {
        if (BuildConfig.DEBUG) Trace.beginSection("MediaRpc.updatePresence")
        try {
            if (tryPublishPriorityAppActivity(forceRefresh = forceRefresh)) {
                return
            }

            val instances = targetInstances()
            val primaryInstance = currentInstanceId
            val enableTimestamps = readInstanceBool(primaryInstance, MEDIA_RPC_ENABLE_TIMESTAMPS, true)
            val showCoverArt = readInstanceBool(primaryInstance, Prefs.MEDIA_RPC_SHOW_COVER_ART, true)
            val playingMedia = withContext(Dispatchers.IO) {
                getCurrentPlayingMedia(RPC_INSTANCE_MEDIA)
            }

            currentMediaTitle = playingMedia.name.takeIf { it.isNotBlank() }
            currentMediaArtist = playingMedia.state?.takeIf { it.isNotBlank() }
            currentMediaCoverArt = if (showCoverArt) {
                playingMedia.largeImage?.let {
                    if (it is RpcImage.BitmapImage) it.bitmap else null
                }
            } else {
                null
            }

            val elapsedOffset: Duration? = playingMedia.startOffset?.coerceAtLeast(Duration.ZERO)
            val remainingOffset: Duration? = playingMedia.endOffset?.coerceAtLeast(Duration.ZERO)

            val metadataDuration: Duration? = currentMediaController?.metadata
                ?.getLong(MediaMetadata.METADATA_KEY_DURATION)
                ?.takeIf { it > 0L }
                ?.milliseconds
            val fallbackDuration: Duration? = if (elapsedOffset != null || remainingOffset != null) {
                (elapsedOffset ?: Duration.ZERO) + (remainingOffset ?: Duration.ZERO)
            } else {
                null
            }

            val totalDuration: Duration = (metadataDuration ?: fallbackDuration ?: Duration.ZERO)
                .coerceAtLeast(Duration.ZERO)
            val positionDuration: Duration = (elapsedOffset ?: Duration.ZERO)
                .coerceAtLeast(Duration.ZERO)
                .let { pos -> if (totalDuration > Duration.ZERO) pos.coerceAtMost(totalDuration) else pos }

            currentMediaDurationSec = totalDuration.inWholeSeconds.toInt()
            currentMediaPositionMs = positionDuration.inWholeMilliseconds
            currentMediaProgressSec = positionDuration.inWholeSeconds.toInt()

            stateRepository.setPausedPosition(
                if (isPaused && totalDuration > Duration.ZERO) positionDuration.inWholeMilliseconds else null,
            )

            val playingPkg = playingMedia.appPackage.takeIf { it.isNotBlank() }

            if (playingPkg != null && playingPkg != currentPackageName) {
                logger.d(MEDIA_RPC, "Session switched: $currentPackageName -> $playingPkg")
                currentPackageName = playingPkg
                isPaused = false
                lastKnownTrackTitle = null
                lastKnownTrackArtist = null
                stateRepository.setPaused(false)
            }

            if (playingPkg == null && currentPackageName != null) {
                currentPackageName = null
                isPaused = false
                clearDetectedAppTimestamp()
                lastKnownTrackTitle = null
                lastKnownTrackArtist = null
                currentMediaTitle = null
                currentMediaArtist = null
                currentMediaCoverArt = null
                activeScrobbleTrack = null
                lastFmNowPlayingIdentity = null
                listenBrainzNowPlayingIdentity = null
                stateRepository.setConnected(false)
                stateRepository.clearTrackInfo()
                stopTimelineUpdates()
                kizzyRPC?.clearPresence()
                clearDispatchedSnapshots()
                pendingReopenForceRefresh = true
                return
            }

            val rawTrackTitle = playingMedia.name.takeIf { it.isNotBlank() }
            if (rawTrackTitle != null) {
                lastKnownTrackTitle = rawTrackTitle
            }
            val trackName = rawTrackTitle ?: lastKnownTrackTitle
            stateRepository.setTrackInfo(
                title = trackName,
                artist = playingMedia.state,
                album = null,
            )
            lastKnownTrackArtist = playingMedia.state
            updateScrobblers(playingMedia)

            val shouldKeepTimelineRunning = trackName != null &&
                (!isPaused || readInstanceBool(primaryInstance, Prefs.MEDIA_RPC_USE_APPS_RPC, false))
            if (shouldKeepTimelineRunning) {
                if (timelineJob?.isActive != true) {
                    startTimelineUpdates()
                }
            } else {
                stopTimelineUpdates()
            }

            val currentName = trackName
            val currentDetails = playingMedia.details
            val currentState = playingMedia.state

            val now = System.currentTimeMillis()
            val elapsedSinceNotification = (now - lastNotificationUpdateTime).coerceAtLeast(0L).milliseconds
            if (elapsedSinceNotification >= NOTIFICATION_UPDATE_MIN_INTERVAL) {
                updateNotificationPauseButton()
            }

            /**
             * Computes how far [current] and [previous] timeline offsets deviate beyond [expectedElapsed]
             * so steady ~14.5s idle ticks do not trigger false jump/changed refreshes while real seeks do.
             */
            fun offsetJumpDelta(current: Duration?, previous: Duration?, expectedElapsed: Duration, isRemaining: Boolean): Duration {
                if (current == null || previous == null) return Duration.ZERO
                val adjustedExpected = if (isRemaining) -expectedElapsed else expectedElapsed
                return (current - previous - adjustedExpected).absoluteValue
            }

            val packageChanged = playingPkg != null && playingPkg != lastSentPackageName
            // Account for normal playback progression since the last dispatch when active and unpaused.
            val expectedElapsedSinceLastSend: Duration = if (!isPaused && lastPresenceUpdateTime > 0L) (now - lastPresenceUpdateTime).coerceAtLeast(0L).milliseconds else Duration.ZERO
            val currentStartOffset: Duration? = playingMedia.startOffset?.coerceAtLeast(Duration.ZERO)
            val prevStartOffset: Duration? = lastSentStartOffset
            /**
             * Returns true when a presence update is firing around or past [MAX_RPC_IDLE_INTERVAL]
             * so idle timeline refreshes do not trigger false seek/jump deltas.
             */
            fun isAtIdleRefreshBoundary(nowMs: Long): Boolean = lastPresenceUpdateTime > 0L && (nowMs - lastPresenceUpdateTime).coerceAtLeast(0L).milliseconds >= MAX_RPC_IDLE_INTERVAL

            /**
             * Treats timeline jumps as meaningful changes only after a non-zero offset has been sent
             * and at least [TIMELINE_JUMP_TOLERANCE] has elapsed since the previous presence update.
             */
            val hasSeededStartOffset = prevStartOffset != null && prevStartOffset > Duration.ZERO
            val atIdleBoundary = isAtIdleRefreshBoundary(now)
            // Require a short settle window after the last dispatch so ~4s callback/poll ticks do not re-trigger (changed).
            val pastJumpSettleWindow = lastPresenceUpdateTime > 0L && (now - lastPresenceUpdateTime).coerceAtLeast(0L).milliseconds >= TIMELINE_JUMP_TOLERANCE
            val timelineJumped = hasSeededStartOffset && pastJumpSettleWindow && currentStartOffset != null && offsetJumpDelta(currentStartOffset, prevStartOffset, expectedElapsedSinceLastSend, isRemaining = false) > TIMELINE_JUMP_TOLERANCE && !atIdleBoundary
            val currentEndOffset: Duration? = playingMedia.endOffset?.coerceAtLeast(Duration.ZERO)
            val prevEndOffset: Duration? = lastSentStopOffset
            val hasSeededEndOffset = prevEndOffset != null && prevEndOffset > Duration.ZERO
            val endOffsetJumped = hasSeededEndOffset && pastJumpSettleWindow && currentEndOffset != null && offsetJumpDelta(currentEndOffset, prevEndOffset, expectedElapsedSinceLastSend, isRemaining = true) > TIMELINE_JUMP_TOLERANCE && !atIdleBoundary

            val metadata = currentMediaController?.metadata
            val sessionKey = sessionImageCache.keyFor(
                packageName = playingPkg,
                title = trackName,
                artist = currentMediaArtist,
                album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)
                    ?.takeIf { it.isNotBlank() },
            )

            val shouldRefreshChannel = sessionImageCache.get(sessionKey)?.smallImageChannelUrl == null && playingMedia.smallImageChannelUrl != null
            val cachedVisuals = try {
                sessionImageCache.getOrResolve(key = sessionKey, forceRefresh = shouldRefreshChannel) {
                    playingMedia.smallImage?.resolveImage(kizzyRepository) to playingMedia.smallImageChannelUrl
                }
            } catch (e: CancellationException) {
                throw e
            }
            val smallImageUrl = cachedVisuals.smallImageKey
            val smallImageChannelUrl = cachedVisuals.smallImageChannelUrl
            logger.d(
                MEDIA_RPC,
                "Small image resolved: original=${playingMedia.smallImage} resolved=$smallImageUrl " +
                    "smallImageChannelUrl=$smallImageChannelUrl (resolvedAtMs=${cachedVisuals.resolvedAtMs})",
            )

            val cachedLargeImageUrl = lastSentLargeImageUrl
            val canReuseLargeImage = showCoverArt &&
                !forceRefresh &&
                !packageChanged &&
                !timelineJumped &&
                !endOffsetJumped &&
                currentName == lastSentName &&
                currentDetails == lastSentDetails &&
                currentState == lastSentState &&
                playingMedia.largeImage == lastRawLargeImage &&
                cachedLargeImageUrl != null

            val largeImageUrl: String? = if (!showCoverArt) {
                null
            } else if (canReuseLargeImage) {
                cachedLargeImageUrl
            } else {
                playingMedia.largeImage?.resolveImage(kizzyRepository)
            }

            val contentChanged = currentName != lastSentName ||
                currentDetails != lastSentDetails ||
                currentState != lastSentState ||
                largeImageUrl != lastSentLargeImageUrl ||
                smallImageUrl != lastSentSmallImageUrl

            val hasMeaningfulChange = packageChanged || contentChanged || timelineJumped || endOffsetJumped
            if (!rpcPacer.acquireSendSlot(hasMeaningfulChange = hasMeaningfulChange, forceRefresh = forceRefresh)) {
                logger.d(MEDIA_RPC, "Presence unchanged within idle window, skipping update")
                return
            }

            stateRepository.setTimestamps(
                start = playingMedia.startOffset?.inWholeMilliseconds,
                stop = playingMedia.endOffset?.inWholeMilliseconds,
            )
            stateRepository.setImageUrls(largeImageUrl, smallImageUrl)

            val effectiveStartOffset: Duration? = if (hasMeaningfulChange) {
                currentStartOffset
            } else {
                lastSentStartOffset ?: currentStartOffset
            }
            val effectiveEndOffset: Duration? = if (hasMeaningfulChange) {
                currentEndOffset
            } else {
                lastSentStopOffset ?: currentEndOffset
            }
            val mediaForDispatch = playingMedia.copy(
                startOffset = effectiveStartOffset ?: playingMedia.startOffset,
                endOffset = effectiveEndOffset ?: playingMedia.endOffset,
            )

            for (instanceKey in instances) {
                val instTimestamps = readInstanceBool(instanceKey, MEDIA_RPC_ENABLE_TIMESTAMPS, enableTimestamps)
                val instCoverArt = readInstanceBool(instanceKey, Prefs.MEDIA_RPC_SHOW_COVER_ART, showCoverArt)
                val instMedia = if (instanceKey == primaryInstance) {
                    mediaForDispatch
                } else {
                    val cachedExtra = lastExtraInstanceMedia[instanceKey]
                    val extra = if (!forceRefresh && !hasMeaningfulChange && cachedExtra != null) {
                        cachedExtra
                    } else {
                        withContext(Dispatchers.IO) {
                            getCurrentPlayingMedia(instanceKey)
                        }.also { fetched ->
                            lastExtraInstanceMedia[instanceKey] = fetched
                        }
                    }
                    extra.copy(
                        startOffset = effectiveStartOffset ?: extra.startOffset,
                        endOffset = effectiveEndOffset ?: extra.endOffset,
                    )
                }
                sendPresenceUpdate(
                    playingMedia = instMedia,
                    enableTimestamps = instTimestamps,
                    showCoverArt = instCoverArt,
                    instanceId = instanceKey,
                )
            }

            lastSentName = currentName
            lastSentDetails = currentDetails
            lastSentState = currentState
            lastSentStartOffset = effectiveStartOffset
            lastSentStopOffset = effectiveEndOffset
            lastSentLargeImageUrl = largeImageUrl
            lastRawLargeImage = if (showCoverArt) playingMedia.largeImage else null
            lastSentSmallImageUrl = smallImageUrl
            lastSentPackageName = playingPkg
            lastSentProgressSec = currentMediaProgressSec
            lastPresenceUpdateTime = System.currentTimeMillis()
        } finally {
            if (BuildConfig.DEBUG) Trace.endSection()
        }
    }

    private suspend fun resolveDirectMediaUrl(): String? {
        val metadata = currentMediaController?.metadata ?: return null
        val pkg = currentPackageName ?: return null
        if (MediaServiceResolver.isYouTube(pkg) || MediaServiceResolver.isSoundCloud(pkg)) {
            metadataResolver.getDirectMediaUrl(metadata, pkg)?.let { return it }
        }
        return metadataResolver.getMediaUrl(metadata, pkg)
    }

    private fun resolveActivityType(playingMedia: CommonRpc, instanceId: String? = currentInstanceId): Int {
        val configured = readInstanceInt(instanceId, Prefs.MEDIA_RPC_ACTIVITY_TYPE, Prefs.ACTIVITY_TYPE_AUTO)
        val useAuto = readInstanceBool(instanceId, Prefs.AUTO_ACTIVITY_TYPE, true)
        val detectionEnabled = useAuto && configured == Prefs.ACTIVITY_TYPE_AUTO

        return ActivityTypeResolver.resolve(
            packageName = playingMedia.appPackage,
            isMusicMetadata = playingMedia.isMusicMetadata,
            fallback = if (configured == Prefs.ACTIVITY_TYPE_AUTO) {
                ActivityTypeResolver.DEFAULT_TYPE
            } else {
                configured
            },
            useAutomaticDetection = detectionEnabled,
        )
    }

    private fun isDirectMediaUrl(url: String?): Boolean {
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

    private suspend fun sendPresenceUpdate(
        playingMedia: CommonRpc,
        enableTimestamps: Boolean,
        showCoverArt: Boolean = Prefs[Prefs.MEDIA_RPC_SHOW_COVER_ART, true],
        instanceId: String? = currentInstanceId,
    ) {
        if (playingMedia.name.isBlank()) {
            stateRepository.setConnected(false)
            stateRepository.clearTrackInfo()
            stopTimelineUpdates()
            kizzyRPC?.clearPresence()
            clearDispatchedSnapshots()
            pendingReopenForceRefresh = true
            return
        }

        stateRepository.setConnected(true)
        stateRepository.setPaused(isPaused)

        val showCoverArtGlobal = !Prefs[Prefs.RPC_HIDE_COVER_ART, false]
        val showChannelIcon = readInstanceBool(instanceId, Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON, false)

        val resolvedLargeImageUrl = if (showCoverArtGlobal && showCoverArt) {
            playingMedia.largeImage?.resolveImage(kizzyRepository, this@MediaRpcService)
        } else {
            null
        }
        val largeImage = resolvedLargeImageUrl?.let { RpcImage.ExternalImage(it) }
            ?: if (showCoverArtGlobal && showCoverArt) {
                Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE, ""].takeIf { it.isNotEmpty() }?.let { RpcImage.ExternalImage(it) }
            } else {
                null
            }

        val resolvedSmallImageUrl = if (showCoverArtGlobal && showCoverArt) {
            playingMedia.smallImage?.resolveImage(kizzyRepository, this@MediaRpcService)
        } else {
            null
        }
        val channelIconResolved = if (showChannelIcon) {
            resolvedSmallImageUrl
        } else {
            null
        }
        val defaultSmallFallback = if (showCoverArtGlobal && showCoverArt) {
            Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL, ""].takeIf { it.isNotEmpty() }?.let { RpcImage.ExternalImage(it) }
        } else {
            null
        }
        val smallImage = channelIconResolved?.let { RpcImage.ExternalImage(it) } ?: defaultSmallFallback

        val showSongAsTitle = readInstanceBool(instanceId, Prefs.MEDIA_RPC_SHOW_SONG_AS_TITLE, true)
        val showAppNameInDetails = readInstanceBool(instanceId, Prefs.MEDIA_RPC_SHOW_APP_NAME_IN_DETAILS, true)
        val songName = playingMedia.details?.takeIf { it.isNotBlank() } ?: playingMedia.name
        val appName = playingMedia.appName.takeIf { it.isNotBlank() } ?: playingMedia.name
        val channelName = playingMedia.state

        val rpcActivityName = if (showSongAsTitle) songName else playingMedia.name
        val rpcSongTitle = listOfNotNull(
            songName,
            if (showAppNameInDetails) appName else null,
        )
            .filter { it.isNotBlank() }
            .joinToString(" • ")
            .takeIf { it.isNotEmpty() } ?: playingMedia.details
        val rpcArtistName = channelName

        val songLink = YouTubeResolver.primaryMediaUrl(
            playingMedia.mediaUrl,
            null,
            null,
        )
        val detailsUrl = songLink?.takeIf { isDirectMediaUrl(it) }
            ?: playingMedia.detailsUrl.takeIf { isDirectMediaUrl(it) }
        val stateUrl = playingMedia.stateUrl

        val directTrackUrl = detailsUrl ?: playingMedia.mediaUrl?.takeIf { isDirectMediaUrl(it) }
        val smallUrl = when {
            smallImage == null -> null
            showChannelIcon && channelIconResolved != null -> playingMedia.channelUrl?.takeIf { isDirectMediaUrl(it) }
                ?: playingMedia.stateUrl?.takeIf { isDirectMediaUrl(it) }
                ?: playingMedia.smallImageChannelUrl?.takeIf { isDirectMediaUrl(it) }
            playingMedia.smallImage is RpcImage.ApplicationIcon -> MediaServiceResolver.appDownloadUrl(playingMedia.appPackage.ifBlank { playingMedia.appName })?.takeIf { isDirectMediaUrl(it) }
            else -> playingMedia.smallUrl?.takeIf { isDirectMediaUrl(it) }
        }
        val finalLargeUrl = YouTubeResolver.largeImageUrl(
            playingMedia.mediaUrl,
            playingMedia.albumUrl,
            playingMedia.playlistUrl,
        )?.takeIf { isDirectMediaUrl(it) } ?: directTrackUrl

        val resolvedStartOffset: Duration? = if (enableTimestamps && !isPaused) {
            playingMedia.startOffset?.coerceAtLeast(Duration.ZERO)
                ?: currentMediaProgressSec.coerceAtLeast(0).seconds
        } else {
            null
        }
        val totalTrackDuration: Duration = currentMediaDurationSec.coerceAtLeast(0).seconds
        val resolvedEndOffset: Duration? = if (enableTimestamps && !isPaused) {
            playingMedia.endOffset?.coerceAtLeast(Duration.ZERO)
                ?: if (totalTrackDuration > Duration.ZERO) {
                    (totalTrackDuration - (resolvedStartOffset ?: Duration.ZERO)).coerceAtLeast(Duration.ZERO)
                } else {
                    null
                }
        } else {
            null
        }

        // Guard large/small app-assets URLs against mismatched activity application IDs.
        val activeAppId = playingMedia.applicationId.takeIf { it.isNotBlank() }
        val safeLargeImage = largeImage?.takeIf { sanitizeAppAssetUrlForAppId(it.toUrlString(), activeAppId) != null }
        val safeSmallImage = smallImage?.takeIf { sanitizeAppAssetUrlForAppId(it.toUrlString(), activeAppId) != null }
        val safeSmallText = if (safeSmallImage != null) playingMedia.smallText else null
        val commonRpc = CommonRpc(
            name = rpcActivityName,
            type = resolveActivityType(playingMedia, instanceId),
            details = rpcSongTitle,
            state = rpcArtistName,
            detailsUrl = detailsUrl,
            stateUrl = stateUrl,
            largeImage = safeLargeImage,
            smallImage = safeSmallImage,
            largeUrl = finalLargeUrl,
            smallUrl = smallUrl,
            largeText = if (showCoverArtGlobal && showCoverArt) playingMedia.largeText else null,
            largeTextIsPlaylist = playingMedia.largeTextIsPlaylist,
            smallText = safeSmallText,
            startOffset = resolvedStartOffset,
            endOffset = resolvedEndOffset,
            packageName = playingMedia.appPackage,
            playbackState = playingMedia.playbackState,
            mediaUrl = playingMedia.mediaUrl,
        )

        val instanceKey = instanceId ?: RPC_INSTANCE_MEDIA
        try {
            rpcManager.setCurrentPresenceConfig(
                commonRpcToRpcConfig(commonRpc).copy(instanceId = instanceKey),
                instanceKey,
            )
        } catch (e: Exception) {
            logger.e(MEDIA_RPC, "Failed to expose current presence config: ${e.message}")
        }

        // Resolve or lazily create the RPC session for the active connection mode (OAuth2 / Gateway / Local).
        val targetRpc = resolveTargetRpc(instanceKey)

        val mediaButtonEnabled = readInstanceBool(instanceKey, MEDIA_RPC_MEDIA_BUTTON, false)
        val artistLinkEnabled = readInstanceBool(instanceKey, MEDIA_RPC_ARTIST_LINK, false)
        targetRpc?.clearButtons()
        if (mediaButtonEnabled) {
            val candidateUrl = playingMedia.mediaUrl
                ?: resolveDirectMediaUrl()
                ?: currentMediaController?.metadata?.let { metadata ->
                    metadataResolver.getMediaUrl(metadata, playingMedia.appPackage)
                }
            val url = candidateUrl?.let { YouTubeResolver.toRpcUrl(it) ?: it }
            if (url != null) {
                targetRpc?.setButton1(
                    MediaServiceResolver.mediaLinkLabel(
                        url,
                        playingMedia.appPackage,
                        commonRpc.type,
                    ),
                    url,
                )
            }
        }
        if (artistLinkEnabled) {
            currentMediaController?.metadata?.let { metadata ->
                val artistUrl = metadataResolver.getArtistUrl(metadata, playingMedia.appPackage)
                artistUrl?.let { url ->
                    targetRpc?.setButton2(
                        MediaServiceResolver.artistButtonLabel(playingMedia.appPackage),
                        url,
                    )
                }
            }
        }

        if (readInstanceBool(instanceKey, Prefs.USE_RPC_BUTTONS, false)) {
            val saved = runCatching {
                rpcButtonsJson.decodeFromString<RpcButtons>(
                    Prefs[Prefs.RPC_BUTTONS_DATA, "{}"],
                )
            }.getOrNull()
            if (saved != null) {
                targetRpc?.clearButtons()
                if (saved.button1.isNotBlank() && saved.button1Url.isNotBlank()) {
                    targetRpc?.setButton1(saved.button1, saved.button1Url)
                }
                if (saved.button2.isNotBlank() && saved.button2Url.isNotBlank()) {
                    targetRpc?.setButton2(saved.button2, saved.button2Url)
                }
            }
        }

        val dispatchedNowMs = System.currentTimeMillis()
        val nextSnapshot = DispatchedPresenceSnapshot(
            name = commonRpc.name,
            type = commonRpc.type,
            details = commonRpc.details,
            state = commonRpc.state,
            largeImage = commonRpc.largeImage?.toString(),
            smallImage = commonRpc.smallImage?.toString(),
            largeText = commonRpc.largeText,
            smallText = commonRpc.smallText,
            startMs = commonRpc.startOffset?.inWholeMilliseconds,
            endMs = commonRpc.endOffset?.inWholeMilliseconds,
            enableTimestamps = enableTimestamps,
            dispatchedAtMs = dispatchedNowMs,
        )
        val prevSnapshot = lastDispatchedByInstance[instanceKey]
        // Reopened/rebound sessions force a refresh so downstream pacer/idle checks do not drop re-shown presence.
        val effectiveForceRefresh = pendingReopenForceRefresh
        val isDuplicateBurst = !effectiveForceRefresh && prevSnapshot != null &&
            (dispatchedNowMs - prevSnapshot.dispatchedAtMs) < 3_000L &&
            prevSnapshot.copy(dispatchedAtMs = nextSnapshot.dispatchedAtMs) == nextSnapshot
        if (isDuplicateBurst) {
            logger.d(MEDIA_RPC, "Skipping duplicate SET_ACTIVITY burst for instance=$instanceKey")
        } else if (targetRpc != null) {
            val sent = targetRpc.updateRPC(commonRpc, enableTimestamps, forceRefresh = effectiveForceRefresh, priority = 3)
            if (sent) {
                lastDispatchedByInstance[instanceKey] = nextSnapshot
                pendingReopenForceRefresh = false
                // Custom Profile Widget update — isolated coroutine so widget failures
                // never block or delay Media RPC dispatch.
                if (Prefs[ENABLE_PROFILE_WIDGETS, false]) {
                    widgetScope.launch {
                        runCatching {
                            val configs = WidgetPrefs.getWidgetConfigsForTrigger(
                                this@MediaRpcService,
                                "media",
                            )
                            configs.forEach { config ->
                                widgetUpdater.updateWidget(
                                    config = config,
                                    request = WidgetPatchRequest.fromDynamic(
                                        dynamicValues = mapOf(
                                            "song_title" to JsonPrimitive(
                                                playingMedia.name.orEmpty(),
                                            ),
                                            "artist" to JsonPrimitive(
                                                playingMedia.details.orEmpty(),
                                            ),
                                        ),
                                    ),
                                    onAutoPaused = { paused ->
                                        WidgetPrefs.setWidgetAutoPausedFor403(
                                            context = this@MediaRpcService,
                                            appId = paused.appId,
                                            providerIssuedUserId =
                                                paused.providerIssuedUserId,
                                            autoPaused = true,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        } else {
            logger.w(MEDIA_RPC, "Skipping SET_ACTIVITY dispatch: no RPC session available for instance=$instanceKey")
            scheduleNullSessionRetry()
        }
        updateNotificationPauseButton()
    }

    /**
     * Resolves the [KizzyRPC] session for [instanceKey], lazily requesting a session from
     * [multiRpc] when none is cached or when switching across OAuth2, Gateway, and Local modes.
     */
    private fun scheduleNullSessionRetry() {
        if (nullSessionRetryJob?.isActive == true) return
        nullSessionRetryJob = serviceScope.launch {
            delay(1_500L)
            if (!isActive || isPaused) return@launch
            kizzyRPC = kizzyRPC ?: multiRpc.session("1")
            if (kizzyRPC != null) {
                withWakeLock {
                    updatePresence(forceRefresh = false)
                }
            }
        }
    }

    private fun resolveTargetRpc(instanceKey: String): KizzyRPC? {
        if (instanceKey == RPC_INSTANCE_MEDIA) {
            return kizzyRPC ?: multiRpc.session("1").also { kizzyRPC = it }
        }
        return multiRpc.customSession(instanceKey)
    }

    /**
     * Drops `app-assets/<assetAppId>/...` URLs whose owning application ID does not match [activeAppId],
     * preventing Discord from showing `[?]` on cross-app asset references.
     */
    private fun sanitizeAppAssetUrlForAppId(url: String?, activeAppId: String?): String? {
        val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val targetAppId = activeAppId?.trim()?.takeIf { it.isNotEmpty() } ?: return trimmed
        if (!trimmed.startsWith("app-assets/", ignoreCase = true)) return trimmed
        val assetAppId = trimmed.split('/').getOrNull(1)?.trim()
        // Keep app-assets keys only when their owning app ID matches the active session app ID.
        return if (assetAppId != null && assetAppId == targetAppId) trimmed else null
    }

    private fun commonRpcToRpcConfig(commonRpc: CommonRpc): RpcConfig {
        return RpcConfig(
            name = commonRpc.name,
            details = commonRpc.details.orEmpty(),
            state = commonRpc.state.orEmpty(),
            type = commonRpc.type.toString(),
            timestampsStart = commonRpc.startOffset?.inWholeMilliseconds?.toString().orEmpty(),
            timestampsStop = commonRpc.endOffset?.inWholeMilliseconds?.toString().orEmpty(),
            largeImage = commonRpc.largeImage?.toUrlString().orEmpty(),
            smallImage = commonRpc.smallImage?.toUrlString().orEmpty(),
            largeText = commonRpc.largeText.orEmpty(),
            smallText = commonRpc.smallText.orEmpty(),
            detailsUrl = commonRpc.detailsUrl.orEmpty(),
            stateUrl = commonRpc.stateUrl.orEmpty(),
            largeUrl = commonRpc.largeUrl.orEmpty(),
            smallUrl = commonRpc.smallUrl.orEmpty(),
            partyCurrentSize = commonRpc.partyCurrentSize?.toString().orEmpty(),
            partyMaxSize = commonRpc.partyMaxSize?.toString().orEmpty(),
            status = Prefs[Prefs.CUSTOM_ACTIVITY_STATUS, "online"],
            platform = commonRpc.platform.orEmpty(),
            url = commonRpc.mediaUrl.orEmpty(),
            channelUrl = commonRpc.channelUrl.orEmpty(),
            albumUrl = commonRpc.albumUrl.orEmpty(),
            playlistUrl = commonRpc.playlistUrl.orEmpty(),
            largeTextIsPlaylist = commonRpc.largeTextIsPlaylist,
        )
    }

    private fun updateNotificationPauseButton(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val elapsedSinceNotify = (now - lastNotificationUpdateTime).coerceAtLeast(0L).milliseconds
        if (!force && elapsedSinceNotify < NOTIFICATION_UPDATE_MIN_INTERVAL) return

        val title = currentMediaTitle ?: getString(R.string.rich_presence_active)
        val totalDuration: Duration = currentMediaDurationSec.coerceAtLeast(0).seconds
        val basePosition: Duration = currentMediaPositionMs.milliseconds.coerceAtLeast(Duration.ZERO)
        val livePosition: Duration = if (!isPaused && lastPresenceUpdateTime > 0L) {
            val deltaSinceTick = (now - lastPresenceUpdateTime).coerceAtLeast(0L).milliseconds
            (basePosition + deltaSinceTick).let { pos ->
                if (totalDuration > Duration.ZERO) pos.coerceAtMost(totalDuration) else pos
            }
        } else {
            basePosition
        }

        val parts = buildList {
            currentMediaArtist?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (totalDuration > Duration.ZERO) {
                val currentStr = formatDuration(livePosition)
                val totalStr = formatDuration(totalDuration)
                add("$currentStr / $totalStr")
            }
        }
        val content = parts.joinToString(" · ").ifEmpty { getString(R.string.rich_presence_active) }
        val signature = "$title|$content|$isPaused|${livePosition.inWholeSeconds}"
        if (!force && signature == lastNotificationSignature) return

        lastNotificationUpdateTime = now
        lastNotificationSignature = signature

        val notification = buildNotification(
            title = title,
            content = content,
            coverArt = currentMediaCoverArt,
            progress = livePosition,
            duration = totalDuration,
            paused = isPaused,
        )
        notificationManager.notify(
            Constants.NOTIFICATION_ID_MEDIA_RPC,
            notification,
        )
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

    private fun buildNotification(
        title: String,
        content: String,
        coverArt: Bitmap?,
        progress: Duration,
        duration: Duration,
        paused: Boolean,
    ): Notification {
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

        val builder = NotificationCompat.Builder(
            this,
            Constants.NOTIFICATION_CHANNEL_ID,
        )
            .setSmallIcon(R.drawable.ic_media_rpc)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(appPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_media_rpc,
                    getString(R.string.restart),
                    PendingIntent.getService(
                        this,
                        1,
                        Intent(this, MediaRpcService::class.java).apply {
                            action = Constants.ACTION_RESTART_SERVICE
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).build(),
            )
            .addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_media_rpc,
                    getString(R.string.exit),
                    PendingIntent.getService(
                        this,
                        2,
                        Intent(this, MediaRpcService::class.java).apply {
                            action = Constants.ACTION_STOP_SERVICE
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).build(),
            )

        val safePosition: Duration = progress.coerceAtLeast(Duration.ZERO)
        if (paused) {
            builder.setUsesChronometer(false)
            builder.setShowWhen(false)
        } else {
            builder.setWhen(System.currentTimeMillis() - safePosition.inWholeMilliseconds)
            builder.setUsesChronometer(true)
            builder.setShowWhen(true)
        }

        coverArt?.let { builder.setLargeIcon(it) }

        val durationSec = duration.coerceAtLeast(Duration.ZERO).inWholeSeconds.toInt()
        if (durationSec > 0) {
            val progressSec = safePosition.inWholeSeconds.toInt().coerceIn(0, durationSec)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                val progressStyle = NotificationCompat.ProgressStyle()
                    .setProgressSegments(
                        listOf(NotificationCompat.ProgressStyle.Segment(durationSec)),
                    )
                    .setProgress(progressSec)
                    .setProgressTrackerIcon(
                        IconCompat.createWithResource(this, R.drawable.ic_rpc_tracker_dot),
                    )
                    .setStyledByProgress(true)

                builder.setStyle(progressStyle)
            }

            builder.setProgress(durationSec, progressSec, false)
        }

        return builder.build()
    }

    private fun activeSessionsListener(mediaSessions: List<MediaController>?, isEvent: Boolean = true) {
        logger.d(MEDIA_RPC, "Active sessions changed (isEvent=$isEvent)")

        sessionDebounceJob?.cancel()
        if (isEvent) {
            sessionDebounceJob = serviceScope.launch {
                delay(SESSION_CHANGE_DEBOUNCE)
                applySessionChange(mediaSessions)
            }
        } else {
            applySessionChange(mediaSessions)
        }
    }

    private fun applySessionChange(mediaSessions: List<MediaController>?) {
        sessionApplyJob?.cancel()
        syncMediaSessionCallbacks(mediaSessions)

        if (mediaSessions?.isNotEmpty() == true) {
            val selectedSession = mediaSessions.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING && it.metadata != null
            } ?: mediaSessions.firstOrNull { it.metadata != null }
                ?: mediaSessions.firstOrNull()

            currentMediaController = selectedSession

            logger.d(
                MEDIA_RPC,
                "Tracking session: ${selectedSession?.packageName} (${selectedSession?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "no title"})",
            )

            sessionApplyJob = serviceScope.launch {
                delay(SESSION_APPLY_DELAY)
                withWakeLock {
                    updatePresence(forceRefresh = true)
                }
            }
        } else {
            currentMediaController = null
            currentPackageName = null
            isPaused = false
            clearDetectedAppTimestamp()
            lastKnownTrackTitle = null
            lastKnownTrackArtist = null
            stateRepository.setConnected(false)
            stateRepository.clearTrackInfo()
            stopTimelineUpdates()

            sessionApplyJob = serviceScope.launch {
                withWakeLock {
                    updatePresence(forceRefresh = false)
                }
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun setupWakeLock() {
        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kizzy:MediaRPC")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        kizzyRPC = multiRpc.session("1")

        when (intent?.action) {
            Constants.ACTION_ADD_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    explicitStop = false
                    stopAppDetectionCoroutine()
                    activeInstanceIds.add(instanceId)
                    currentInstanceId = instanceId
                    val oauthIndex = intent.getIntExtra(Constants.EXTRA_OAUTH_INDEX, 1)
                    multiRpc.addInstance("1", instanceId, oauthIndex)
                    if (instanceId != RPC_INSTANCE_MEDIA) {
                        CloneNotificationHelper.show(
                            context = this@MediaRpcService,
                            notificationManager = notificationManager,
                            serviceClass = MediaRpcService::class.java,
                            instanceId = instanceId,
                            label = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }?.label
                                ?: getString(R.string.media_rpc),
                            content = currentMediaTitle ?: getString(R.string.rich_presence_active),
                            iconRes = R.drawable.ic_media_rpc,
                        )
                    }
                    serviceScope.launch {
                        withWakeLock {
                            updatePresence(forceRefresh = false)
                        }
                    }
                }
            }

            Constants.ACTION_REMOVE_INSTANCE -> {
                val instanceId = intent.getStringExtra(Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    stopAppDetectionCoroutine()
                    activeInstanceIds.remove(instanceId)
                    multiRpc.removeInstance("1", instanceId)
                    CloneNotificationHelper.cancel(notificationManager, instanceId)
                    rpcManager.removePresenceConfig(instanceId)
                    if (currentInstanceId == instanceId) {
                        currentInstanceId = activeInstanceIds.lastOrNull()
                    }
                }
                if (activeInstanceIds.isEmpty() || multiRpc.instanceCount("1") == 0) {
                    explicitStop = true
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                serviceScope.launch {
                    withWakeLock {
                        updatePresence(forceRefresh = false)
                    }
                }
            }

            Constants.ACTION_STOP_SERVICE -> {
                explicitStop = true
                sessionDebounceJob?.cancel()
                sessionApplyJob?.cancel()
                callbackDebounceJob?.cancel()
                pendingCallbackForceRefresh = false
                nullSessionRetryJob?.cancel()
                nullSessionRetryJob = null
                stopTimelineUpdates()
                stopAppDetectionCoroutine()
                WorkManagerHelper.cancelRpcRecovery(this)
                activeInstanceIds.clear()

                val remainingTypes = Prefs[Prefs.ACTIVE_RPC_TYPES, ""]
                    .split(',')
                    .mapNotNull { runCatching { RpcManager.RpcType.valueOf(it.trim()) }.getOrNull() }
                    .filter { it != RpcManager.RpcType.MediaRpc }
                Prefs[Prefs.ACTIVE_RPC_TYPES] = remainingTypes.joinToString(",") { it.name }
                if (Prefs[Prefs.ACTIVE_RPC_TYPE, ""] == RpcManager.RpcType.MediaRpc.name) {
                    Prefs[Prefs.ACTIVE_RPC_TYPE] = remainingTypes.firstOrNull()?.name ?: ""
                }
                Prefs[Prefs.MEDIA_RPC_ENABLED] = false
                rpcManager.stopAllInstancesOfType(RpcManager.RpcType.MediaRpc)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            Constants.ACTION_RESTART_SERVICE -> {
                explicitStop = false
                logger.d(MEDIA_RPC, "Restart requested, resetting the running service")
                restartInPlace()
            }

            Constants.ACTION_TOGGLE -> {
                isPaused = !isPaused
                stateRepository.setPaused(isPaused)
                logger.d(MEDIA_RPC, "Toggle pressed: paused=$isPaused")
                updateNotificationPauseButton(force = true)
                if (!isPaused) {
                    serviceScope.launch {
                        withWakeLock {
                            updatePresence()
                        }
                    }
                } else {
                    stopTimelineUpdates()
                    val hideOnPause = readInstanceBool(currentInstanceId, Prefs.MEDIA_RPC_HIDE_ON_PAUSE, false)
                    if (hideOnPause) {
                        serviceScope.launch {
                            try {
                                kizzyRPC?.clearPresence()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                            }
                        }
                        stateRepository.setConnected(false)
                    } else {
                        serviceScope.launch {
                            withWakeLock {
                                updatePresence()
                            }
                        }
                    }
                }
            }

            null -> {
                explicitStop = false
                Prefs[Prefs.MEDIA_RPC_ENABLED] = true
                // Retry presence dispatch after restarts or late preference/token initialization.
                if (!isPaused && activeInstanceIds.isNotEmpty()) {
                    serviceScope.launch {
                        withWakeLock {
                            updatePresence(forceRefresh = true)
                        }
                    }
                }
            }
        }

        if (!explicitStop && readInstanceBool(currentInstanceId, Prefs.MEDIA_RPC_USE_APPS_RPC, false)) {
            startAppDetectionCoroutine()
        }
        return START_REDELIVER_INTENT
    }

    private fun restartInPlace() {
        Prefs[Prefs.MEDIA_RPC_ENABLED] = true

        lastSentName = null
        lastSentDetails = null
        lastSentState = null
        lastSentStartOffset = null
        lastSentStopOffset = null
        lastSentLargeImageUrl = null
        lastRawLargeImage = null
        lastExtraInstanceMedia.clear()
        lastSentSmallImageUrl = null
        lastSentPackageName = null
        lastPresenceUpdateTime = 0L
        lastPlaybackStateCode = null
        lastMetadataSignature = null
        lastMetadataAlbum = null
        lastNotificationSignature = null
        pendingCallbackForceRefresh = false
        nullSessionRetryJob?.cancel()
        nullSessionRetryJob = null
        rpcPacer.reset()

        isPaused = false
        stateRepository.setPaused(false)

        val sessions: List<MediaController> = try {
            mediaSessionManager.getActiveSessions(ComponentName(this, NotificationListener::class.java))
        } catch (_: SecurityException) {
            emptyList()
        }
        applySessionChange(sessions)

        if (readInstanceBool(currentInstanceId, Prefs.MEDIA_RPC_USE_APPS_RPC, false)) {
            startAppDetectionCoroutine()
        }

        serviceScope.launch {
            withWakeLock {
                updatePresence(forceRefresh = false)
            }
        }
    }

    override fun onTaskRemoved(intent: Intent?) {
        super.onTaskRemoved(intent)
        logger.d(MEDIA_RPC, "onTaskRemoved: user swiped app from Recents")
        if (!explicitStop) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        } else {
            logger.d(MEDIA_RPC, "onTaskRemoved: explicit stop, skipping RPC recovery scheduling")
        }
    }

    override fun onDestroy() {
        MediaSessionImageCache.unregister(sessionImageCache)
        sessionImageCache.clear()
        if (::mediaPauseBridge.isInitialized) mediaPauseBridge.onSessionDestroyed()

        sessionDebounceJob?.cancel()
        sessionApplyJob?.cancel()
        callbackDebounceJob?.cancel()
        pendingCallbackForceRefresh = false
        nullSessionRetryJob?.cancel()
        nullSessionRetryJob = null
        stopTimelineUpdates()
        stopAppDetectionCoroutine()

        if (::mediaSessionManager.isInitialized) {
            try {
                mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            } catch (e: Exception) {
                logger.e(MEDIA_RPC, "removeOnActiveSessionsChangedListener failed: ${e.message}")
            }
        }
        clearAllMediaSessionCallbacks()
        serviceScope.cancel()
        widgetScope.cancel()

        kizzyRPC?.closeRPC()
        kizzyRPC = null
        AppUtils.unregisterRpcService(this)
        PauseRpcHostRegistry.unregister(this)

        rpcManager.stopAllInstancesOfType(RpcManager.RpcType.MediaRpc)
        multiRpc.stopSession("1")

        stateRepository.setConnected(false)
        stateRepository.setPaused(false)
        stateRepository.clearTrackInfo()

        wakeLock?.let { lock ->
            if (lock.isHeld) {
                try {
                    lock.release()
                } catch (_: Exception) {
                }
            }
        }
        wakeLock = null

        val mediaStillEnabled = RpcManager.RpcType.MediaRpc in rpcManager.activeRpc.value
        if (!explicitStop && mediaStillEnabled) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        }
        super.onDestroy()
    }

    override fun isMediaRpcRunning(): Boolean = kizzyRPC?.isRpcRunning() == true

    override suspend fun pauseMediaRpcForPause() {
        stopTimelineUpdates()
        try {
            kizzyRPC?.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        try {
            notificationManager.cancel(Constants.NOTIFICATION_ID_MEDIA_RPC)
        } catch (_: Exception) {
        }
    }

    override suspend fun resumeMediaRpcAfterPause() {
        startTimelineUpdates()
        withWakeLock {
            updatePresence(forceRefresh = true)
        }
    }

    override fun isManualRpcRunning(): Boolean = false
    override suspend fun pauseManualRpcForMedia() {}
    override suspend fun resumeManualRpcAfterMedia() {}

    override fun getActiveClonedInstanceIds(): Set<String> =
        activeInstanceIds.filter { it != RPC_INSTANCE_MEDIA }.toSet()

    override suspend fun pauseClonedRpcForMedia(instanceId: String) {
        val targetRpc = if (instanceId == RPC_INSTANCE_MEDIA) {
            kizzyRPC ?: multiRpc.session("1")
        } else {
            multiRpc.customSession(instanceId) ?: return
        }
        try {
            targetRpc?.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    override suspend fun resumeClonedRpcAfterMedia(instanceId: String) {
        val targetRpc = if (instanceId == RPC_INSTANCE_MEDIA) {
            kizzyRPC ?: multiRpc.session("1")
        } else {
            multiRpc.customSession(instanceId) ?: return
        }
        try {
            targetRpc?.build(forceRefresh = true, priority = 1)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
    )
}
