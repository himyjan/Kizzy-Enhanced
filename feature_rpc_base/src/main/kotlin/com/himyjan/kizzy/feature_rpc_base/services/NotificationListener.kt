package com.himyjan.kizzy.feature_rpc_base.services

import android.app.Notification
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.media.session.MediaSession
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.himyjan.kizzy.data.rpc.ActiveGameTracker
import com.himyjan.kizzy.data.rpc.ConsoleAppRegistry
import com.himyjan.kizzy.data.rpc.ConsoleNotificationParser
import com.himyjan.kizzy.data.rpc.NotificationCoverArtStore
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.preference.Prefs

/**
 * Listens for active console notifications and watches over [MediaRpcService] when
 * Media RPC is enabled and not already running.
 */
class NotificationListener : NotificationListenerService() {

    private var watchdogHandler: Handler? = null
    private var watchdogRunnable: Runnable? = null

    companion object {
        private const val WATCHDOG_INTERVAL_MS = 30_000L
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.d(LogTags.NOTIFICATION_LISTENER, "Listener connected")
        startWatchdog()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.d(LogTags.NOTIFICATION_LISTENER, "Listener disconnected")
        stopWatchdog()
        // Without the listener we can't trust cached notification art; clear it so a
        // later reconnect never reuses a stale bitmap from a previous session.
        NotificationCoverArtStore.clear()
    }

    private fun startWatchdog() {
        stopWatchdog()
        val handler = Handler(Looper.getMainLooper())
        watchdogHandler = handler
        val runnable = object : Runnable {
            override fun run() {
                try {
                    checkMediaRpcService()
                } catch (_: Exception) {
                }
                try {
                    checkScrobblerService()
                } catch (_: Exception) {
                }
                if (watchdogHandler === handler) {
                    handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
                }
            }
        }
        watchdogRunnable = runnable
        handler.postDelayed(runnable, WATCHDOG_INTERVAL_MS)
    }

    private fun stopWatchdog() {
        val handler = watchdogHandler
        val runnable = watchdogRunnable
        watchdogRunnable = null
        watchdogHandler = null
        if (handler != null && runnable != null) {
            handler.removeCallbacks(runnable)
        }
    }

    private var lastMediaRpcStartAttemptMs = 0L
    private val mediaRpcStartCooldownMs = 5_000L

    private fun checkMediaRpcService() {
        if (!Prefs[Prefs.MEDIA_RPC_ENABLED, false]) return
        if (AppUtils.mediaRpcRunning()) return
        val now = System.currentTimeMillis()
        if (now - lastMediaRpcStartAttemptMs < mediaRpcStartCooldownMs) return
        lastMediaRpcStartAttemptMs = now

        Log.d(LogTags.NOTIFICATION_LISTENER, "Media RPC is enabled but not running - starting it")
        val intent = Intent(this, MediaRpcService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            Log.w(LogTags.NOTIFICATION_LISTENER, "Failed to start MediaRpcService from watchdog: ${e.message}")
        }
    }

    private var lastScrobblerStartAttemptMs = 0L
    private val scrobblerStartCooldownMs = 5_000L

    /**
     * Keeps the independent scrobbler alive while any scrobble target is enabled. The
     * notification listener is system-bound and stays connected even when every RPC service
     * is stopped, so it is the reliable place to (re)start scrobbling without Discord login.
     */
    private fun checkScrobblerService() {
        if (!ScrobblerService.anyScrobblerEnabled()) {
            ScrobblerService.stop(this)
            return
        }
        if (AppUtils.isServiceClassRunning(ScrobblerService::class.java.name)) return
        val now = System.currentTimeMillis()
        if (now - lastScrobblerStartAttemptMs < scrobblerStartCooldownMs) return
        lastScrobblerStartAttemptMs = now

        Log.d(LogTags.NOTIFICATION_LISTENER, "Scrobbling enabled but service not running - starting it")
        ScrobblerService.startIfEnabled(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        val packageName = sbn?.packageName ?: return
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        // Capture media art independently of console tracking so cover art can be sourced
        // directly from the notification before any remote/search lookup.
        captureMediaNotificationArt(sbn)

        if (!ConsoleAppRegistry.isKnown(packageName, includeSpoofed = true)) return
        val title = ConsoleNotificationParser.pickTitle(
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
        )
        ActiveGameTracker.update(packageName, title)
        Log.d(LogTags.NOTIFICATION_LISTENER, "Console notification from $packageName: game='${title ?: ""}'")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        sbn?.packageName?.let { pkg ->
            ActiveGameTracker.clearIfPackage(pkg)
            // Drop stale art when the media notification goes away so the next track
            // never inherits the previous track's bitmap.
            NotificationCoverArtStore.clearPackage(pkg)
        }
    }

    /**
     * Extracts usable cover art from a media notification (EXTRA_PICTURE / EXTRA_LARGE_ICON)
     * and stores it keyed by (package, title, artist). Runs on the listener's main thread,
     * so work is limited to reading bitmap references — no encoding or disk IO here.
     */
    private fun captureMediaNotificationArt(sbn: StatusBarNotification) {
        val notification = sbn.notification
        val extras = notification.extras

        val hasMediaSession = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java) != null
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION) != null
        }
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        // Only treat it as a media notification when a session token or a track title exists.
        if (!hasMediaSession && title.isNullOrEmpty()) return

        val picture: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable(Notification.EXTRA_PICTURE)
        }
        val largeIcon: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            (notification.getLargeIcon()?.loadDrawable(this) as? BitmapDrawable)?.bitmap
        } else {
            @Suppress("DEPRECATION")
            notification.largeIcon
        }
        val artist = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()

        // Prefer the high-resolution picture, then the large icon. Only store bitmaps that
        // look like genuine cover art — players often put a flat "?" / launcher icon here
        // when a track has no artwork, which must fall back to search instead of being shown.
        val candidate = listOfNotNull(picture, largeIcon)
            .firstOrNull { NotificationCoverArtStore.isUsableCoverArt(it) }
        if (candidate != null) {
            NotificationCoverArtStore.put(sbn.packageName, title, artist, candidate)
        } else {
            // Ensure a previous valid track's art isn't reused when this track has only a
            // placeholder icon.
            NotificationCoverArtStore.put(sbn.packageName, title, artist, null)
        }
    }

    override fun onDestroy() {
        stopWatchdog()
        super.onDestroy()
    }
}