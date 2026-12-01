/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * CommonRpc.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.data.rpc

import com.my.kizzy.domain.model.rpc.ActivityAssets
import com.my.kizzy.domain.model.rpc.ActivityButton
import com.my.kizzy.domain.model.rpc.ActivityParty
import com.my.kizzy.domain.model.rpc.ActivitySecrets
import com.my.kizzy.domain.model.rpc.ActivityTimestamps

/**
 * Normalized internal representation of a Discord Rich Presence activity, modeled
 * directly on Discord's [Social SDK Activity](https://docs.discord.com/developers/discord-social-sdk/development-guides/setting-rich-presence).
 *
 * Every field maps 1:1 to Discord's `discordpp::Activity` / gateway payload fields,
 * so this class is the single translation layer between the domain-level
 * [com.my.kizzy.domain.model.rpc.DesiredPresence] and the gateway-level
 * [kizzy.gateway.entities.presence.Activity].
 *
 * @property name Primary activity name displayed on the presence. → `SetName`
 * @property type Discord activity type ID (`0` = Playing, `1` = Streaming, `2` = Listening,
 * `3` = Watching, `5` = Competing). → `SetType`
 * @property details Main activity description (e.g., track title or current action). → `SetDetails`
 * @property detailsUrl Optional URL that makes the [details] text clickable. → `SetDetailsUrl`
 * @property state Secondary status or party state (e.g., "In Queue", "In Competitive Match"). → `SetState`
 * @property stateUrl Optional URL that makes the [state] text clickable. → `SetStateUrl`
 * @property applicationId Application ID associated with the activity. → `application_id`
 * @property parentApplicationId Parent application ID (for embedded activities). → `parent_application_id`
 * @property timestamps Start/end timestamps for elapsed or remaining progress bars. → `SetTimestamps`
 * @property assets Artwork and hover-label object (large/small image + text + URL). → `SetAssets`
 * @property party Party/group info (id, current/max capacity). → `SetParty`
 * @property secrets Join/spectate tokens for game invites and party joins. → `SetSecrets`
 * @property buttons Up to two custom action buttons (label + url). → ActivityButton
 * @property platform Optional platform label for the activity. → `SupportedPlatforms`
 * @property flags Activity capability/state flags (joinable/instance/embedded flags).
 * @property url Streaming URL when using a streaming activity type (type = 1).
 * @property statusDisplayType Controls which field (name, details, state) is used in the
 * user's status display text (`0` = name, `1` = details, `2` = state). → `SetStatusDisplayType`
 * @property status Discord member-list status (online / idle / dnd / invisible).
 * @property source Originating detection source (for logging / debugging).
 * @property songTitle The song title displayed as details (media RPC).
 * @property artistName The artist name displayed as state (media RPC).
 * @property albumName The album name shown as large image hover text (media RPC).
 * @property playbackStatusText The playback status shown as small image hover text (media RPC).
 * @property albumUrl Direct album URL used as a fallback link (media RPC).
 * @property playlistUrl Direct playlist URL preferred for cover/playlist links (media RPC).
 * @property largeTextIsPlaylist `true` when [largeText] holds a playlist name rather than an album.
 * @property channelUrl Direct artist or channel URL used as a final link fallback (media RPC).
 * @property paused Media RPC only: playback is paused right now.
 * @property pausedPositionMs Media RPC only: where playback was paused (epoch ms).
 */
data class CommonRpc(
    val name: String = "",
    val type: Int = 0,
    val details: String? = null,
    val detailsUrl: String? = null,
    val state: String? = null,
    val stateUrl: String? = null,
    val applicationId: String = "",
    val parentApplicationId: String = "",
    val timestamps: ActivityTimestamps? = null,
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
    val songTitle: String? = null,
    val artistName: String? = null,
    val albumName: String? = null,
    val playbackStatusText: String? = null,
    val albumUrl: String? = null,
    val playlistUrl: String? = null,
    val largeTextIsPlaylist: Boolean = false,
    val channelUrl: String? = null,
    val paused: Boolean = false,
    val pausedPositionMs: Long? = null,
) {
    /** Converts this [CommonRpc] into a domain-level [com.my.kizzy.domain.model.rpc.DesiredPresence]. */
    fun toDesiredPresence(): com.my.kizzy.domain.model.rpc.DesiredPresence =
        com.my.kizzy.domain.model.rpc.DesiredPresence(
            name = name,
            type = type,
            details = details,
            detailsUrl = detailsUrl,
            state = state,
            stateUrl = stateUrl,
            applicationId = applicationId,
            parentApplicationId = parentApplicationId,
            timestamps = timestamps,
            assets = assets,
            party = party,
            secrets = secrets,
            buttons = buttons,
            platform = platform,
            flags = flags,
            url = url,
            statusDisplayType = statusDisplayType,
            status = status,
            source = source,
            updatedAt = System.currentTimeMillis(),
        )

    /** Converts a domain-level [com.my.kizzy.domain.model.rpc.DesiredPresence] into this [CommonRpc]. */
    companion object {
        fun fromDesiredPresence(
            desired: com.my.kizzy.domain.model.rpc.DesiredPresence,
        ): CommonRpc =
            CommonRpc(
                name = desired.name,
                type = desired.type,
                details = desired.details,
                detailsUrl = desired.detailsUrl,
                state = desired.state,
                stateUrl = desired.stateUrl,
                applicationId = desired.applicationId,
                parentApplicationId = desired.parentApplicationId,
                timestamps = desired.timestamps,
                assets = desired.assets,
                party = desired.party,
                secrets = desired.secrets,
                buttons = desired.buttons,
                platform = desired.platform,
                flags = desired.flags,
                url = desired.url,
                statusDisplayType = desired.statusDisplayType,
                status = desired.status,
                source = desired.source,
            )
    }
}
