package com.himyjan.kizzy.feature_rpc_base.services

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
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.Prefs.MEDIA_RPC_ARTIST_LINK
import com.himyjan.kizzy.preference.Prefs.MEDIA_RPC_ENABLE_TIMESTAMPS
import com.himyjan.kizzy.preference.Prefs.MEDIA_RPC_MEDIA_BUTTON
import com.himyjan.kizzy.preference.Prefs.TOKEN
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val MEDIA_RPC = "MediaRPC"
private val MIN_RPC_INTERVAL: Duration = 500.milliseconds
private val MAX_RPC_IDLE_INTERVAL: Duration = 14_500.milliseconds
private val NOTIFICATION_UPDATE_MIN_INTERVAL: Duration = 1.seconds
private val TIMELINE_JUMP_TOLERANCE: Duration = 3.seconds
private val WAKELOCK_LEASE_DURATION: Duration = 10.seconds
private val SCROBBLE_RETRY_BACKOFF: Duration = 60.seconds
private val SESSION_CHANGE_DEBOUNCE: Duration = 1.seconds
private val SESSION_APPLY_DELAY: Duration = 500.milliseconds
private val PLAYBACK_STATE_DEBOUNCE: Duration = 100.milliseconds
private val METADATA_STATE_DEBOUNCE: Duration = 150.milliseconds
private val APP_DETECTION_POLL_INTERVAL: Duration = 2.seconds
private val MIN_SCROBBLE_TRACK_DURATION: Duration = 30.seconds
private val MAX_SCROBBLE_THRESHOLD: Duration = 240.seconds
private val rpcButtonsJson = Json { ignoreUnknownKeys = true }

/**
 * Foreground service publishing Discord Rich Presence for active media playback,
 * priority foreground apps, and scrobbling targets (Last.fm, Libre.fm, ListenBrainz).
 */
@AndroidEntryPoint
class MediaRpcService : Service(), RpcTargetHost {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    private var kizzyRPC: KizzyRPC? = null
    private var currentInstanceId: String? = null
    private lateinit var mediaPauseBridge: MediaPauseBridge
    private val activeInstanceIds = LinkedHashSet<String>()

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

    private var wakeLock: WakeLock? = null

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
        sessionKeyPreference = Prefs.LASTFM_SESSION_KEY
    )
    private val libreFmAuth = LastFmAuthState(
        name = "LibreFM",
        client = LibreFMandLibreFM,
        enabledPreference = Prefs.LIBREFM_ENABLED,
        apiKeyPreference = Prefs.LIBREFM_API_KEY,
        secretPreference = Prefs.LIBREFM_SECRET,
        usernamePreference = Prefs.LIBREFM_USERNAME,
        passwordPreference = Prefs.LIBREFM_PASSWORD,
        sessionKeyPreference = Prefs.LIBREFM_SESSION_KEY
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
        val mutex: Mutex = Mutex()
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
        withContext(Dispatchers.IO) {
            wakeLock?.acquire(WAKELOCK_LEASE_DURATION.inWholeMilliseconds)
            try {
                block()
            } finally {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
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
    /** Small image (channel icon) source; must participate in change detection so a
     * new track from a different channel updates Discord even when text is unchanged. */
    private var lastSentSmallImageUrl: String? = null
    private var lastSentPackageName: String? = null
    private var lastPresenceUpdateTime: Long = 0L

    private var detectedAppPackage: String? = null
    private var detectedAppStartMs: Long? = null
    private var activeAppOverride: Boolean = false

    private val rpcPacer = RpcPacer(
        minIntervalMs = MIN_RPC_INTERVAL.inWholeMilliseconds,
        maxIdleIntervalMs = MAX_RPC_IDLE_INTERVAL.inWholeMilliseconds,
    )

    private var lastNotificationUpdateTime: Long = 0L
    private var lastPlaybackStateCode: Int? = null
    private var lastMetadataSignature: String? = null

    private val presenceUpdateMutex = Mutex()
    private var timelineJob: Job? = null
    private var appDetectionJob: Job? = null

    /**
     * Caches resolved `smallImage` / `smallImageChannelUrl` per active media session so
     * repeated `updatePresenceLocked` ticks for the same track reuse the resolved visuals
     * instead of re-running image resolution every 1–2 seconds.
     */
    private val sessionImageCache = MediaSessionImageCache()

    private lateinit var mediaSessionManager: MediaSessionManager

    private val activeSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { sessions ->
            activeSessionsListener(sessions)
        }

    private var currentMediaController: MediaController? = null
    private var currentMediaTitle: String? = null
    private var currentMediaArtist: String? = null
    private var currentMediaCoverArt: Bitmap? = null
    private var currentMediaProgressSec: Int = 0
    private var currentMediaDurationSec: Int = 0
    private var currentMediaPositionMs: Long = 0
    private var lastSentProgressSec: Int = -1

    private val mediaControllerCallback = object : MediaController.Callback() {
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
            if (isPaused != newPaused) {
                isPaused = newPaused
                stateRepository.setPaused(isPaused)
                logger.d(MEDIA_RPC, "Playback state changed: paused=$isPaused")
                updateNotificationPauseButton()
            }

            serviceScope.launch {
                delay(PLAYBACK_STATE_DEBOUNCE)
                updatePresence(forceRefresh = true)
            }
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

            currentMediaTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            currentMediaArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)

            serviceScope.launch {
                delay(METADATA_STATE_DEBOUNCE)
                updatePresence(forceRefresh = true)
                updateNotificationPauseButton()
            }
        }

        override fun onSessionDestroyed() {
            super.onSessionDestroyed()
            mediaPauseBridge.onSessionDestroyed()

            serviceScope.launch {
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
                activeAppOverride = false
                detectedAppPackage = null
                detectedAppStartMs = null
            }
            return false
        }

        // Use the same per-instance key as the app detection loop so cloned Media RPC
        // instances honour their own "Show Apps & Games" toggle instead of the global one.
        if (!readInstanceBool(currentInstanceId, Prefs.MEDIA_RPC_USE_APPS_RPC, false)) {
            if (activeAppOverride) {
                activeAppOverride = false
                detectedAppPackage = null
                detectedAppStartMs = null
            }
            return false
        }

        val runningApp = getCurrentlyRunningApp()
        if (runningApp.name.isEmpty() || runningApp.packageName in AppDetectionRpcService.EXCLUDED_APPS) {
            if (activeAppOverride) {
                activeAppOverride = false
                detectedAppPackage = null
                detectedAppStartMs = null
                return true
            }
            return false
        }

        val isGameApp = dynamicActivityDetectionEngine.identifyGame(runningApp.packageName) != null
        val isAiApp = dynamicActivityDetectionEngine.identifyAiApp(runningApp.packageName) != null
        val enabledApps = withContext(Dispatchers.IO) {
            runCatching {
                Json.decodeFromString<List<String>>(Prefs[Prefs.ENABLED_APPS, "[]"])
            }.getOrDefault(emptyList())
        }
        val shouldShow = isGameApp || isAiApp || runningApp.packageName in enabledApps
        if (!shouldShow) {
            if (activeAppOverride) {
                activeAppOverride = false
                detectedAppPackage = null
                detectedAppStartMs = null
                return true
            }
            return false
        }

        val nowMs = System.currentTimeMillis()
        val appChanged = runningApp.packageName != detectedAppPackage || !activeAppOverride
        activeAppOverride = true
        val appLabel = runningApp.name.takeIf { it.isNotBlank() } ?: runningApp.packageName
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
        // Elapsed duration since foreground start (not an epoch timestamp).
        val elapsedOffset: Duration = (nowMs - startMs).coerceAtLeast(0L).milliseconds

        // Give each clone a distinct application name so Discord can show them
        // as separate activities instead of merging identical titles.
        val presenceName = if (currentInstanceId != null && currentInstanceId != RPC_INSTANCE_MEDIA) {
            val cloneLabel = Prefs.getHomeRpcInstances()
                .firstOrNull { it.id == currentInstanceId }
                ?.label
                ?.takeIf { it.isNotBlank() }
            if (cloneLabel != null && !appLabel.contains(cloneLabel)) {
                "$appLabel • $cloneLabel"
            } else {
                appLabel
            }
        } else {
            appLabel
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
                    appPackage = runningApp.packageName
                ),
                enableTimestamps = readInstanceBool(currentInstanceId, MEDIA_RPC_ENABLE_TIMESTAMPS, true)
            )
        }
        return true
    }

    /**
     * Checks whether Usage Access (`PACKAGE_USAGE_STATS`) is granted on this [Context]
     * so app detection can inspect running packages.
     */
    private var usageAccessWarned = false

    @Suppress("DEPRECATION")
    private fun hasUsageAccess(): Boolean {
        val ctx: Context = this
        val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                ctx.packageName,
            )
        } else {
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                ctx.packageName,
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
        val channel = NotificationChannel(
            com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_CHANNEL_ID,
            "Kizzy Media RPC",
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "Media Rich Presence notification channel"
        notificationManager.createNotificationChannel(channel)
    }

    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()

        // Play flavor disables Usage Access (PACKAGE_USAGE_STATS not declared). Media RPC
        // detects active media sessions via MediaSessionManager + Notification Listener,
        // not Usage Stats, so it can still function without Usage Access. Warn once but
        // do not stop the service — app detection via Usage Stats will simply be skipped,
        // while media session polling via Notification Listener continues to work.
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
        // Register image cache so App.onTrimMemory can evict cover art / avatars
        // when Android 18 background memory pressure triggers TRIM_MEMORY_BACKGROUND.
        MediaSessionImageCache.register(sessionImageCache)
        createNotificationChannel()
        val basicNotification = NotificationCompat.Builder(
            this,
            com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_CHANNEL_ID
        )
            .setSmallIcon(R.drawable.ic_media_rpc)
            .setContentTitle("Rich Presence Active")
            .setContentText("Starting...")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        try {
            // Android 10+ (API 29 / Q) introduced FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK.
            // Android 14+ (API 34) strictly enforces matching the FOREGROUND_SERVICE_MEDIA_PLAYBACK permission.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_ID_MEDIA_RPC,
                    basicNotification,
                    FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(
                    com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_ID_MEDIA_RPC,
                    basicNotification
                )
            }
        } catch (e: Exception) {
            logger.e(MEDIA_RPC, "Failed to start foreground for MediaRpcService: ${e.message}")
        }

        val token = Prefs[TOKEN, ""]
        if (token.isBlank()) {
            logger.d(MEDIA_RPC, "onCreate: token currently empty, waiting for refreshFromPrefs()")
        }
        Prefs[Prefs.MEDIA_RPC_ENABLED] = true
        Prefs[Prefs.ACTIVE_RPC_TYPE] = RpcManager.RpcType.MediaRpc.name
        setupWakeLock()
        // Do not start the app-detection loop here: the active instance id is only
        // known in onStartCommand(), which now starts the loop when the setting is on.

        val stopIntent = Intent(this, MediaRpcService::class.java).apply {
            action = com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 2, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val restartIntent = Intent(this, MediaRpcService::class.java).apply {
            action = com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_RESTART_SERVICE
        }
        val restartPendingIntent = PendingIntent.getService(
            this, 1, restartIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(
            this,
            com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_CHANNEL_ID
        )
            .setSmallIcon(R.drawable.ic_media_rpc)
            .setContentTitle("Rich Presence Active")
            .setContentText("Broadcasting media status")
            .addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_media_rpc,
                    getString(R.string.restart),
                    restartPendingIntent
                ).build()
            )
            .addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_media_rpc,
                    getString(R.string.exit),
                    stopPendingIntent
                ).build()
            )
            .build()

        notificationManager.notify(
            com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_ID_MEDIA_RPC,
            notification
        )

        mediaSessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        try {
            mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            mediaSessionManager.addOnActiveSessionsChangedListener(
                activeSessionsChangedListener,
                ComponentName(this, NotificationListener::class.java)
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

    /**
     * Starts the foreground-app polling loop only when "Show Apps & Games" is
     * enabled for the active Media RPC instance. When the setting is off no
     * coroutine exists at all — previously it spun every 5s just to re-read the
     * pref and log that it was disabled.
     *
     * The loop also exits on its own if the setting is turned off while it is
     * running; re-enabling it restarts the loop via ACTION_RESTART_SERVICE.
     */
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
                // Only clear the reference if a newer loop has not already replaced it.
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
                auth.client.getMobileSession(username, password)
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
        error: Exception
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
                        val sent = lastFmAuth.client.updateNowPlaying(
                            artist, title, album, trackNumber, durationSec.takeIf { it > 0 }
                        )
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
                    val sent = lastFmAuth.client.scrobble(
                        artist = artist,
                        track = title,
                        timestamp = lastFmTrackStartTimestamp,
                        album = album,
                        trackNumber = trackNumber,
                        duration = durationSec.takeIf { it > 0 }
                    )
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
                        val sent = libreFmAuth.client.updateNowPlaying(
                            artist, title, album, trackNumber, durationSec.takeIf { it > 0 }
                        )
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
                    val sent = libreFmAuth.client.scrobble(
                        artist = artist,
                        track = title,
                        timestamp = lastFmTrackStartTimestamp,
                        album = album,
                        trackNumber = trackNumber,
                        duration = durationSec.takeIf { it > 0 }
                    )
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
                    val sent = ListenBrainz.updateNowPlaying(
                        artist, title, album, durationSec.takeIf { it > 0 }
                    )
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
                    val sent = ListenBrainz.scrobble(
                        artist = artist,
                        track = title,
                        timestamp = lastFmTrackStartTimestamp,
                        album = album,
                        duration = durationSec.takeIf { it > 0 }
                    )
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
            val playingMedia = getCurrentPlayingMedia(RPC_INSTANCE_MEDIA)

            currentMediaTitle = playingMedia.name.takeIf { it.isNotBlank() }
            currentMediaArtist = playingMedia.state?.takeIf { it.isNotBlank() }
            currentMediaCoverArt = if (showCoverArt) {
                playingMedia.largeImage?.let {
                    if (it is RpcImage.BitmapImage) it.bitmap else null
                }
            } else {
                null
            }

            // Treat startOffset and endOffset strictly as elapsed and remaining Durations.
            val elapsedOffset: Duration? = playingMedia.startOffset?.coerceAtLeast(Duration.ZERO)
            val remainingOffset: Duration? = playingMedia.endOffset?.coerceAtLeast(Duration.ZERO)

            // MediaMetadata.getLong() returns 0L when absent; normalize <= 0L to null before Duration fallback.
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
                if (isPaused && totalDuration > Duration.ZERO) positionDuration.inWholeMilliseconds else null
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

            if (playingPkg == null) {
                if (currentPackageName != null) {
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
                    return
                }
            }

            val trackName = playingMedia.name.takeIf { it.isNotBlank() }
            stateRepository.setTrackInfo(
                title = trackName,
                artist = playingMedia.state,
                album = null
            )
            lastKnownTrackTitle = trackName
            lastKnownTrackArtist = playingMedia.state
            updateScrobblers(playingMedia)

            val shouldKeepTimelineRunning = trackName != null && (!isPaused || readInstanceBool(primaryInstance, Prefs.MEDIA_RPC_USE_APPS_RPC, false))
            if (shouldKeepTimelineRunning) {
                if (timelineJob?.isActive != true) {
                    startTimelineUpdates()
                }
            } else {
                stopTimelineUpdates()
            }

            val currentName = playingMedia.name.takeIf { it.isNotBlank() }
            val currentDetails = playingMedia.details
            val currentState = playingMedia.state
            val currentLargeImageUrl = if (showCoverArt) {
                playingMedia.largeImage?.let {
                    (it as? RpcImage.BitmapImage)?.title ?: it.toString()
                }
            } else {
                null
            }
            // Track the channel icon source as well: a new song from a different
            // channel must replace assets.small_image in Discord even when the
            // title/artist text happens to be identical.
            //playingMedia.smallImage is null when the channel icon is disabled.
            val currentSmallImageUrl = playingMedia.smallImage?.let {
                (it as? RpcImage.BitmapImage)?.title ?: it.toString()
            }

            val now = System.currentTimeMillis()
            val elapsedSinceNotification = (now - lastNotificationUpdateTime).coerceAtLeast(0L).milliseconds
            if (elapsedSinceNotification >= NOTIFICATION_UPDATE_MIN_INTERVAL) {
                lastNotificationUpdateTime = now
                updateNotificationPauseButton()
            }

            val packageChanged = playingPkg != null && playingPkg != lastSentPackageName
            val currentStartOffset: Duration? = playingMedia.startOffset?.coerceAtLeast(Duration.ZERO)
            val prevStartOffset: Duration? = lastSentStartOffset
            val timelineJumped = currentStartOffset != null && prevStartOffset != null &&
                (currentStartOffset - prevStartOffset).absoluteValue > TIMELINE_JUMP_TOLERANCE

            val currentEndOffset: Duration? = playingMedia.endOffset?.coerceAtLeast(Duration.ZERO)
            val prevEndOffset: Duration? = lastSentStopOffset
            val endOffsetJumped = currentEndOffset != null && prevEndOffset != null &&
                (currentEndOffset - prevEndOffset).absoluteValue > TIMELINE_JUMP_TOLERANCE

            val contentChanged = currentName != lastSentName ||
                currentDetails != lastSentDetails ||
                currentState != lastSentState ||
                currentLargeImageUrl != lastSentLargeImageUrl ||
                currentSmallImageUrl != lastSentSmallImageUrl

            val hasMeaningfulChange = packageChanged || contentChanged || timelineJumped || endOffsetJumped
            if (!rpcPacer.acquireSendSlot(hasMeaningfulChange = hasMeaningfulChange, forceRefresh = forceRefresh)) {
                logger.d(MEDIA_RPC, "Presence unchanged within idle window, skipping update")
                return
            }

            stateRepository.setTimestamps(
                start = playingMedia.startOffset?.inWholeMilliseconds,
                stop = playingMedia.endOffset?.inWholeMilliseconds,
            )

            val largeImageUrl = if (showCoverArt) {
                playingMedia.largeImage?.resolveImage(kizzyRepository)
            } else {
                null
            }

            // Resolve smallImage + smallImageChannelUrl once per (package, title, artist, album)
            // session and reuse the result across ticks instead of re-resolving every pass.
            val metadata = currentMediaController?.metadata
            val sessionKey = sessionImageCache.keyFor(
                packageName = playingPkg,
                title = trackName,
                artist = currentMediaArtist,
                album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)
                    ?.takeIf { it.isNotBlank() },
            )

            val cachedVisuals = try {
                sessionImageCache.getOrResolve(key = sessionKey) {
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
                    "smallImageChannelUrl=$smallImageChannelUrl (resolvedAtMs=${cachedVisuals.resolvedAtMs})"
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
                    getCurrentPlayingMedia(instanceKey).copy(
                        startOffset = effectiveStartOffset ?: getCurrentPlayingMedia(instanceKey).startOffset,
                        endOffset = effectiveEndOffset ?: getCurrentPlayingMedia(instanceKey).endOffset,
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
            lastSentLargeImageUrl = currentLargeImageUrl
            lastSentSmallImageUrl = currentSmallImageUrl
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
        if (MediaServiceResolver.isYouTube(pkg)) {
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

    /** Returns true when [url] is a direct media link (not a search/results page). */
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
            return
        }

        stateRepository.setConnected(true)
        stateRepository.setPaused(isPaused)

        val showCoverArtGlobal = !Prefs[Prefs.RPC_HIDE_COVER_ART, false]
        val showChannelIcon = readInstanceBool(instanceId, Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON, false)

        val largeImage = if (showCoverArtGlobal && showCoverArt) {
            playingMedia.largeImage
                ?: Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE, ""].takeIf { it.isNotEmpty() }?.let { RpcImage.ExternalImage(it) }
        } else {
            null
        }

        val channelIcon = if (showChannelIcon) {
            playingMedia.smallImage
        } else {
            null
        }
        val smallImage = channelIcon
            ?: if (showCoverArtGlobal && showCoverArt) {
                Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL, ""].takeIf { it.isNotEmpty() }?.let { RpcImage.ExternalImage(it) }
            } else {
                null
            }
        val showSongAsTitle = readInstanceBool(instanceId, Prefs.MEDIA_RPC_SHOW_SONG_AS_TITLE, true)
        val showAppNameInDetails = readInstanceBool(instanceId, Prefs.MEDIA_RPC_SHOW_APP_NAME_IN_DETAILS, true)
        val songName = playingMedia.details?.takeIf { it.isNotBlank() }
            ?: playingMedia.name
        val appName = playingMedia.appName.takeIf { it.isNotBlank() }
            ?: playingMedia.name
        val channelName = playingMedia.state

        val rpcActivityName = if (showSongAsTitle) songName else playingMedia.name
        val rpcSongTitle = listOfNotNull(
            songName,
            if (showAppNameInDetails) appName else null
        )
            .filter { it.isNotBlank() }
            .joinToString(" • ")
            .takeIf { it.isNotEmpty() } ?: playingMedia.details
        val rpcArtistName = channelName

        // Best practice: the clickable "describe" link (detailsUrl) must point at the
        // direct song/track/video, never at a channel. Channel links belong only in
        // stateUrl (playingMedia.stateUrl), so channelUrl is intentionally excluded
        // from the detailsUrl fallback chain.
        val songLink = YouTubeResolver.primaryMediaUrl(
            playingMedia.mediaUrl,
            playingMedia.albumUrl,
            null,
        )
        val detailsUrl = songLink?.takeIf { isDirectMediaUrl(it) }
            ?: playingMedia.detailsUrl.takeIf { isDirectMediaUrl(it) }
        val stateUrl = playingMedia.stateUrl

        val largeUrl = YouTubeResolver.largeImageUrl(
            playingMedia.mediaUrl,
            playingMedia.albumUrl,
            playingMedia.playlistUrl,
        )
        val smallUrl = playingMedia.smallImageChannelUrl
            ?: MediaServiceResolver.appDownloadUrl(playingMedia.appPackage)
        val finalLargeUrl = largeUrl ?: smallUrl

        // Resolve elapsed and remaining offsets as Durations; omit timestamps while paused.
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

        val commonRpc = CommonRpc(
            name = rpcActivityName,
            type = resolveActivityType(playingMedia, instanceId),
            details = rpcSongTitle,
            state = rpcArtistName,
            detailsUrl = detailsUrl,
            stateUrl = stateUrl,
            largeImage = largeImage,
            smallImage = smallImage,
            largeUrl = finalLargeUrl,
            smallUrl = smallUrl,
            largeText = if (showCoverArtGlobal && showCoverArt) playingMedia.largeText else null,
            largeTextIsPlaylist = playingMedia.largeTextIsPlaylist,
            smallText = playingMedia.smallText,
            startOffset = resolvedStartOffset,
            endOffset = resolvedEndOffset,
            packageName = playingMedia.appPackage,
            playbackState = playingMedia.playbackState,
            mediaUrl = playingMedia.mediaUrl
        )

        val instanceKey = instanceId ?: RPC_INSTANCE_MEDIA
        try {
            rpcManager.setCurrentPresenceConfig(
                commonRpcToRpcConfig(commonRpc).copy(instanceId = instanceKey),
                instanceKey
            )
        } catch (e: Exception) {
            logger.e(MEDIA_RPC, "Failed to expose current presence config: ${e.message}")
        }

        val targetRpc = if (instanceKey == RPC_INSTANCE_MEDIA) {
            kizzyRPC ?: multiRpc.session("1")
        } else {
            multiRpc.customSession(instanceKey) ?: multiRpc.session("1")
        }

        val mediaButtonEnabled = Prefs[MEDIA_RPC_MEDIA_BUTTON, false]
        val artistLinkEnabled = Prefs[MEDIA_RPC_ARTIST_LINK, false]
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

        if (Prefs[Prefs.USE_RPC_BUTTONS, false]) {
            val saved = runCatching {
                rpcButtonsJson.decodeFromString<RpcButtons>(
                    Prefs[Prefs.RPC_BUTTONS_DATA, "{}"]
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

        targetRpc?.updateRPC(commonRpc, enableTimestamps, forceRefresh = true, priority = 3)
        updateNotificationPauseButton()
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

    private fun updateNotificationPauseButton() {
        val now = System.currentTimeMillis()
        val elapsedSinceNotify = (now - lastNotificationUpdateTime).coerceAtLeast(0L).milliseconds
        if (elapsedSinceNotify < NOTIFICATION_UPDATE_MIN_INTERVAL) return
        lastNotificationUpdateTime = now

        val title = currentMediaTitle ?: getString(R.string.rich_presence_active)
        val totalDuration: Duration = currentMediaDurationSec.coerceAtLeast(0).seconds
        val basePosition: Duration = currentMediaPositionMs.milliseconds.coerceAtLeast(Duration.ZERO)
        // Advance position smoothly between RPC ticks while playing so notification progress/chronometer stay aligned.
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

        val notification = buildNotification(
            title = title,
            content = content,
            coverArt = currentMediaCoverArt,
            progress = livePosition,
            duration = totalDuration,
            paused = isPaused
        )
        notificationManager.notify(
            com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_ID_MEDIA_RPC,
            notification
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
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
        val appPendingIntent = PendingIntent.getActivity(
            this, 0, appIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(
            this,
            com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_CHANNEL_ID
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
                        this, 1,
                        Intent(this, MediaRpcService::class.java).apply {
                            action = com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_RESTART_SERVICE
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                ).build()
            )
            .addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_media_rpc,
                    getString(R.string.exit),
                    PendingIntent.getService(
                        this, 2,
                        Intent(this, MediaRpcService::class.java).apply {
                            action = com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_STOP_SERVICE
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                ).build()
            )

        val safePosition: Duration = progress.coerceAtLeast(Duration.ZERO)
        if (paused) {
            builder.setUsesChronometer(false)
            builder.setShowWhen(false)
        } else {
            builder.setWhen(System.currentTimeMillis() - safePosition.inWholeMilliseconds)
            builder.setUsesChronometer(true)
            builder.setShowWhen(false)
        }

        coverArt?.let { builder.setLargeIcon(it) }

        val durationSec = duration.coerceAtLeast(Duration.ZERO).inWholeSeconds.toInt()
        if (durationSec > 0) {
            val progressSec = safePosition.inWholeSeconds.toInt().coerceIn(0, durationSec)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                val progressStyle = NotificationCompat.ProgressStyle()
                    .setProgressSegments(
                        listOf(NotificationCompat.ProgressStyle.Segment(durationSec))
                    )
                    .setProgress(progressSec)
                    .setProgressTrackerIcon(
                        IconCompat.createWithResource(this, R.drawable.ic_rpc_tracker_dot)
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

        if (isEvent) {
            serviceScope.launch {
                delay(SESSION_CHANGE_DEBOUNCE)
                applySessionChange(mediaSessions)
            }
        } else {
            applySessionChange(mediaSessions)
        }
    }

    private fun applySessionChange(mediaSessions: List<MediaController>?) {
        currentMediaController?.unregisterCallback(mediaControllerCallback)

        if (mediaSessions?.isNotEmpty() == true) {
            val selectedSession = mediaSessions.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING && it.metadata != null
            } ?: mediaSessions.firstOrNull { it.metadata != null }
            ?: mediaSessions.firstOrNull()

            currentMediaController = selectedSession
            selectedSession?.registerCallback(mediaControllerCallback)

            logger.d(
                MEDIA_RPC,
                "Tracking session: ${selectedSession?.packageName} (${selectedSession?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "no title"})"
            )

            serviceScope.launch {
                delay(SESSION_APPLY_DELAY)
                updatePresence(forceRefresh = true)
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

            serviceScope.launch {
                updatePresence(forceRefresh = true)
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun setupWakeLock() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kizzy:MediaRPC")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        kizzyRPC = multiRpc.session("1")

        when (intent?.action) {
            com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_ADD_INSTANCE -> {
                val instanceId = intent.getStringExtra(com.himyjan.kizzy.feature_rpc_base.Constants.EXTRA_INSTANCE_ID)
                if (!instanceId.isNullOrBlank()) {
                    // The app-detection loop is scoped to an instance; restart it for the new one.
                    stopAppDetectionCoroutine()
                    activeInstanceIds.add(instanceId)
                    currentInstanceId = instanceId
                    val oauthIndex = intent.getIntExtra(com.himyjan.kizzy.feature_rpc_base.Constants.EXTRA_OAUTH_INDEX, 1)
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
                        updatePresence(forceRefresh = true)
                    }
                }
            }

            com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_REMOVE_INSTANCE -> {
                val instanceId = intent.getStringExtra(com.himyjan.kizzy.feature_rpc_base.Constants.EXTRA_INSTANCE_ID)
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
                    // Best practice: remove the foreground notification before stopping.
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    serviceScope.launch {
                        updatePresence(forceRefresh = true)
                    }
                }
            }

            com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_STOP_SERVICE -> {
                explicitStop = true
                // Cancel any pending RPC recovery work so the worker doesn't auto-restart
                // the service after the user explicitly stops it.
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
                rpcManager.stopAllInstancesOfType(RpcManager.RpcType.MediaRpc)
                serviceScope.launch {
                    withContext(Dispatchers.IO) {
                        Prefs[Prefs.MEDIA_RPC_ENABLED] = false
                    }
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_RESTART_SERVICE -> {
                logger.d(MEDIA_RPC, "Restart requested, resetting the running service")
                restartInPlace()
            }

            com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_TOGGLE -> {
                isPaused = !isPaused
                stateRepository.setPaused(isPaused)
                logger.d(MEDIA_RPC, "Toggle pressed: paused=$isPaused")
                updateNotificationPauseButton()
                if (!isPaused) {
                    serviceScope.launch { updatePresence() }
                } else {
                    stopTimelineUpdates()
                    serviceScope.launch { kizzyRPC?.clearPresence() }
                    stateRepository.setConnected(false)
                }
            }

            null -> {
                serviceScope.launch {
                    withContext(Dispatchers.IO) {
                        Prefs[Prefs.MEDIA_RPC_ENABLED] = true
                    }
                }
            }
        }
        // Start only when "Show Apps & Games" is enabled for the active instance.
        // The stop action returns above and never reaches this point.
        startAppDetectionCoroutine()
        return START_REDELIVER_INTENT
    }

    private fun restartInPlace() {
        serviceScope.launch {
            withContext(Dispatchers.IO) {
                Prefs[Prefs.MEDIA_RPC_ENABLED] = true
            }
        }

        lastSentName = null
        lastSentDetails = null
        lastSentState = null
        lastSentStartOffset = null
        lastSentStopOffset = null
        lastSentLargeImageUrl = null
        lastSentSmallImageUrl = null
        lastSentPackageName = null
        lastPresenceUpdateTime = 0L
        lastPlaybackStateCode = null
        lastMetadataSignature = null
        rpcPacer.reset()

        isPaused = false
        stateRepository.setPaused(false)

        val sessions: List<MediaController> = try {
            mediaSessionManager.getActiveSessions(ComponentName(this, NotificationListener::class.java))
        } catch (_: SecurityException) {
            emptyList()
        }
        applySessionChange(sessions)

        // Re-evaluate "Show Apps & Games" after a config change so turning it on
        // starts the loop and turning it off stops it (the loop self-exits too).
        startAppDetectionCoroutine()

        serviceScope.launch {
            updatePresence(forceRefresh = true)
        }
    }

    override fun onTaskRemoved(intent: Intent?) {
        super.onTaskRemoved(intent)
        logger.d(MEDIA_RPC, "onTaskRemoved: user swiped app from Recents")
        // Only schedule recovery when the service wasn't explicitly stopped by the user.
        if (!explicitStop) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        } else {
            logger.d(MEDIA_RPC, "onTaskRemoved: explicit stop, skipping RPC recovery scheduling")
        }
    }

    override fun onDestroy() {
        // Unregister from App trim-memory registry before clearing.
        MediaSessionImageCache.unregister(sessionImageCache)
        sessionImageCache.clear()
        if (::mediaPauseBridge.isInitialized) mediaPauseBridge.onSessionDestroyed()
        stopTimelineUpdates()
        stopAppDetectionCoroutine()
        if (::mediaSessionManager.isInitialized) {
            try {
                mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            } catch (e: Exception) {
                logger.e(MEDIA_RPC, "removeOnActiveSessionsChangedListener failed: ${e.message}")
            }
        }
        currentMediaController?.unregisterCallback(mediaControllerCallback)
        serviceJob.cancel()
        val rpc = kizzyRPC
        AppUtils.unregisterRpcService(this)
        PauseRpcHostRegistry.unregister(this)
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
        stateRepository.setConnected(false)
        stateRepository.setPaused(false)
        stateRepository.clearTrackInfo()
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        val mediaStillEnabled = RpcManager.RpcType.MediaRpc in rpcManager.activeRpc.value
        if (!explicitStop && mediaStillEnabled) {
            WorkManagerHelper.scheduleRpcRecovery(this)
        }
        super.onDestroy()
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // RpcTargetHost implementation — hide-RPC-on-pause coordination
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    override fun isMediaRpcRunning(): Boolean = kizzyRPC?.isRpcRunning() == true

    override suspend fun pauseMediaRpcForPause() {
        stopTimelineUpdates()
        serviceScope.launch {
            kizzyRPC?.clearPresence()
        }
        try {
            notificationManager.cancel(com.himyjan.kizzy.feature_rpc_base.Constants.NOTIFICATION_ID_MEDIA_RPC)
        } catch (_: Exception) {}
    }

    override suspend fun resumeMediaRpcAfterPause() {
        startTimelineUpdates()
        serviceScope.launch {
            updatePresence(forceRefresh = true)
        }
    }

    override fun isManualRpcRunning(): Boolean = false

    override suspend fun pauseManualRpcForMedia() {}

    override suspend fun resumeManualRpcAfterMedia() {}

    override fun getActiveClonedInstanceIds(): Set<String> =
        activeInstanceIds.filter { it != RPC_INSTANCE_MEDIA }.toSet()

    override suspend fun pauseClonedRpcForMedia(instanceId: String) {
        serviceScope.launch {
            val targetRpc = if (instanceId == RPC_INSTANCE_MEDIA) {
                kizzyRPC ?: multiRpc.session("1")
            } else {
                multiRpc.customSession(instanceId) ?: multiRpc.session("1")
            }
            targetRpc?.clearPresence()
        }
    }

    override suspend fun resumeClonedRpcAfterMedia(instanceId: String) {
        serviceScope.launch {
            val targetRpc = if (instanceId == RPC_INSTANCE_MEDIA) {
                kizzyRPC ?: multiRpc.session("1")
            } else {
                multiRpc.customSession(instanceId) ?: multiRpc.session("1")
            }
            targetRpc?.build(forceRefresh = true, priority = 1)
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
}