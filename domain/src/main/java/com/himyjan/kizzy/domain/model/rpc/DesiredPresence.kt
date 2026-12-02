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

package com.himyjan.kizzy.domain.model.rpc

import kotlin.time.Duration

/**
 * The single source of truth for what presence *should* be shown on Discord right now.
 *
 * Modeled directly on Discord's [Social SDK Activity](https://docs.discord.com/developers/discord-social-sdk/development-guides/setting-rich-presence)
 * so every field maps 1:1 to `discordpp::Activity` setters:
 *
 * - [name] → `SetName`
 * - [type] → `SetType`
 * - [details] → `SetDetails`
 * - [detailsUrl] → `SetDetailsUrl`
 * - [state] → `SetState`
 * - [stateUrl] → `SetStateUrl`
 * - [applicationId] → `ParentApplicationId` / `application_id`
 * - [startOffset] / [endOffset] → `SetTimestamps` (Duration offset from now)
 * - [assets] → `SetAssets`
 * - [party] → `SetParty`
 * - [secrets] → `SetSecrets`
 * - [buttons] → up to two custom action buttons
 * - [platform] → `SupportedPlatforms`
 * - [statusDisplayType] → `SetStatusDisplayType`
 * - [url] → streaming URL (type = 1)
 *
 * Produced by the [Presence Engine][com.himyjan.kizzy.domain.rpc.PresenceEngine] after
 * arbitrating detection streams, and consumed by the OAuth2 RPC / Gateway layer
 * ([PresenceSender]) for transmission over the WebSocket.
 *
 * Because the engine emits only one [DesiredPresence] at a time, concurrent RPC
 * types (Media / Manual / Custom / App Detection) never fight over the gateway —
 * the arbiter picks the highest-priority active source.
 */
data class DesiredPresence(
    /** Primary activity name shown on Discord (e.g., app name / track title). → `SetName` */
    val name: String = "",
    /** Activity type (0 Playing, 1 Streaming, 2 Listening, 3 Watching, 5 Competing…). → `SetType` */
    val type: Int = 0,
    /** Main activity description of what the user is currently doing. → `SetDetails` */
    val details: String? = null,
    /** Optional URL that makes the [details] text clickable. → `SetDetailsUrl` */
    val detailsUrl: String? = null,
    /** Secondary status or party state (e.g., "In Queue", "In Competitive Match"). → `SetState` */
    val state: String? = null,
    /** Optional URL that makes the [state] text clickable. → `SetStateUrl` */
    val stateUrl: String? = null,
    /** Application ID associated with the activity (empty = default app id). → `application_id` */
    val applicationId: String = "",
    /** Parent application ID (for embedded activities). → `parent_application_id` */
    val parentApplicationId: String = "",
    /**
     * Elapsed offset from now for the timestamps start field (epoch seconds).
     * Set when Discord should count upward from a start instant.
     * Negative values indicate the start is in the future.
     */
    val startOffset: Duration? = null,
    /**
     * Remaining offset from now for the timestamps end field (epoch seconds).
     * Set when Discord should count downward toward an end instant.
     * Negative values indicate the end is in the past.
     */
    val endOffset: Duration? = null,
    /** Artwork and hover-label object (large/small image + text + URL). → `SetAssets` */
    val assets: ActivityAssets? = null,
    /** Party/group info (id, current/max capacity). → `SetParty` */
    val party: ActivityParty? = null,
    /** Join/spectate tokens for game invites and party joins. → `SetSecrets` */
    val secrets: ActivitySecrets? = null,
    /** Up to two custom action buttons (label + url). → ActivityButton */
    val buttons: List<ActivityButton> = emptyList(),
    /** Platform flags controlling where join buttons/activities apply. → `SupportedPlatforms` */
    val platform: String? = null,
    /** Activity capability/state flags (joinable/instance/embedded flags). */
    val flags: Int = 0,
    /** Streaming URL when using a streaming activity type (type = 1). */
    val url: String? = null,
    /** Controls which field (name, details, state) is used in the user's status display text. → `SetStatusDisplayType` */
    val statusDisplayType: Int? = null,
    /** Discord member-list status (online / idle / dnd / invisible). null = let Discord decide. */
    val status: String? = null,
    /** Originating detection source (for logging / debugging). */
    val source: String = "unknown",
    /** Epoch-ms when this desire was last updated (internal bookkeeping, not sent to Discord). */
    val updatedAt: Long = System.currentTimeMillis(),
) {
    /** True when there is nothing meaningful to show (presence should be cleared). */
    fun isEmpty(): Boolean = name.isBlank()

    /** Converts a detection-layer payload into an engine-level desire. */
    fun fromPayload(payload: RpcActivityPayload): DesiredPresence =
        copy(
            name = payload.name,
            type = payload.type,
            details = payload.details,
            detailsUrl = payload.detailsUrl,
            state = payload.state,
            stateUrl = payload.stateUrl,
            applicationId = payload.applicationId,
            parentApplicationId = payload.parentApplicationId,
            startOffset = payload.startOffset,
            endOffset = payload.endOffset,
            assets = payload.assets,
            party = payload.party,
            secrets = payload.secrets,
            buttons = payload.buttons,
            platform = payload.platform,
            flags = payload.flags,
            url = payload.url,
            statusDisplayType = payload.statusDisplayType,
            status = payload.status,
            source = payload.source,
        )
}

/**
 * Artwork and hover-label object for a Discord activity, matching `assets`.
 *
 * Image fields accept an uploaded asset key or an external image URL.
 * Text fields are hover/tooltips; URL fields make the image clickable.
 */
data class ActivityAssets(
    /** Uploaded asset key or external image URL for the main/large artwork. → `SetLargeImage` */
    val largeImage: String? = null,
    /** Hover/tooltip text for the large image. → `SetLargeText` */
    val largeText: String? = null,
    /** Click target URL associated with the large image. → `large_url` */
    val largeUrl: String? = null,
    /** Uploaded asset key or external image URL for the secondary/corner artwork. → `SetSmallImage` */
    val smallImage: String? = null,
    /** Hover/tooltip text for the small image. → `SetSmallText` */
    val smallText: String? = null,
    /** Click target URL associated with the small image. → `small_url` */
    val smallUrl: String? = null,
)

/**
 * Party/group info for a Discord activity, matching `party`.
 *
 * The (x of y) party counter renders alongside [state] when size is provided.
 */
data class ActivityParty(
    /** Identifier shared by members of the same party so invites/joins work consistently. → Party ID (id) */
    val id: String = "kizzy",
    /** Current party size. → Party Size current */
    val currentSize: Int = 0,
    /** Maximum party capacity. → Party Size max */
    val maxSize: Int = 0,
)

/**
 * Join/spectate tokens for game invites and party joins, matching `secrets`.
 */
data class ActivitySecrets(
    /** Secret token used when accepting a join request or joining a party. → `SetJoin` */
    val join: String? = null,
    /** Secret token used for spectating. → spectate */
    val spectate: String? = null,
    /** Secret token used for match info. → match */
    val match: String? = null,
)

/**
 * One custom action button for a Discord activity, matching `ActivityButton`.
 *
 * Discord allows up to two buttons per activity.
 */
data class ActivityButton(
    /** Button label text. → `SetLabel` */
    val label: String,
    /** Button target URL. → `SetUrl` */
    val url: String,
)
