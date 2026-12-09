package com.himyjan.kizzy.feature_rpc_base.services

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
) {

    private val stateLock = Any()
    private val sendMutex = Mutex()
    private var lastSentAtMs: Long = 0L

    /** Resets pacing state so the next send is treated as an initial send. */
    fun reset() {
        synchronized(stateLock) {
            lastSentAtMs = 0L
        }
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
        val safeMaxIdleIntervalMs = maxIdleIntervalMs.coerceAtLeast(safeMinIntervalMs)

        val now = System.currentTimeMillis()
        val lastSent = synchronized(stateLock) { lastSentAtMs }
        // Clamp elapsed to >= 0 so system clock adjustments never produce negative/huge waits.
        val elapsed = (now - lastSent).coerceAtLeast(0L)

        if (
            lastSent > 0L &&
            !forceRefresh &&
            !hasMeaningfulChange &&
            elapsed < safeMaxIdleIntervalMs
        ) {
            return@withLock false
        }

        if (lastSent > 0L && elapsed < safeMinIntervalMs) {
            val waitMs = (safeMinIntervalMs - elapsed).coerceAtLeast(0L)
            if (waitMs > 0L) {
                delay(waitMs)
            }
        }

        synchronized(stateLock) {
            lastSentAtMs = System.currentTimeMillis()
        }
        return@withLock true
    }
}