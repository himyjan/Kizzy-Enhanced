package com.himyjan.kizzy.data.get_current_data.media

import jakarta.inject.Inject

/**
 * Use case that resolves a [RichMediaMetadata] snapshot for the highest-priority active
 * media session enabled in either the Experimental/Manual RPC list or the Media RPC list.
 */
class GetCurrentPlayingMediaAll @Inject constructor(
    private val payloadBuilder: MediaSessionPayloadBuilder,
) {

    /**
     * Resolves the current eligible media session into a [RichMediaMetadata] snapshot,
     * or returns an empty [RichMediaMetadata] when no qualifying session is found.
     *
     * @param instanceId Optional RPC instance identifier; blank values are normalized to `null`.
     */
    suspend operator fun invoke(instanceId: String? = null): RichMediaMetadata {
        // Normalize blank instance IDs so scoped preference lookups stay consistent.
        val normalizedInstanceId = instanceId?.trim()?.takeIf { it.isNotEmpty() }
        return payloadBuilder.resolveTopSession(
            instanceId = normalizedInstanceId,
            allowExperimentalApps = true,
        )?.richMetadata ?: RichMediaMetadata()
    }
}