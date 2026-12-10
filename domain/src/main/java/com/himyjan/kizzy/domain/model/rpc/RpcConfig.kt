/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * RpcConfig.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.domain.model.rpc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// data class used for saving/loading/previewing rpc in the app
@Serializable
data class RpcConfig(
    @SerialName("instanceId")
    val instanceId: String = "",
    @SerialName("name")
    val name: String = "",
    @SerialName("type")
    val type: String = "",
    @SerialName("songTitle")
    val details: String = "",
    @SerialName("detailsUrl")
    val detailsUrl: String = "",
    @SerialName("artistName")
    val state: String = "",
    @SerialName("stateUrl")
    val stateUrl: String = "",
    @SerialName("applicationId")
    val applicationId: String = "",
    /**
     * Whether [applicationId] should be sent instead of this instance's OAuth2 app.
     * Stored in the config (not a shared preference) so every clone can override it.
     */
    @SerialName("useCustomAppId")
    val useCustomAppId: Boolean = false,
    @SerialName("parentApplicationId")
    val parentApplicationId: String = "",
    /**
     * Whether timestamps are sent for this config. Part of the config so the editor's
     * toggle persists per instance (including clones) instead of using a shared pref.
     */
    @SerialName("enableTimestamps")
    val enableTimestamps: Boolean = true,
    @SerialName("timestampsStart")
    val timestampsStart: String = "",
    @SerialName("timestampsStop")
    val timestampsStop: String = "",
    @SerialName("largeImg")
    val largeImage: String = "",
    @SerialName("albumName")
    val largeText: String = "",
    @SerialName("largeUrl")
    val largeUrl: String = "",
    @SerialName("smallImg")
    val smallImage: String = "",
    @SerialName("playbackStatusText")
    val smallText: String = "",
    @SerialName("smallUrl")
    val smallUrl: String = "",
    @SerialName("partyId")
    val partyId: String = "",
    @SerialName("partyCurrentSize")
    val partyCurrentSize: String = "",
    @SerialName("partyMaxSize")
    val partyMaxSize: String = "",
    @SerialName("secretsJoin")
    val secretsJoin: String = "",
    @SerialName("secretsSpectate")
    val secretsSpectate: String = "",
    @SerialName("secretsMatch")
    val secretsMatch: String = "",
    @SerialName("button1")
    val button1: String = "",
    @SerialName("button1link")
    val button1link: String = "",
    @SerialName("button2")
    val button2: String = "",
    @SerialName("button2link")
    val button2link: String = "",
    @SerialName("platform")
    val platform: String = "",
    @SerialName("flags")
    val flags: String = "",
    @SerialName("url")
    val url: String = "",
    @SerialName("statusDisplayType")
    val statusDisplayType: String = "",
    @SerialName("status")
    val status: String? = null,
    @SerialName("albumUrl")
    val albumUrl: String = "",
    @SerialName("playlistUrl")
    val playlistUrl: String = "",
    @SerialName("channelUrl")
    val channelUrl: String = "",
    @SerialName("largeTextIsPlaylist")
    val largeTextIsPlaylist: Boolean = false,
    // Media RPC only: playback is paused right now, and where it was paused.
    // The preview needs both to freeze the timeline instead of letting the
    // wall clock keep counting while the track is not playing.
    @SerialName("paused")
    val paused: Boolean = false,
    @SerialName("pausedPositionMs")
    val pausedPositionMs: Long? = null,
    // When true, timestamps (start/stop) stay fixed instead of being refreshed
    // on each presence send, so the Discord timeline does not keep moving.
    @SerialName("freezeTimeline")
    val freezeTimeline: Boolean = false,
    // When true, the current lyric line is appended to presence details (Media RPC)
    // or substituted for {{lyrics}} in templates (Manual RPC). Stored per instance so
    // clones keep their own lyrics setting instead of sharing a preference key.
    @SerialName("showLyrics")
    val showLyrics: Boolean = false,
)
