/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * RpcActivityPayload.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.domain.model.rpc

/**
 * Normalized activity payload produced by a detection source (foreground app,
 * media session, manual/custom RPC) and consumed by the [Presence Engine].
 *
 * This is a pure data carrier — it knows nothing about OAuth tokens, WebSocket
 * transport, or Discord gateway concerns. Detection layers emit these so the
 * Presence Engine can arbitrate them independently of transport.
 *
 * @property name Primary activity name shown on Discord (e.g., app name / track title).
 * @property details First secondary line (track title / current action).
 * @property state Second secondary line (artist / session state).
 * @property type Discord activity type id (0 Playing, 1 Streaming, 2 Listening, 3 Watching...).
 * @property applicationId Discord application id to identify with (empty = default app id).
 * @property largeImageSource Large artwork source (app icon / cover art / external URL).
 * @property smallImageSource Small artwork source (channel avatar / player badge).
 * @property startTimestamp Epoch-ms start for the elapsed timeline.
 * @property endTimestamp Epoch-ms end for the remaining timeline.
 * @property status Discord member-list status (online / idle / dnd / invisible).
 * @property source Originating detection source (for logging / debugging).
 */
data class RpcActivityPayload(
    val name: String = "",
    val details: String? = null,
    val state: String? = null,
    val type: Int = 0,
    val applicationId: String = "",
    val largeImageSource: String? = null,
    val smallImageSource: String? = null,
    val startTimestamp: Long? = null,
    val endTimestamp: Long? = null,
    val status: String = "online",
    val source: String = "unknown",
) {
    /** True when there is nothing meaningful to show (presence should be cleared). */
    fun isEmpty(): Boolean = name.isBlank()
}
