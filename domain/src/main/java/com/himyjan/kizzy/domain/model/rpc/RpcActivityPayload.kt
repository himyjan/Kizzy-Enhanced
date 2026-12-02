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

package com.himyjan.kizzy.domain.model.rpc

import kotlin.time.Duration

/**
 * Normalized activity payload produced by a detection source (foreground app,
 * media session, manual/custom RPC) and consumed by the [Presence Engine].
 *
 * Modeled directly on Discord's [Social SDK Activity](https://docs.discord.com/developers/discord-social-sdk/development-guides/setting-rich-presence).
 *
 * This is a pure data carrier — it knows nothing about OAuth tokens, WebSocket
 * transport, or Discord gateway concerns. Detection layers emit these so the
 * Presence Engine can arbitrate them independently of transport.
 *
 * @property name Primary activity name shown on Discord (e.g., app name / track title). → `SetName`
 * @property type Activity type (0 Playing, 1 Streaming, 2 Listening, 3 Watching, 5 Competing…). → `SetType`
 * @property details First secondary line (track title / current action). → `SetDetails`
 * @property detailsUrl Optional URL that makes the [details] text clickable. → `SetDetailsUrl`
 * @property state Second secondary line (artist / session state). → `SetState`
 * @property stateUrl Optional URL that makes the [state] text clickable. → `SetStateUrl`
 * @property applicationId Discord application id to identify with (empty = default app id). → `application_id`
 * @property parentApplicationId Parent application id (for embedded activities). → `parent_application_id`
 * @property startOffset Elapsed offset from now for timestamps start (Duration). → `SetTimestamps`
 * @property endOffset Remaining offset from now for timestamps end (Duration). → `SetTimestamps`
 * @property assets Artwork and hover-label object (large/small image + text + URL). → `SetAssets`
 * @property party Party/group info (id, current/max capacity). → `SetParty`
 * @property secrets Join/spectate tokens for game invites and party joins. → `SetSecrets`
 * @property buttons Up to two custom action buttons (label + url). → ActivityButton
 * @property platform Platform label for the activity. → `SupportedPlatforms`
 * @property flags Activity capability/state flags (joinable/instance/embedded flags).
 * @property url Streaming URL when using a streaming activity type (type = 1).
 * @property statusDisplayType Controls which field (name, details, state) is used in the user's status display text. → `SetStatusDisplayType`
 * @property status Discord member-list status (online / idle / dnd / invisible).
 * @property source Originating detection source (for logging / debugging).
 */
data class RpcActivityPayload(
    val name: String = "",
    val type: Int = 0,
    val details: String? = null,
    val detailsUrl: String? = null,
    val state: String? = null,
    val stateUrl: String? = null,
    val applicationId: String = "",
    val parentApplicationId: String = "",
    val startOffset: Duration? = null,
    val endOffset: Duration? = null,
    val assets: ActivityAssets? = null,
    val party: ActivityParty? = null,
    val secrets: ActivitySecrets? = null,
    val buttons: List<ActivityButton> = emptyList(),
    val platform: String? = null,
    val flags: Int = 0,
    val url: String? = null,
    val statusDisplayType: Int? = null,
    val status: String = "online",
    val source: String = "unknown",
) {
    /** True when there is nothing meaningful to show (presence should be cleared). */
    fun isEmpty(): Boolean = name.isBlank()
}
