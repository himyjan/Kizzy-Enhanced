/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * GamesResponse.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.remote

import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.data.rpc.PlatformIcons
import com.himyjan.kizzy.domain.model.Game
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GamesResponse(
    @SerialName("label")
    val label: String = "",
    @SerialName("link")
    val link: String? = null,
    @SerialName("title")
    val title: String = "",
)

fun GamesResponse.toGame(): Game {
    val normalizedLabel = label.trim().lowercase()
    return Game(
        platform = when (normalizedLabel) {
            "nintendo" -> PlatformIcons.NINTENDO
            "xbox" -> PlatformIcons.XBOX_LINK
            "ps5" -> PlatformIcons.PS5_LINK
            "ps4" -> PlatformIcons.PS4_LINK
            "android" -> PlatformIcons.ANDROID_LINK
            "ios" -> PlatformIcons.IOS_LINK
            "samsung" -> PlatformIcons.SAMSUNG_LINK
            "droideck" -> PlatformIcons.DROIDDECK_LINK
            "eden" -> PlatformIcons.EDEN_LINK
            else -> PlatformIcons.ANDROID_LINK
        },
        small_image = when (normalizedLabel) {
            "nintendo" -> PlatformIcons.NINTENDO_LINK
            "xbox" -> PlatformIcons.XBOX_LINK
            "ps5" -> PlatformIcons.PS5_LINK
            "ps4" -> PlatformIcons.PS4_LINK
            "android" -> PlatformIcons.ANDROID_LINK
            "ios" -> PlatformIcons.IOS_LINK
            "samsung" -> PlatformIcons.SAMSUNG_LINK
            "droideck" -> PlatformIcons.DROIDDECK_LINK
            "eden" -> PlatformIcons.EDEN_LINK
            else -> PlatformIcons.ANDROID_LINK
        },
        large_image = link,
        game_title = title,
    )
}