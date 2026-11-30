/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * DesiredPresence.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.domain.model.rpc

/**
 * The single source of truth for what presence *should* be shown on Discord right now.
 *
 * Produced by the [Presence Engine][com.my.kizzy.domain.rpc.PresenceEngine] after
 * arbitrating detection streams, and consumed by the OAuth2 RPC / Gateway layer
 * ([PresenceSender]) for transmission over the WebSocket.
 *
 * Because the engine emits only one [DesiredPresence] at a time, concurrent RPC
 * types (Media / Manual / Custom / App Detection) never fight over the gateway —
 * the arbiter picks the highest-priority active source.
 */
data class DesiredPresence(
    /** Primary activity name shown on Discord (e.g., app name / track title). */
    val name: String = "",
    /** First secondary line (track title / current action). */
    val details: String? = null,
    /** Second secondary line (artist / session state). */
    val state: String? = null,
    /** Discord activity type id (0 Playing, 1 Streaming, 2 Listening, 3 Watching...). */
    val type: Int = 0,
    /** Discord application id to identify with (empty = default app id). */
    val applicationId: String = "",
    /** Large artwork source (app icon / cover art / external URL). */
    val largeImageSource: String? = null,
    /** Small artwork source (channel avatar / player badge). */
    val smallImageSource: String? = null,
    /** Epoch-ms start for the elapsed timeline. */
    val startTimestamp: Long? = null,
    /** Epoch-ms end for the remaining timeline. */
    val endTimestamp: Long? = null,
    /** Discord member-list status (online / idle / dnd / invisible). */
    val status: String = "online",
    /** Originating detection source (for logging / debugging). */
    val source: String = "unknown",
    /** Epoch-ms when this desire was last updated. */
    val updatedAt: Long = System.currentTimeMillis(),
) {
    /** True when there is nothing meaningful to show (presence should be cleared). */
    fun isEmpty(): Boolean = name.isBlank()

    /** Converts a detection-layer payload into an engine-level desire. */
    fun fromPayload(payload: RpcActivityPayload): DesiredPresence =
        copy(
            name = payload.name,
            details = payload.details,
            state = payload.state,
            type = payload.type,
            applicationId = payload.applicationId,
            largeImageSource = payload.largeImageSource,
            smallImageSource = payload.smallImageSource,
            startTimestamp = payload.startTimestamp,
            endTimestamp = payload.endTimestamp,
            status = payload.status,
            source = payload.source,
        )
}
