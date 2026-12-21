/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * KizzyRepository.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */
package com.himyjan.kizzy.domain.repository

import com.himyjan.kizzy.domain.model.Contributor
import com.himyjan.kizzy.domain.model.Game
import com.himyjan.kizzy.domain.model.release.Release
import com.himyjan.kizzy.domain.model.user.User
import com.himyjan.kizzy.domain.repository.KizzyRepository
import java.io.File

interface KizzyRepository {
    suspend fun getImage(url: String): String?
    suspend fun uploadImage(file: File): String?

    /** Drops cached asset keys/failures when the RPC transport or credentials change. */
    suspend fun clearAssetCache()
    suspend fun getGames(): List<Game>
    suspend fun getUser(userid: String): User
    suspend fun getContributors(): List<Contributor>
    suspend fun checkForUpdate(force: Boolean = false): Release
}
