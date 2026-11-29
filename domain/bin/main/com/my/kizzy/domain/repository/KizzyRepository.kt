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
package com.my.kizzy.domain.repository

import com.my.kizzy.domain.model.Contributor
import com.my.kizzy.domain.model.Game
import com.my.kizzy.domain.model.release.Release
import com.my.kizzy.domain.model.user.User
import java.io.File

/**
 * Domain boundary contract for remote and local data operations in `:domain`.
 *
 * Implementations live in `:data` and handle transport details (such as fetching GitHub
 * `release.json` manifests, full APK metadata, and per-ABI delta info for `Release`).
 */
interface KizzyRepository {
    /** Resolves an image [url] and returns a usable media string/URL, or `null` if unavailable. */
    suspend fun getImage(url: String): String?

    /** Uploads a local image [file] and returns its remote URL/identifier, or `null` on failure. */
    suspend fun uploadImage(file: File): String?

    /** Fetches the list of supported games/activities. */
    suspend fun getGames(): List<Game>

    /** Fetches profile details for the given Discord [userid]. */
    suspend fun getUser(userid: String): User

    /** Fetches contributors for the project. */
    suspend fun getContributors(): List<Contributor>

    /**
     * Checks remote release metadata and returns a [Release] descriptor (including full APK and
     * optional per-ABI delta metadata when exposed by [Release]).
     */
    suspend fun checkForUpdate(): Release
}
