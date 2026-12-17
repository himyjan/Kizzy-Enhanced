/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Game.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Game(
    @SerialName("platform")
    val platform: String,
    @SerialName("small_image")
    val small_image: String,
    @SerialName("large_image")
    val large_image: String?,
    @SerialName("game_title")
    val game_title: String
)