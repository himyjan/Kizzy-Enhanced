package com.himyjan.kizzy.feature_rpc_base.services.listenbrainz

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val MAX_RETRY_BACKOFF_MS = 15L * 60_000L
private const val BASE_RETRY_BACKOFF_MS = 1_000L
private const val MAX_PENDING_ITEMS = 500

/**
 * Persistent retry queue for failed [ListenType.SINGLE] scrobbles.
 *
 * Failed listens (network drops, HTTP 429 rate limits, or process restarts) are
 * persisted to [queueFile] as JSON using atomic temp-file replacement so partial
 * writes never corrupt stored items. [drainDue] retries eligible items using
 * exponential backoff capped at 15 minutes.
 *
 * Ephemeral [ListenType.PLAYING_NOW] updates are intentionally never queued.
 *
 * @param queueFile File under `filesDir` where pending items are persisted as JSON.
 * @param json Kotlinx serialization instance used to encode/decode queue entries.
 */
@Singleton
class ScrobbleRetryQueue @Inject constructor(
    private val queueFile: File,
    private val json: Json,
) {

    // Serializes all read-modify-write operations on queueFile across coroutines.
    private val mutex = Mutex()

    /**
     * Appends [item] to the retry queue and bounds total entries to [MAX_PENDING_ITEMS]
     * (dropping oldest entries if exceeded).
     */
    suspend fun enqueue(item: PendingScrobbleItem) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readUnlocked().toMutableList()
            current.add(item)
            val bounded = if (current.size > MAX_PENDING_ITEMS) {
                current.takeLast(MAX_PENDING_ITEMS)
            } else {
                current
            }
            writeUnlocked(bounded)
        }
    }

    /**
     * Retries all queued items whose [PendingScrobbleItem.nextRetryAtEpochMs] is `<= nowEpochMs`.
     *
     * @param nowEpochMs Current time in epoch milliseconds.
     * @param submitBlock Callback that submits a single listen and returns `true` on success
     *   or `false` if it should remain in the queue with an updated backoff schedule.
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

                // Always let coroutine cancellation propagate; treat other failures as retryable.
                val delivered = try {
                    submitBlock(item)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }

                if (!delivered) {
                    val nextAttempt = (item.attemptCount + 1).coerceAtLeast(1)
                    // Cap shift at 10 (1s * 2^10 = 1024s) before clamping to MAX_RETRY_BACKOFF_MS (15m).
                    val shift = nextAttempt.coerceAtMost(10)
                    val backoffMs = kotlin.math.min(
                        MAX_RETRY_BACKOFF_MS,
                        BASE_RETRY_BACKOFF_MS shl shift,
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
        return try {
            json.decodeFromString<List<PendingScrobbleItem>>(queueFile.readText())
        } catch (_: Exception) {
            // If the file is unreadable or malformed, return empty rather than crashing callers.
            emptyList()
        }
    }

    private fun writeUnlocked(items: List<PendingScrobbleItem>) {
        val parent = queueFile.parentFile ?: return
        parent.mkdirs()

        val encoded = json.encodeToString(items)
        val tempFile = File(parent, "${queueFile.name}.${System.nanoTime()}.tmp")
        try {
            tempFile.writeText(encoded)
            try {
                // Attempt atomic move first; fall back to standard replace if unsupported by filesystem.
                Files.move(
                    tempFile.toPath(),
                    queueFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(
                    tempFile.toPath(),
                    queueFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }
}

/**
 * A pending scrobble waiting to be (re)submitted to ListenBrainz.
 *
 * @param id Unique identifier for this scrobble attempt.
 * @param listenedAtEpochSeconds Unix epoch seconds when the track started.
 * @param artistName Artist name.
 * @param trackName Track name.
 * @param releaseName Optional album/release name.
 * @param mediaPlayer Optional media player package name.
 * @param durationMs Optional track duration in milliseconds.
 * @param attemptCount Number of failed submission attempts recorded so far.
 * @param nextRetryAtEpochMs Epoch milliseconds when the next retry is eligible.
 */
@Serializable
data class PendingScrobbleItem(
    @SerialName("id") val id: String,
    @SerialName("listenedAtEpochSeconds") val listenedAtEpochSeconds: Long,
    @SerialName("artistName") val artistName: String,
    @SerialName("trackName") val trackName: String,
    @SerialName("releaseName") val releaseName: String? = null,
    @SerialName("mediaPlayer") val mediaPlayer: String? = null,
    @SerialName("durationMs") val durationMs: Long? = null,
    @SerialName("attemptCount") val attemptCount: Int = 0,
    @SerialName("nextRetryAtEpochMs") val nextRetryAtEpochMs: Long = 0L,
)

/**
 * Computes the scrobble threshold as the lesser of half the track duration or 4 minutes,
 * defaulting to 4 minutes when [durationMs] is unknown (`<= 0`).
 *
 * @param durationMs Track duration in milliseconds.
 * @return Threshold in milliseconds required before submitting a permanent scrobble.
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
 * Mutable tracking state for the currently active track session.
 *
 * @param sessionKey Unique key identifying the session (`packageName|artist|title|durationMs`).
 * @param artist Artist name.
 * @param title Track name.
 * @param album Optional album/release name.
 * @param mediaPlayer Optional media player package name.
 * @param durationMs Track duration in milliseconds.
 * @param startedAtEpochSeconds Unix epoch seconds when playback of this session began.
 * @param accumulatedListenedMs Total active listening time in milliseconds so far.
 * @param lastTickElapsedMs `SystemClock.elapsedRealtime()` at the last active tick, or `null` when paused.
 * @param isPlaying Whether the track is currently in `STATE_PLAYING`.
 * @param playingNowSent Whether a `playing_now` update has been sent for this session.
 * @param scrobbled Whether a permanent `single` scrobble has already been dispatched.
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