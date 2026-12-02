/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2026
 * *  * RichPresenceCoordinator.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.model.rpc.DesiredPresence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Non-blocking coordinator for Discord Rich Presence updates.
 *
 * Manages dual-phase presence updates with a fast 120ms resolution window:
 * 1. Immediate Fast Path: If asset key resolution takes longer than [resolutionTimeoutMs] (120ms),
 *    an immediate fallback update with external keys or un-resolved assets is emitted so presence updates stay instant.
 * 2. Async Refinement: When background asset resolution completes, if no newer track skip or state update has occurred
 *    (validated by [generationCounter]), a second refined presence update with `mp:attachments/...` keys is emitted.
 * 3. Track Skip Isolation: Every incoming presence change increments [generationCounter]. Delayed resolution tasks
 *    belonging to stale generations are automatically discarded.
 */
class RichPresenceCoordinator(
    private val resolver: DiscordAssetKeyResolver,
    private val resolutionTimeoutMs: Long = 120L,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    private val generationCounter = AtomicLong(0L)
    private val _resolvedPresence = MutableStateFlow<DesiredPresence?>(null)

    /**
     * Observable flow emitting non-blocking, generation-guarded [DesiredPresence] updates.
     */
    val resolvedPresence: StateFlow<DesiredPresence?> = _resolvedPresence.asStateFlow()

    /**
     * Subscribes to a stream of [DesiredPresence] inputs and coordinates dual-phase resolution.
     */
    fun start(sourceFlow: Flow<DesiredPresence?>) {
        scope.launch {
            sourceFlow.collect { raw ->
                onNewPresence(raw)
            }
        }
    }

    /**
     * Processes a single [DesiredPresence] change with generation tracking and fast timeout window.
     */
    suspend fun onNewPresence(presence: DesiredPresence?) {
        if (presence == null || presence.isEmpty()) {
            generationCounter.incrementAndGet()
            _resolvedPresence.value = null
            return
        }

        val gen = generationCounter.incrementAndGet()

        // 1. Dual async resolution for large and small artwork keys
        val largeJob = scope.async { resolver.resolve(presence.assets?.largeImage) }
        val smallJob = scope.async { resolver.resolve(presence.assets?.smallImage) }

        // 2. Attempt quick resolution within 120ms resolution window
        val timedOut = withTimeoutOrNull(resolutionTimeoutMs) {
            val largeKey = largeJob.await()
            val smallKey = smallJob.await()
            Pair(largeKey, smallKey)
        }

        if (timedOut != null) {
            // Fast Path: Assets resolved within 120ms! Emit refined presence immediately.
            val largeKey = timedOut.first
            val smallKey = timedOut.second
            if (gen == generationCounter.get()) {
                val updated = presence.copy(
                    assets = presence.assets?.copy(
                        largeImage = largeKey ?: presence.assets?.largeImage,
                        smallImage = smallKey ?: presence.assets?.smallImage,
                    ),
                )
                _resolvedPresence.value = updated
            }
        } else {
            // Fallback Path: Resolution exceeded 120ms. Emit current presence immediately.
            if (gen == generationCounter.get()) {
                _resolvedPresence.value = presence
            }

            // Await full background resolution and push second update if generation is still current
            scope.launch {
                try {
                    val largeKey = largeJob.await()
                    val smallKey = smallJob.await()

                    if (gen == generationCounter.get()) {
                        val updated = presence.copy(
                            assets = presence.assets?.copy(
                                largeImage = largeKey ?: presence.assets?.largeImage,
                                smallImage = smallKey ?: presence.assets?.smallImage,
                            ),
                        )
                        _resolvedPresence.value = updated
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Ignore resolution errors
                }
            }
        }
    }

    /**
     * Invalidates in-flight resolution jobs, increments generation token, and clears active presence.
     */
    fun invalidate() {
        generationCounter.incrementAndGet()
        _resolvedPresence.value = null
    }

    /**
     * Stops the coordinator scope and cancels any pending coroutine tasks.
     */
    fun stop() {
        invalidate()
        scope.cancel()
    }
}
