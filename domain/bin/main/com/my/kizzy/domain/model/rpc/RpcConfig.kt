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
    @SerialName("name")
    val name: String = "",
    @SerialName("type")
    val type: String = "",
    @SerialName("details")
    val details: String = "",
    @SerialName("detailsUrl")
    val detailsUrl: String = "",
    @SerialName("state")
    val state: String = "",
    @SerialName("stateUrl")
    val stateUrl: String = "",
    @SerialName("applicationId")
    val applicationId: String = "",
    @SerialName("parentApplicationId")
    val parentApplicationId: String = "",
    @SerialName("timestampsStart")
    val timestampsStart: String = "",
    @SerialName("timestampsStop")
    val timestampsStop: String = "",
    @SerialName("largeImg")
    val largeImg: String = "",
    @SerialName("largeText")
    val largeText: String = "",
    @SerialName("largeUrl")
    val largeUrl: String = "",
    @SerialName("smallImg")
    val smallImg: String = "",
    @SerialName("smallText")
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
    val status: String = "",
    @SerialName("songTitle")
    val songTitle: String = "",
    @SerialName("artistName")
    val artistName: String = "",
    @SerialName("albumName")
    val albumName: String = "",
    @SerialName("playbackStatusText")
    val playbackStatusText: String = "",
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
)
