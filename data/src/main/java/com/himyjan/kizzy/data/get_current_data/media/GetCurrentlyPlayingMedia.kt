package com.himyjan.kizzy.data.get_current_data.media

import com.himyjan.kizzy.data.rpc.CommonRpc
import jakarta.inject.Inject

/**
 * Inspects active Android media sessions and resolves a [CommonRpc] payload for the
 * highest-priority enabled media application.
 */
class GetCurrentPlayingMedia @Inject constructor(
    private val payloadBuilder: MediaSessionPayloadBuilder,
) {

    /**
     * Resolves the currently active or most recent media-RPC-enabled session into a [CommonRpc],
     * or returns an empty [CommonRpc] when no eligible session is available.
     */
    suspend operator fun invoke(instanceId: String? = null): CommonRpc =
        payloadBuilder.resolveTopSession(
            instanceId = instanceId,
            allowExperimentalApps = false,
        )?.commonRpc ?: CommonRpc()
}