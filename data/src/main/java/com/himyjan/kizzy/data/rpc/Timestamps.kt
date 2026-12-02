/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Timestamps.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

/**
 * Epoch-millisecond start and end bounds for a presence timeline.
 */
data class Timestamps(
    val start: Long? = null,
    val end: Long? = null,
)