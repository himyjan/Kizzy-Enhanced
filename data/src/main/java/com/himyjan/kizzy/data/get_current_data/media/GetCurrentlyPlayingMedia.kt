package com.himyjan.kizzy.data.get_current_data.media

import com.himyjan.kizzy.data.rpc.CommonRpc
import jakarta.inject.Inject

/**
 * Use case that inspects active Android media sessions and resolves a [CommonRpc] payload
 * for the highest-priority app enabled specifically for Media RPC.
 *
 * Unlike [GetCurrentPlayingMediaAll], experimental/manual-only apps are excluded here so
 * standard Media RPC behavior remains predictable.
 */
class GetCurrentPlayingMedia @Inject constructor(
    private val payloadBuilder: MediaSessionPayloadBuilder,
) {

    /**
     * Resolves the active or most recent Media-RPC-enabled session into a [CommonRpc],
     * or returns an empty [CommonRpc] when no eligible session is available.
     *
     * @param instanceId Optional RPC instance identifier; blank values are normalized to `null`.
     */
    suspend operator fun invoke(instanceId: String? = null): CommonRpc {
        // Normalize blank instance IDs so scoped preference keys never use a trailing blank segment.
        val normalizedInstanceId = instanceId?.trim()?.takeIf { it.isNotEmpty() }
        return payloadBuilder.resolveTopSession(
            instanceId = normalizedInstanceId,
            allowExperimentalApps = false,
        )?.commonRpc ?: CommonRpc()
    }
}