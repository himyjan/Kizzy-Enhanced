/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Qualifier.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.remote

import jakarta.inject.Qualifier

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class Base

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class Discord

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class GitHub

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class Imgur

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class GamesApi