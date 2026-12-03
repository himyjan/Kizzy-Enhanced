package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * Tracks MediaSession playback state and drives ListenBrainz scrobbling.
 *
 * Responsibilities:
 * - Sends [ListenType.PLAYING_NOW] when playback starts (temporary state, no listened_at).
 * - Tracks accumulated active listening time across play/pause/seek.
 * - Fires a permanent [ListenType.SINGLE] scrobble once active listening reaches
 *   the lesser of half the track duration or 4 minutes (240,000 ms).
 * - Queues failed single scrobbles into [ScrobbleRetryQueue] with exponential backoff
 *   (capped at 15 minutes).
 * - Never queues "playing_now" updates (they are ephemeral state).
 *
 * A 2-second ticker runs while [isPlaying] == true so threshold crossing is detected
 * promptly even if the media player does not emit frequent callbacks.
 *
 * @param scrobbleClient Submits listens to ListenBrainz.
 * @param retryQueue Persistent retry queue for failed single scrobbles.
 * @param tokenProvider Supplies the current ListenBrainz user token (suspend function).
 * @param appScope Long-lived coroutine scope for background scrobble/flush work.
 * @param clientVersion App version string sent in submission_client_version (optional).
 */
@Singleton
class MediaSessionScrobbleTracker @Inject constructor(
    private val scrobbleClient: ListenBrainzScrobbleClient,
    private val retryQueue: ScrobbleRetryQueue,
    private val tokenProvider: suspend () -> String?,
    private val appScope: CoroutineScope,
    private val clientVersion: String? = null,
) {

    private var activeTrack: TrackSessionState? = null
    private var tickerJob: Job? = null

    /**
     * Called when MediaSession metadata changes (new track loaded).
     */
    fun onMediaChanged(
        packageName: String,
        metadata: MediaMetadata?,
        playbackState: PlaybackState?,
    ) {
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: return
        val md = metadata ?: return
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: return
        val album = md.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val durationMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)

        // Skip very short clips (under 30s) when duration is known.
        if (durationMs in 1L until 30_000L) {
            stopTicker()
            activeTrack = null
            return
        }

        val sessionKey = "$packageName|$artist|$title|$durationMs"
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowEpochSec = System.currentTimeMillis() / 1_000L

        val current = activeTrack
        if (current == null || current.sessionKey != sessionKey) {
            activeTrack = TrackSessionState(
                sessionKey = sessionKey,
                artist = artist,
                title = title,
                album = album,
                mediaPlayer = packageName,
                durationMs = durationMs,
                startedAtEpochSeconds = nowEpochSec,
                accumulatedListenedMs = 0L,
                lastTickElapsedMs = if (isPlaying) nowElapsed else null,
                isPlaying = isPlaying,
                playingNowSent = false,
                scrobbled = false,
            )
            if (isPlaying) {
                maybeSendPlayingNow()
                startTicker()
            } else {
                stopTicker()
            }
            return
        }

        onPlaybackStateChanged(packageName, playbackState)
    }

    /**
     * Called when MediaSession playback state changes (play/pause/seek/stop).
     */
    fun onPlaybackStateChanged(
        packageName: String,
        playbackState: PlaybackState?,
    ) {
        val track = activeTrack ?: return
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowPlaying = playbackState?.state == PlaybackState.STATE_PLAYING

        val updatedElapsed = if (track.isPlaying && track.lastTickElapsedMs != null) {
            track.accumulatedListenedMs + (nowElapsed - track.lastTickElapsedMs).coerceAtLeast(0L)
        } else {
            track.accumulatedListenedMs
        }

        activeTrack = track.copy(
            mediaPlayer = packageName,
            accumulatedListenedMs = updatedElapsed,
            lastTickElapsedMs = if (nowPlaying) nowElapsed else null,
            isPlaying = nowPlaying,
        )

        if (nowPlaying) {
            maybeSendPlayingNow()
            evaluateThresholdAndScrobble()
            startTicker()
        } else {
            stopTicker()
        }
    }

    /**
     * Drains the retry queue. Call on app launch or when network connectivity returns.
     */
    suspend fun flushPendingRetries() {
        val token = tokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) return
        retryQueue.drainDue { item ->
            val result = scrobbleClient.submitSingleListen(
                token = token,
                listenedAtEpochSeconds = item.listenedAtEpochSeconds,
                artistName = item.artistName,
                trackName = item.trackName,
                releaseName = item.releaseName,
                mediaPlayer = item.mediaPlayer,
                durationMs = item.durationMs,
                clientVersion = clientVersion,
            )
            result is SubmitListenResult.Success
        }
    }

    private fun maybeSendPlayingNow() {
        val track = activeTrack ?: return
        if (track.playingNowSent) return
        activeTrack = track.copy(playingNowSent = true)

        appScope.launch {
            val token = tokenProvider()?.trim().orEmpty()
            if (token.isEmpty()) return@launch
            scrobbleClient.submitPlayingNow(
                token = token,
                artistName = track.artist,
                trackName = track.title,
                releaseName = track.album,
                mediaPlayer = track.mediaPlayer,
                durationMs = track.durationMs,
                clientVersion = clientVersion,
            )
        }
    }

    private fun evaluateThresholdAndScrobble() {
        val track = activeTrack ?: return
        if (track.scrobbled) return

        val nowElapsed = SystemClock.elapsedRealtime()
        val effectiveListenedMs = if (track.isPlaying && track.lastTickElapsedMs != null) {
            track.accumulatedListenedMs + (nowElapsed - track.lastTickElapsedMs).coerceAtLeast(0L)
        } else {
            track.accumulatedListenedMs
        }

        val thresholdMs = computeScrobbleThresholdMs(track.durationMs)
        if (effectiveListenedMs < thresholdMs) return

        activeTrack = track.copy(
            accumulatedListenedMs = effectiveListenedMs,
            lastTickElapsedMs = if (track.isPlaying) nowElapsed else null,
            scrobbled = true,
        )

        val pendingItem = PendingScrobbleItem(
            id = UUID.randomUUID().toString(),
            listenedAtEpochSeconds = track.startedAtEpochSeconds,
            artistName = track.artist,
            trackName = track.title,
            releaseName = track.album,
            mediaPlayer = track.mediaPlayer,
            durationMs = track.durationMs.takeIf { it > 0L },
        )

        appScope.launch {
            val token = tokenProvider()?.trim().orEmpty()
            if (token.isEmpty()) {
                retryQueue.enqueue(pendingItem)
                return@launch
            }

            val result = scrobbleClient.submitSingleListen(
                token = token,
                listenedAtEpochSeconds = pendingItem.listenedAtEpochSeconds,
                artistName = pendingItem.artistName,
                trackName = pendingItem.trackName,
                releaseName = pendingItem.releaseName,
                mediaPlayer = pendingItem.mediaPlayer,
                durationMs = pendingItem.durationMs,
                clientVersion = clientVersion,
            )

            if (result !is SubmitListenResult.Success) {
                retryQueue.enqueue(pendingItem)
            } else {
                // Drain any other pending items now that we have a valid token.
                retryQueue.drainDue { queued ->
                    scrobbleClient.submitSingleListen(
                        token = token,
                        listenedAtEpochSeconds = queued.listenedAtEpochSeconds,
                        artistName = queued.artistName,
                        trackName = queued.trackName,
                        releaseName = queued.releaseName,
                        mediaPlayer = queued.mediaPlayer,
                        durationMs = queued.durationMs,
                        clientVersion = clientVersion,
                    ) is SubmitListenResult.Success
                }
            }
        }
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = appScope.launch {
            while (isActive) {
                delay(2_000L)
                evaluateThresholdAndScrobble()
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }
}

/**
 * Convenience extension to register the scrobble tracker as a MediaController callback.
 *
 * @param packageName Calling app's package name (used as mediaPlayer identifier).
 * @param tracker The scrobble tracker instance.
 * @return The registered callback (keep a reference to unregister later).
 */
fun MediaController.registerScrobbleCallback(
    packageName: String,
    tracker: MediaSessionScrobbleTracker,
): MediaController.Callback {
    val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            tracker.onMediaChanged(packageName, metadata, playbackState)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            tracker.onPlaybackStateChanged(packageName, state)
        }
    }
    registerCallback(callback)
    tracker.onMediaChanged(packageName, metadata, playbackState)
    return callback
}
