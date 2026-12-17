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
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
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

/**
 * Non-blocking coordinator for Discord Rich Presence updates.
 *
 * Manages dual-phase presence updates with a fast resolution window ([resolutionTimeoutMs]):
 * 1. Immediate Fast Path: If asset key resolution finishes within [resolutionTimeoutMs], a refined
 *    presence with resolved asset keys is emitted right away.
 * 2. Fallback + Async Refinement: If asset resolution exceeds [resolutionTimeoutMs], the current
 *    presence is emitted immediately so updates stay responsive, and a follow-up update is emitted
 *    when background resolution finishes—provided [generationCounter] is still current.
 * 3. Track Skip Isolation: Every incoming presence change increments [generationCounter] so stale
 *    background resolution tasks are discarded.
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

        // Resolve large and small artwork concurrently so neither blocks the other.
        val largeJob = scope.async { resolver.resolve(presence.assets?.largeImage) }
        val smallJob = scope.async { resolver.resolve(presence.assets?.smallImage) }

        val resolvedWithinWindow = withTimeoutOrNull(resolutionTimeoutMs) {
            Pair(largeJob.await(), smallJob.await())
        }

        if (resolvedWithinWindow != null) {
            if (gen == generationCounter.get()) {
                _resolvedPresence.value = presence.withResolvedAssets(
                    largeKey = resolvedWithinWindow.first,
                    smallKey = resolvedWithinWindow.second,
                )
            }
        } else {
            if (gen == generationCounter.get()) {
                _resolvedPresence.value = presence
            }

            scope.launch {
                try {
                    val largeKey = largeJob.await()
                    val smallKey = smallJob.await()

                    if (gen == generationCounter.get()) {
                        _resolvedPresence.value = presence.withResolvedAssets(
                            largeKey = largeKey,
                            smallKey = smallKey,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Ignore background asset resolution errors after fallback emission.
                }
            }
        }
    }

    private fun DesiredPresence.withResolvedAssets(
        largeKey: String?,
        smallKey: String?,
    ): DesiredPresence {
        val currentAssets = assets ?: return this
        return copy(
            assets = currentAssets.copy(
                largeImage = largeKey ?: currentAssets.largeImage,
                smallImage = smallKey ?: currentAssets.smallImage,
            ),
        )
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