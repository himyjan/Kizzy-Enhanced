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

package com.my.kizzy.domain.model.rpc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// data class used for saving/loading/previewing rpc in the app
@Serializable
data class RpcConfig(
    @SerialName("instanceId")
    val instanceId: String = "",
    @SerialName("button1")
    val button1: String = "",
    @SerialName("button1link")
    val button1link: String = "",
    @SerialName("button2")
    val button2: String = "",
    @SerialName("button2link")
    val button2link: String = "",
    @SerialName("song_title")
    val songTitle: String = "",
    @SerialName("artist_name")
    val artistName: String = "",
    @SerialName("album_name")
    val albumName: String = "",
    @SerialName("playback_status_text")
    val playbackStatusText: String = "",
    @SerialName("name")
    val name: String = "",
    @SerialName("status")
    val status: String = "",
    @SerialName("timestampsStart")
    val timestampsStart: String = "",
    @SerialName("timestampsStop")
    val timestampsStop: String = "",
    @SerialName("type")
    val type: String = "",
    @SerialName("large_img")
    val largeImg: String = "",
    @SerialName("small_img")
    val smallImg: String = "",
    @SerialName("url")
    val url: String = "",
    // Clickable field URLs (Discord Social SDK / rich presence). The profile
    // preview uses these to make details/state/image tappable.
    @SerialName("detailsUrl")
    val detailsUrl: String = "",
    @SerialName("stateUrl")
    val stateUrl: String = "",
    @SerialName("largeUrl")
    val largeUrl: String = "",
    @SerialName("smallUrl")
    val smallUrl: String = "",
    // Media RPC only: direct artist/channel URL used when the small image is clicked.
    @SerialName("channelUrl")
    val channelUrl: String = "",
    // Media RPC only: album/playlist links used by the large artwork/text rows.
    @SerialName("albumUrl")
    val albumUrl: String = "",
    @SerialName("playlistUrl")
    val playlistUrl: String = "",
    @SerialName("largeTextIsPlaylist")
    val largeTextIsPlaylist: Boolean = false,
    @SerialName("partyCurrentSize")
    val partyCurrentSize: String = "",
    @SerialName("partyMaxSize")
    val partyMaxSize: String = "",
    @SerialName("platform")
    val platform: String = "",
    // Media RPC only: playback is paused right now, and where it was paused.
    // The preview needs both to freeze the timeline instead of letting the
    // wall clock keep counting while the track is not playing.
    @SerialName("paused")
    val paused: Boolean = false,
    @SerialName("pausedPositionMs")
    val pausedPositionMs: Long? = null,
)