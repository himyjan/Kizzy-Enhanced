/*
 *
 * ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * CommonRpc.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.model.rpc.ActivityAssets
import com.himyjan.kizzy.domain.model.rpc.ActivityButton
import com.himyjan.kizzy.domain.model.rpc.ActivityParty
import com.himyjan.kizzy.domain.model.rpc.ActivitySecrets
import kotlin.time.Duration

/**
 * Normalized internal representation of a Discord Rich Presence activity, modeled
 * directly on Discord's [Social SDK Activity](https://docs.discord.com/developers/discord-social-sdk/development-guides/setting-rich-presence).
 *
 * Every field maps 1:1 to Discord's `discordpp::Activity` / gateway payload fields.
 *
 * Every field maps 1:1 to Discord's `discordpp::Activity` / gateway payload fields.
 *
 * Image fields ([largeImage], [smallImage]) hold unresolved [RpcImage] sources that are
 * resolved to Discord asset keys at the gateway layer ([KizzyRPC.resolveImage]).
 * Use [assets] when artwork is already resolved to string keys.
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
 * @property startOffset Elapsed offset from now for the timestamps start field (Duration). → `SetTimestamps`
 * @property endOffset Remaining offset from now for the timestamps end field (Duration). → `SetTimestamps`
 * @property assets Pre-resolved artwork and hover-label object. → `SetAssets`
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
 * @property largeImage Unresolved large artwork source (RpcImage). Resolved at gateway layer.
 * @property smallImage Unresolved small artwork source (RpcImage). Resolved at gateway layer.
 * @property largeText Hover/tooltip text for the large image. → `SetLargeText`
 * @property smallText Hover/tooltip text for the small image. → `SetSmallText`
 * @property largeUrl Click target URL associated with the large image. → `large_url`
 * @property smallUrl Click target URL associated with the small image. → `small_url`
 * @property smallImageChannelUrl Channel URL used when the small image links to a channel.
 * @property packageName Raw package identifier from the source tracker.
 * @property appPackage Clean package name of the source app without legacy prefixes.
 * @property appName Human-readable application name (e.g., "YouTube Music").
 * @property mediaUrl Direct track/video/stream URL when available.
 * @property albumUrl Direct album URL used as a fallback link (media RPC).
 * @property playlistUrl Direct playlist URL preferred for cover/playlist links (media RPC).
 * @property largeTextIsPlaylist `true` when [largeText] holds a playlist name rather than an album.
 * @property channelUrl Direct artist or channel URL used as a final link fallback (media RPC).
 * @property playbackState Android `PlaybackState` constant describing current playback status.
 * @property paused Media RPC only: playback is paused right now.
 * @property pausedPositionMs Media RPC only: where playback was paused (epoch ms).
 * @property partyCurrentSize Current party/lobby size when party metadata is active.
 * @property partyMaxSize Maximum party/lobby size when party metadata is active.
 * @property isMusicMetadata `true` when media session metadata indicates a music track.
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
    /** Unresolved large artwork source (RpcImage). Resolved at gateway layer. */
    val largeImage: RpcImage? = null,
    /** Unresolved small artwork source (RpcImage). Resolved at gateway layer. */
    val smallImage: RpcImage? = null,
    /** Hover/tooltip text for the large image. → `SetLargeText` */
    val largeText: String? = null,
    /** Hover/tooltip text for the small image. → `SetSmallText` */
    val smallText: String? = null,
    /** Click target URL associated with the large image. → `large_url` */
    val largeUrl: String? = null,
    /** Click target URL associated with the small image. → `small_url` */
    val smallUrl: String? = null,
    /** Channel URL used when the small image links to a channel. */
    val smallImageChannelUrl: String? = null,
    /** Raw package identifier from the source tracker. */
    val packageName: String = "",
    /** Clean package name of the source app without legacy prefixes. */
    val appPackage: String = "",
    /** Human-readable application name (e.g., "YouTube Music"). */
    val appName: String = "",
    /** Direct track/video/stream URL when available. */
    val mediaUrl: String? = null,
    val albumUrl: String? = null,
    val playlistUrl: String? = null,
    val largeTextIsPlaylist: Boolean = false,
    val channelUrl: String? = null,
    val playbackState: Int? = null,
    val paused: Boolean = false,
    val pausedPositionMs: Long? = null,
    /** Current party/lobby size when party metadata is active. */
    val partyCurrentSize: Int? = null,
    /** Maximum party/lobby size when party metadata is active. */
    val partyMaxSize: Int? = null,
    /** `true` when media session metadata indicates a music track. */
    val isMusicMetadata: Boolean = false,
) {
    /** Converts this [CommonRpc] into a domain-level [com.himyjan.kizzy.domain.model.rpc.DesiredPresence]. */
    fun toDesiredPresence(): com.himyjan.kizzy.domain.model.rpc.DesiredPresence =
        com.himyjan.kizzy.domain.model.rpc.DesiredPresence(
            name = name,
            type = type,
            details = details,
            detailsUrl = detailsUrl,
            state = state,
            stateUrl = stateUrl,
            applicationId = applicationId,
            parentApplicationId = parentApplicationId,
            startOffset = startOffset,
            endOffset = endOffset,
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

    /** Converts a domain-level [com.himyjan.kizzy.domain.model.rpc.DesiredPresence] into this [CommonRpc]. */
    companion object {
        fun fromDesiredPresence(
            desired: com.himyjan.kizzy.domain.model.rpc.DesiredPresence,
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
                startOffset = desired.startOffset,
                endOffset = desired.endOffset,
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
