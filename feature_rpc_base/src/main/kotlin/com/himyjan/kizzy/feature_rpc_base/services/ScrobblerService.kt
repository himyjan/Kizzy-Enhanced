package com.himyjan.kizzy.feature_rpc_base.services

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import com.himyjan.kizzy.data.get_current_data.media.GetCurrentPlayingMediaAll
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.services.scrobble.ScrobbleTrack
import com.himyjan.kizzy.feature_rpc_base.services.scrobble.ScrobblerController
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "Kizzy.Scrobbler"

/**
 * Dedicated, always-on foreground service that observes Android media sessions and drives
 * [ScrobblerController] for Last.fm / Libre.fm / ListenBrainz scrobbling.
 *
 * It is fully independent of Discord: it never creates an RPC session, never reads a Discord
 * token, and works in local IPC / OAuth2 / Gateway modes as well as with no login at all.
 *
 * It stays alive while at least one scrobbler is enabled and feeds the controller on media
 * session changes, playback-state changes and metadata changes. The controller owns all
 * dedup/backoff state, so this service can be restarted at any time without double-scrobbling.
 */
@AndroidEntryPoint
class ScrobblerService : Service() {

    @Inject lateinit var scrobblerController: ScrobblerController
    @Inject lateinit var getCurrentPlayingMediaAll: GetCurrentPlayingMediaAll
    @Inject lateinit var logger: Logger

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)

    private lateinit var mediaSessionManager: MediaSessionManager
    private var currentMediaController: MediaController? = null
    private val callbacks = mutableMapOf<String, BoundCallback>()
    private var debounceJob: Job? = null
    private var pollJob: Job? = null

    private data class BoundCallback(
        val controller: MediaController,
        val callback: MediaController.Callback,
    )

    private val activeSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { sessions ->
            onActiveSessionsChanged(sessions)
        }

    override fun onCreate() {
        super.onCreate()
        logger.d(TAG, "onCreate: starting independent scrobbler service")
        startAsForeground()
        mediaSessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        registerSessionListener()
        // Some players emit only sparse media callbacks. A light periodic re-resolution lets
        // ScrobblerController retry a transient now-playing failure within the same song
        // (its identity dedup prevents duplicate submits once a provider has succeeded).
        pollJob = serviceScope.launch {
            while (isActive) {
                delay(MEDIA_POLL_INTERVAL_MS)
                if (isActive && anyScrobblerEnabled()) onMediaChanged()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Exit action from the notification "Exit" button: disable every scrobbler target,
        // cancel in-flight submissions, and suppress watchdog/cold-start restarts until the
        // user re-enables a scrobbler in settings. Previously this only called stopSelf(),
        // so the watchdog or MediaRpcService immediately resumed scrobbling.
        if (intent?.action == Constants.ACTION_STOP_SERVICE) {
            logger.d(TAG, "Exit action received; disabling all scrobblers and stopping service")
            disableAllScrobblers()
            scrobblerController.stopAll()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // Stop when no scrobbler is enabled or the user explicitly exited scrobbling.
        // Re-check on every start so toggling a scrobbler off (and the watchdog restarting
        // the service) cannot leave a phantom service alive.
        if (Prefs[Prefs.SCROBBLER_MANUAL_STOP_SUPPRESSED, false] || !anyScrobblerEnabled()) {
            logger.d(TAG, "Scrobbling stopped or disabled; stopping")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // Seed current state so enabling a scrobbler while music is already playing scrobbles
        // immediately without waiting for the next media callback.
        onMediaChanged()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        logger.d(TAG, "onDestroy: cancelling scrobbler service")
        try {
            mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
        } catch (_: Exception) {
        }
        clearCallbacks()
        debounceJob?.cancel()
        pollJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun registerSessionListener() {
        try {
            mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            mediaSessionManager.addOnActiveSessionsChangedListener(
                activeSessionsChangedListener,
                ComponentName(this, NotificationListener::class.java),
            )
        } catch (e: SecurityException) {
            logger.w(TAG, "No notification access for active media sessions: ${e.message}")
        }
        val sessions = try {
            mediaSessionManager.getActiveSessions(ComponentName(this, NotificationListener::class.java))
        } catch (_: SecurityException) {
            emptyList()
        }
        onActiveSessionsChanged(sessions, isEvent = false)
    }

    private fun onActiveSessionsChanged(sessions: List<MediaController>?, isEvent: Boolean = true) {
        if (!anyScrobblerEnabled()) {
            stopSelf()
            return
        }
        val matching = sessions.orEmpty().filter { it.packageName.orEmpty().isNotEmpty() }
        // Bind a callback per active session. GetCurrentPlayingMediaAll resolves the single
        // top-priority session, but listening to every controller ensures a track change in
        // any player re-triggers resolution.
        val wanted = matching.associate { controller ->
            "${controller.packageName}:${controller.sessionToken.hashCode()}" to controller
        }
        // Drop callbacks whose session is gone.
        val removed = callbacks.keys - wanted.keys
        removed.forEach { key ->
            callbacks.remove(key)?.let {
                try {
                    it.controller.unregisterCallback(it.callback)
                } catch (_: Throwable) {
                }
            }
        }
        // Add callbacks for new sessions.
        for ((key, controller) in wanted) {
            if (callbacks.containsKey(key)) continue
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = onMediaChanged()
                override fun onMetadataChanged(metadata: android.media.MediaMetadata?) = onMediaChanged()
                override fun onSessionDestroyed() = onMediaChanged()
            }
            callbacks[key] = BoundCallback(controller, cb)
            try {
                controller.registerCallback(cb)
            } catch (_: Throwable) {
            }
        }
        currentMediaController = matching.firstOrNull()
        if (isEvent) onMediaChanged()
    }

    private fun clearCallbacks() {
        callbacks.values.forEach { bound ->
            try {
                bound.controller.unregisterCallback(bound.callback)
            } catch (_: Throwable) {
            }
        }
        callbacks.clear()
    }

    /** Debounced media re-resolution; feeds the shared controller with a normalized snapshot. */
    private fun onMediaChanged() {
        debounceJob?.cancel()
        debounceJob = serviceScope.launch {
            delay(MEDIA_CALLBACK_DEBOUNCE_MS)
            if (!isActive || !anyScrobblerEnabled()) return@launch
            val snapshot = withContext(Dispatchers.IO) { resolveSnapshot() }
            if (snapshot != null) {
                scrobblerController.onMediaState(snapshot)
            } else {
                scrobblerController.onMediaState(null)
            }
        }
    }

    private suspend fun resolveSnapshot(): ScrobbleTrack? {
        val media = getCurrentPlayingMediaAll.invoke()
        if (media.appName == null) return null
        val artist = media.artist?.trim()?.takeIf { it.isNotEmpty() }
            ?: media.state?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val title = media.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: media.details?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val playbackState = media.playbackState ?: currentMediaController?.playbackState?.state
        val isPlaying = playbackState == PlaybackState.STATE_PLAYING
        val durationSec = (media.duration / 1_000L).toInt().coerceAtLeast(0)
        val positionSec = (media.position / 1_000L).coerceAtLeast(0L)
        // Prefer the resolved elapsed offset when available; otherwise derive the track start
        // from the current position so the scrobble timestamp reflects the real start time.
        val trackStartTimestamp = media.startOffset?.let { offset ->
            (System.currentTimeMillis() / 1_000L) - offset.inWholeSeconds
        } ?: ((System.currentTimeMillis() / 1_000L) - positionSec)
        return ScrobbleTrack(
            title = title,
            artist = artist,
            album = media.album,
            trackNumber = null,
            durationSec = durationSec,
            isPlaying = isPlaying,
            trackStartTimestamp = trackStartTimestamp,
        )
    }

    @Suppress("DEPRECATION")
    private fun startAsForeground() {
        val restartIntent = Intent(this, ScrobblerService::class.java)
        val restartPending = PendingIntent.getService(
            this, Constants.NOTIFICATION_ID_SCROBBLER + 1, restartIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val exitIntent = Intent(this, ScrobblerService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
        }
        val exitPending = PendingIntent.getService(
            this, Constants.NOTIFICATION_ID_SCROBBLER + 2, exitIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val appIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val appPending = PendingIntent.getActivity(
            this, Constants.NOTIFICATION_ID_SCROBBLER + 3, appIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification = Notification.Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.scrobbler_notification_title))
            .setContentText(getString(R.string.scrobbler_notification_text))
            .setSmallIcon(R.drawable.ic_media_rpc)
            .setOngoing(true)
            .setPriority(Notification.PRIORITY_LOW)
            .setContentIntent(appPending)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_media_rpc),
                    getString(R.string.restart), restartPending,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_media_rpc),
                    getString(R.string.exit), exitPending,
                ).build(),
            )
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    Constants.NOTIFICATION_ID_SCROBBLER,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(Constants.NOTIFICATION_ID_SCROBBLER, notification)
            }
        } catch (e: Exception) {
            logger.w(TAG, "startForeground failed: ${e.message}")
        }
    }

    companion object {
        private const val MEDIA_CALLBACK_DEBOUNCE_MS = 400L
        private const val MEDIA_POLL_INTERVAL_MS = 10_000L

        private val SCROBBLER_ENABLED_KEYS = listOf(
            Prefs.LASTFM_ENABLED,
            Prefs.LIBREFM_ENABLED,
            Prefs.LISTENBRAINZ_ENABLED,
            Prefs.TEALFM_ENABLED,
            Prefs.KOITO_ENABLED,
            Prefs.ROCKSKY_ENABLED,
            Prefs.MALOJA_ENABLED,
            Prefs.PLEROMA_ENABLED,
        )

        /** True when any of the 8 supported scrobblers is enabled. */
        fun anyScrobblerEnabled(): Boolean =
            SCROBBLER_ENABLED_KEYS.any { Prefs[it, false] }

        /** Turns off every scrobbler target and latches suppression on explicit user Exit. */
        fun disableAllScrobblers() {
            Prefs[Prefs.SCROBBLER_MANUAL_STOP_SUPPRESSED] = true
            SCROBBLER_ENABLED_KEYS.forEach { Prefs[it] = false }
        }

        /** Called by settings when the user enables/configures a scrobbler. */
        fun enableAndStart(context: Context) {
            Prefs[Prefs.SCROBBLER_MANUAL_STOP_SUPPRESSED] = false
            startIfEnabled(context)
        }

        /** Starts the scrobbler service when at least one scrobbler is enabled and not exited. */
        fun startIfEnabled(context: Context) {
            if (Prefs[Prefs.SCROBBLER_MANUAL_STOP_SUPPRESSED, false]) return
            if (!anyScrobblerEnabled()) return
            val intent = Intent(context, ScrobblerService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Failed to start ScrobblerService: ${e.message}")
            }
        }

        /** Stops the scrobbler service (e.g. when all scrobblers are disabled). */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, ScrobblerService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
