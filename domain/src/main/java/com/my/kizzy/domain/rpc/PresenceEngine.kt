/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * PresenceEngine.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.domain.rpc

import com.my.kizzy.domain.model.rpc.DesiredPresence
import com.my.kizzy.domain.model.rpc.RpcActivityPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive

/**
 * Presence Engine — arbiter and state reducer for Discord Rich Presence.
 *
 * Combines detection streams ([RpcActivityPayload]) from producers
 * (foreground app detector, media detector, manual/custom RPC) into a single
 * [StateFlow<DesiredPresence?>].
 *
 * Applies:
 *   • Deterministic priority rules — manual/pinned > media > foreground app
 *   • Short debounce windows — prevents brief activity flicker
 *   • Payload deduplication — background ticks don't cause redundant gateway writes
 *   • Consistent epoch timestamps — start counts up, end counts down
 *
 * Because the engine emits exactly one [DesiredPresence] at a time, concurrent
 * RPC types share one transport without colliding: App Detection won't stomp
 * Media RPC, and Manual RPC won't stomp App Detection.
 */
class PresenceEngine(
    private val debounceMs: Long = 350L,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {

    /** Latest desired presence arbitrated by the engine. */
    private val _desiredPresence: MutableStateFlow<DesiredPresence?> = MutableStateFlow(null)
    val desiredPresence: StateFlow<DesiredPresence?> = _desiredPresence.asStateFlow()

    /**
     * Binds three detection sources to the arbiter.
     *
     * The combine reduces (manual ?: media ?: foregroundApp) so that the
     * highest-priority active source wins. Output is debounced and
     * deduplicated before being exposed.
     *
     * The launched collection lives as long as [scope] is active; call
     * [shutdown] to stop it.
     */
    @OptIn(FlowPreview::class)
    fun bind(
        manual: Flow<RpcActivityPayload?>,
        media: Flow<RpcActivityPayload?>,
        foregroundApp: Flow<RpcActivityPayload?>,
    ) {
        if (!scope.isActive) return

        combine(manual, media, foregroundApp) { m, me, f ->
            // Deterministic priority: manual/pinned > media > foreground app.
            m ?: me ?: f
        }
            .debounce(debounceMs)
            .distinctUntilChanged()
            .onEach { payload ->
                _desiredPresence.value = payload?.let { p ->
                    DesiredPresence(
                        name = p.name,
                        details = p.details,
                        state = p.state,
                        type = p.type,
                        applicationId = p.applicationId,
                        largeImageSource = p.largeImageSource,
                        smallImageSource = p.smallImageSource,
                        startTimestamp = p.startTimestamp,
                        endTimestamp = p.endTimestamp,
                        status = p.status,
                        source = p.source,
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
            .launchIn(scope)
    }

    /** Stops the arbiter coroutine. Call when the engine is no longer needed. */
    fun shutdown() {
        scope.cancel()
        _desiredPresence.value = null
    }
}
