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

package com.himyjan.kizzy.domain.rpc

import com.himyjan.kizzy.domain.model.rpc.DesiredPresence
import com.himyjan.kizzy.domain.model.rpc.RpcActivityPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * Arbitrates [RpcActivityPayload] streams from manual/custom, media, and foreground-app
 * producers into a single debounced, deduplicated [StateFlow<DesiredPresence?>].
 *
 * Priority order: `manual > media > foregroundApp`.
 */
@Deprecated("Unwired legacy duplicate: KizzyRPC owns the live presence pipeline")
class PresenceEngine(
    private val debounceMs: Long = 350L,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {

    init {
        require(debounceMs >= 0L) { "debounceMs must be non-negative, got $debounceMs" }
    }

    private val _desiredPresence = MutableStateFlow<DesiredPresence?>(null)
    val desiredPresence: StateFlow<DesiredPresence?> = _desiredPresence.asStateFlow()

    private var bindJob: Job? = null

    /**
     * Binds [manual], [media], and [foregroundApp] payload flows into the arbiter.
     * Cancels any previously active binding so duplicate collectors are never stacked.
     */
    @OptIn(FlowPreview::class)
    fun bind(
        manual: Flow<RpcActivityPayload?>,
        media: Flow<RpcActivityPayload?>,
        foregroundApp: Flow<RpcActivityPayload?>,
    ) {
        if (!scope.isActive) return

        bindJob?.cancel()
        bindJob = combine(manual, media, foregroundApp) { manualPayload, mediaPayload, foregroundPayload ->
            manualPayload ?: mediaPayload ?: foregroundPayload
        }
            .debounce(debounceMs)
            .distinctUntilChanged()
            .onEach { payload ->
                _desiredPresence.value = payload?.let { p ->
                    DesiredPresence(
                        name = p.name,
                        type = p.type,
                        details = p.details,
                        detailsUrl = p.detailsUrl,
                        state = p.state,
                        stateUrl = p.stateUrl,
                        applicationId = p.applicationId,
                        parentApplicationId = p.parentApplicationId,
                        startOffset = p.startOffset,
                        endOffset = p.endOffset,
                        assets = p.assets,
                        party = p.party,
                        secrets = p.secrets,
                        buttons = p.buttons,
                        platform = p.platform,
                        flags = p.flags,
                        url = p.url,
                        statusDisplayType = p.statusDisplayType,
                        status = p.status,
                        source = p.source,
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
            .launchIn(scope)
    }

    /** Stops active flow arbitration and clears the current [desiredPresence]. */
    fun shutdown() {
        bindJob?.cancel()
        bindJob = null
        scope.cancel()
        _desiredPresence.value = null
    }
}