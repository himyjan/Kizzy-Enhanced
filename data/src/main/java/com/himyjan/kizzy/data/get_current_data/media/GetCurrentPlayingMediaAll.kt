package com.himyjan.kizzy.data.get_current_data.media

import jakarta.inject.Inject

/**
 * Resolves a [RichMediaMetadata] snapshot for the highest-priority active media session
 * enabled in either the Experimental/Manual RPC list or the Media RPC list.
 */
class GetCurrentPlayingMediaAll @Inject constructor(
    private val payloadBuilder: MediaSessionPayloadBuilder,
) {

    /**
     * Resolves the current media session into a [RichMediaMetadata] snapshot, or returns
     * an empty [RichMediaMetadata] if no eligible session is found.
     */
    suspend operator fun invoke(instanceId: String? = null): RichMediaMetadata =
        payloadBuilder.resolveTopSession(
            instanceId = instanceId,
            allowExperimentalApps = true,
        )?.richMetadata ?: RichMediaMetadata()
}