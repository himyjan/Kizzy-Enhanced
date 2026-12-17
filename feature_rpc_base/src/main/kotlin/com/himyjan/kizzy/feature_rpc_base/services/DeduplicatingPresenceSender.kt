/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2026
 * *  * DeduplicatingPresenceSender.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_rpc_base.services

import com.himyjan.kizzy.domain.model.rpc.DesiredPresence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe wrapper around [PresenceSender] that deduplicates identical [DesiredPresence] payloads.
 *
 * Prevents redundant Discord Gateway WebSocket activity updates when presence state remains unchanged.
 * Employs a [Mutex] lock to eliminate concurrent send races and maintains an [AtomicReference]
 * of [lastSent] state.
 */
@Deprecated("Unwired legacy duplicate: KizzyRPC owns deduplication and rate limiting")
class DeduplicatingPresenceSender(
    private val delegate: PresenceSender,
    private val presenceFlow: Flow<DesiredPresence?>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    private val sendMutex = Mutex()
    private val lastSent = AtomicReference<DesiredPresence?>(null)

    /**
     * Starts listening to [presenceFlow] and dispatching deduplicated presence updates.
     */
    fun start() {
        scope.launch {
            presenceFlow.collect { desired ->
                sendDeduplicated(desired)
            }
        }
    }

    /**
     * Evaluates [desired] against [lastSent] under mutex lock protection and delegates to [delegate]
     * only when state changes occur.
     */
    suspend fun sendDeduplicated(desired: DesiredPresence?) {
        sendMutex.withLock {
            val previous = lastSent.get()
            if (arePresencesEqual(previous, desired)) {
                return@withLock
            }

            // Presence changed; dispatch via underlying PresenceSender
            lastSent.set(desired)
            delegate.sendOrClear(desired)
        }
    }

    /**
     * Clears the cached [lastSent] state. Call during Gateway reconnects or service resets.
     */
    suspend fun reset() {
        sendMutex.withLock {
            lastSent.set(null)
        }
    }

    /**
     * Stops the dispatch scope and underlying delegate.
     */
    fun stop() {
        scope.cancel()
        delegate.stop()
    }

    private fun arePresencesEqual(a: DesiredPresence?, b: DesiredPresence?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false

        return a.name == b.name &&
            a.details == b.details &&
            a.state == b.state &&
            a.type == b.type &&
            a.applicationId == b.applicationId &&
            a.assets?.largeImage == b.assets?.largeImage &&
            a.assets?.smallImage == b.assets?.smallImage &&
            a.startOffset == b.startOffset &&
            a.endOffset == b.endOffset &&
            a.status == b.status
    }
}
