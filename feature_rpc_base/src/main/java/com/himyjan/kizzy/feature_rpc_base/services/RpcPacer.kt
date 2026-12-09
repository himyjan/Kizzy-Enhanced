package com.himyjan.kizzy.feature_rpc_base.services

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates RPC dispatch pacing across concurrent callers:
 * - Enforces at least [minIntervalMs] (default 500 ms) between sends when changed or forced.
 * - Skips redundant sends when unchanged until [maxIdleIntervalMs] (default 14,500 ms) elapses.
 */
class RpcPacer(
    private val minIntervalMs: Long = 500L,
    private val maxIdleIntervalMs: Long = 14_500L,
    private val debugTag: String? = null,
) {

    private val stateLock = Any()
    private val sendMutex = Mutex()
    private var lastSentAtMs: Long = 0L

    /** Resets pacing state so the next send is treated as an initial send. */
    fun reset() {
        synchronized(stateLock) {
            lastSentAtMs = 0L
        }
        debugTag?.let { Log.d(it, "RpcPacer reset") }
    }

    /**
     * Acquires permission to send an RPC payload, sleeping [minIntervalMs] if needed.
     * Returns `false` if the payload is unchanged and within [maxIdleIntervalMs].
     */
    suspend fun acquireSendSlot(
        hasMeaningfulChange: Boolean,
        forceRefresh: Boolean = false,
    ): Boolean = sendMutex.withLock {
        val safeMinIntervalMs = minIntervalMs.coerceAtLeast(0L)
        // Ensure maxIdleIntervalMs is never shorter than minIntervalMs.
        val safeMaxIdleIntervalMs = maxIdleIntervalMs.coerceAtLeast(safeMinIntervalMs)

        val now = System.currentTimeMillis()
        val lastSent = synchronized(stateLock) { lastSentAtMs }
        // Clamp elapsed to >= 0 so clock adjustments never cause negative or oversized waits.
        val elapsed = (now - lastSent).coerceAtLeast(0L)

        // Suppress redundant updates while playback/metadata is unchanged within the idle window.
        if (
            lastSent > 0L &&
            !forceRefresh &&
            !hasMeaningfulChange &&
            elapsed < safeMaxIdleIntervalMs
        ) {
            debugTag?.let {
                Log.v(it, "RpcPacer skipped (unchanged, elapsed=${elapsed}ms < ${safeMaxIdleIntervalMs}ms)")
            }
            return@withLock false
        }

        // Enforce minimum spacing between back-to-back allowed sends.
        if (lastSent > 0L && elapsed < safeMinIntervalMs) {
            val waitMs = (safeMinIntervalMs - elapsed).coerceAtLeast(0L)
            if (waitMs > 0L) {
                delay(waitMs)
            }
        }

        val sentAt = System.currentTimeMillis()
        synchronized(stateLock) {
            lastSentAtMs = sentAt
        }

        debugTag?.let {
            val reason = when {
                lastSent == 0L -> "initial"
                forceRefresh -> "forceRefresh"
                hasMeaningfulChange -> "changed"
                else -> "idleExpired(${elapsed}ms)"
            }
            Log.d(it, "RpcPacer granted ($reason)")
        }
        return@withLock true
    }
}