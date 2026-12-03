package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * Persistent retry queue for failed "single" scrobbles.
 *
 * Failed listens (network drops, 429 rate limits, process restarts) are
 * persisted to [queueFile] as JSON so they are never lost. [drainDue] retries
 * them with exponential backoff, capping at 15 minutes between attempts.
 *
 * "playing_now" updates are never queued — they are ephemeral state and would
 * report the wrong track if retried minutes later.
 *
 * @param queueFile File under filesDir where pending items are stored as JSON.
 * @param json Kotlinx serialization instance for JSON encoding/decoding.
 */
@Singleton
class ScrobbleRetryQueue @Inject constructor(
    private val queueFile: File,
    private val json: Json,
) {

    private val mutex = Mutex()

    /**
     * Adds [item] to the retry queue.
     */
    suspend fun enqueue(item: PendingScrobbleItem) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readUnlocked().toMutableList()
            current.add(item)
            writeUnlocked(current)
        }
    }

    /**
     * Retries all queue entries whose [nextRetryAtEpochMs] is <= [nowEpochMs].
     *
     * @param nowEpochMs Current time in epoch milliseconds (default: now).
     * @param submitBlock Callback that submits a single listen. Returns `true` on
     *   success, `false` when the item should be retried later.
     */
    suspend fun drainDue(
        nowEpochMs: Long = System.currentTimeMillis(),
        submitBlock: suspend (PendingScrobbleItem) -> Boolean,
    ) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readUnlocked()
            if (current.isEmpty()) return@withContext

            val remaining = mutableListOf<PendingScrobbleItem>()
            for (item in current) {
                if (item.nextRetryAtEpochMs > nowEpochMs) {
                    remaining.add(item)
                    continue
                }
                val delivered = submitBlock(item)
                if (!delivered) {
                    val nextAttempt = item.attemptCount + 1
                    val backoffMs = kotlin.math.min(
                        15L * 60_000L,
                        1_000L shl kotlin.math.min(nextAttempt, 10),
                    )
                    remaining.add(
                        item.copy(
                            attemptCount = nextAttempt,
                            nextRetryAtEpochMs = nowEpochMs + backoffMs,
                        ),
                    )
                }
            }
            writeUnlocked(remaining)
        }
    }

    private fun readUnlocked(): List<PendingScrobbleItem> {
        if (!queueFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<PendingScrobbleItem>>(queueFile.readText())
        }.getOrDefault(emptyList())
    }

    private fun writeUnlocked(items: List<PendingScrobbleItem>) {
        queueFile.parentFile?.mkdirs()
        queueFile.writeText(json.encodeToString(items))
    }
}

/**
 * A pending scrobble waiting to be (re)submitted to ListenBrainz.
 *
 * @param id Unique identifier for this scrobble attempt.
 * @param listenedAtEpochSeconds Unix epoch seconds when the track started.
 * @param artistName Artist name.
 * @param trackName Track name.
 * @param releaseName Album/release name (optional).
 * @param mediaPlayer Media player package name (optional).
 * @param durationMs Track duration in milliseconds (optional).
 * @param attemptCount Number of failed submission attempts so far.
 * @param nextRetryAtEpochMs Epoch milliseconds when the next retry is due.
 */
@Serializable
data class PendingScrobbleItem(
    val id: String,
    val listenedAtEpochSeconds: Long,
    val artistName: String,
    val trackName: String,
    val releaseName: String? = null,
    val mediaPlayer: String? = null,
    val durationMs: Long? = null,
    val attemptCount: Int = 0,
    val nextRetryAtEpochMs: Long = 0L,
)

/**
 * Computes the scrobble threshold: half the track duration or 4 minutes,
 * whichever is smaller. For tracks with unknown duration, defaults to 4 minutes.
 *
 * @param durationMs Track duration in milliseconds.
 * @return Threshold in milliseconds; once active listening reaches this, the
 *   track is scrobbled.
 */
fun computeScrobbleThresholdMs(durationMs: Long): Long {
    val fourMinutesMs = 4L * 60L * 1_000L
    return if (durationMs > 0L) {
        kotlin.math.min(durationMs / 2L, fourMinutesMs)
    } else {
        fourMinutesMs
    }
}

/**
 * Mutable state for the currently playing track session.
 *
 * Updated by [MediaSessionScrobbleTracker] as playback progresses.
 *
 * @param sessionKey Unique key identifying this track session
 *   (`packageName|artist|title|durationMs`).
 * @param artist Artist name.
 * @param title Track name.
 * @param album Album/release name (optional).
 * @param mediaPlayer Media player package name.
 * @param durationMs Track duration in milliseconds.
 * @param startedAtEpochSeconds Unix epoch seconds when the track started.
 * @param accumulatedListenedMs Total milliseconds of active listening so far.
 * @param lastTickElapsedMs ElapsedRealtime when the last ticker tick occurred
 *   (null when paused).
 * @param isPlaying Whether the track is currently playing.
 * @param playingNowSent Whether a playing_now update has already been sent.
 * @param scrobbled Whether a permanent scrobble has already been sent.
 */
data class TrackSessionState(
    val sessionKey: String,
    val artist: String,
    val title: String,
    val album: String? = null,
    val mediaPlayer: String? = null,
    val durationMs: Long = 0L,
    val startedAtEpochSeconds: Long,
    val accumulatedListenedMs: Long = 0L,
    val lastTickElapsedMs: Long? = null,
    val isPlaying: Boolean = false,
    val playingNowSent: Boolean = false,
    val scrobbled: Boolean = false,
)
