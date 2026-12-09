package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.SystemClock
import java.util.UUID
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

private const val MIN_SCROBBABLE_DURATION_MS = 30_000L
private const val TICKER_INTERVAL_MS = 2_000L

/**
 * Tracks MediaSession playback state and drives ListenBrainz scrobbling.
 *
 * Responsibilities:
 * - Sends [ListenType.PLAYING_NOW] when playback starts (ephemeral; never queued).
 * - Accumulates active listening time across play, pause, seek, and track updates.
 * - Submits a permanent [ListenType.SINGLE] scrobble once active listening reaches
 *   `min(duration / 2, 4 minutes)`.
 * - Enqueues failed [ListenType.SINGLE] submissions into [ScrobbleRetryQueue] for
 *   exponential backoff retries.
 */
@Singleton
class MediaSessionScrobbleTracker @Inject constructor(
    private val scrobbleClient: ListenBrainzScrobbleClient,
    private val retryQueue: ScrobbleRetryQueue,
    private val tokenProvider: suspend () -> String?,
    private val appScope: CoroutineScope,
    private val clientVersion: String? = null,
) {

    private val logger = LoggerFactory.getLogger("MediaSessionScrobbleTracker")

    // Protects activeTrack and tickerJob across MediaController callbacks and coroutines.
    private val stateMutex = Mutex()
    private var activeTrack: TrackSessionState? = null
    private var tickerJob: Job? = null

    /**
     * Handles metadata updates for a media session (new or updated track).
     */
    fun onMediaChanged(
        packageName: String,
        metadata: MediaMetadata?,
        playbackState: PlaybackState?,
    ) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty() || metadata == null) return

        val artist = (
            metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            )?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM)
            ?.trim()?.takeIf { it.isNotEmpty() }
        val durationMs = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)

        // Skip short clips under 30s when duration is known.
        if (durationMs in 1L until MIN_SCROBBABLE_DURATION_MS) {
            appScope.launch {
                stateMutex.withLock {
                    stopTickerLocked()
                    activeTrack = null
                }
            }
            return
        }

        val sessionKey = "$cleanPkg|$artist|$title|$durationMs"
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowEpochSec = System.currentTimeMillis() / 1_000L

        appScope.launch {
            stateMutex.withLock {
                val current = activeTrack
                if (current == null || current.sessionKey != sessionKey) {
                    activeTrack = TrackSessionState(
                        sessionKey = sessionKey,
                        artist = artist,
                        title = title,
                        album = album,
                        mediaPlayer = cleanPkg,
                        durationMs = durationMs,
                        startedAtEpochSeconds = nowEpochSec,
                        accumulatedListenedMs = 0L,
                        lastTickElapsedMs = if (isPlaying) nowElapsed else null,
                        isPlaying = isPlaying,
                        playingNowSent = false,
                        scrobbled = false,
                    )
                    if (isPlaying) {
                        maybeSendPlayingNowLocked()
                        startTickerLocked()
                    } else {
                        stopTickerLocked()
                    }
                    return@withLock
                }

                onPlaybackStateChangedLocked(cleanPkg, playbackState)
            }
        }
    }

    /**
     * Handles playback state changes (play, pause, stop, buffering, seek).
     */
    fun onPlaybackStateChanged(
        packageName: String,
        playbackState: PlaybackState?,
    ) {
        val cleanPkg = packageName.trim()
        appScope.launch {
            stateMutex.withLock {
                onPlaybackStateChangedLocked(cleanPkg, playbackState)
            }
        }
    }

    private fun onPlaybackStateChangedLocked(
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
            mediaPlayer = packageName.ifEmpty { track.mediaPlayer },
            accumulatedListenedMs = updatedElapsed,
            lastTickElapsedMs = if (nowPlaying) nowElapsed else null,
            isPlaying = nowPlaying,
        )

        if (nowPlaying) {
            maybeSendPlayingNowLocked()
            evaluateThresholdAndScrobbleLocked()
            startTickerLocked()
        } else {
            stopTickerLocked()
        }
    }

    /**
     * Drains any queued scrobbles whose retry backoff has elapsed.
     */
    suspend fun flushPendingRetries() {
        val token = try {
            tokenProvider()?.trim().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to resolve token before flushing retry queue: ${e.message}")
            return
        }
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

    private fun maybeSendPlayingNowLocked() {
        val track = activeTrack ?: return
        if (track.playingNowSent) return
        val expectedSessionKey = track.sessionKey

        // Optimistically mark in-flight/sent for this session so rapid ticks don't duplicate.
        activeTrack = track.copy(playingNowSent = true)

        appScope.launch {
            try {
                val token = tokenProvider()?.trim().orEmpty()
                if (token.isEmpty()) {
                    resetPlayingNowFlagIfSameSession(expectedSessionKey)
                    return@launch
                }
                val result = scrobbleClient.submitPlayingNow(
                    token = token,
                    artistName = track.artist,
                    trackName = track.title,
                    releaseName = track.album,
                    mediaPlayer = track.mediaPlayer,
                    durationMs = track.durationMs,
                    clientVersion = clientVersion,
                )
                if (result !is SubmitListenResult.Success) {
                    resetPlayingNowFlagIfSameSession(expectedSessionKey)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to send playing_now update: ${e.message}")
                resetPlayingNowFlagIfSameSession(expectedSessionKey)
            }
        }
    }

    private suspend fun resetPlayingNowFlagIfSameSession(sessionKey: String) {
        stateMutex.withLock {
            val current = activeTrack
            if (current != null && current.sessionKey == sessionKey) {
                activeTrack = current.copy(playingNowSent = false)
            }
        }
    }

    private fun evaluateThresholdAndScrobbleLocked() {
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
            try {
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Scrobble submission failed; queueing item ${pendingItem.id}: ${e.message}")
                try {
                    retryQueue.enqueue(pendingItem)
                } catch (enqueueCancel: CancellationException) {
                    throw enqueueCancel
                } catch (enqueueErr: Exception) {
                    logger.error("Failed to enqueue pending scrobble ${pendingItem.id}: ${enqueueErr.message}")
                }
            }
        }
    }

    private fun startTickerLocked() {
        if (tickerJob?.isActive == true) return
        tickerJob = appScope.launch {
            while (isActive) {
                delay(TICKER_INTERVAL_MS)
                stateMutex.withLock {
                    if (activeTrack?.isPlaying == true) {
                        evaluateThresholdAndScrobbleLocked()
                    } else {
                        stopTickerLocked()
                    }
                }
            }
        }
    }

    private fun stopTickerLocked() {
        tickerJob?.cancel()
        tickerJob = null
    }
}

/**
 * Registers [tracker] on a [MediaController] and seeds initial metadata/playback state.
 *
 * @param packageName Calling media app package name.
 * @param tracker Scrobble tracker instance.
 * @return The registered [MediaController.Callback] so callers can unregister it later.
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