/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * games_io.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_custom_rpc.components.sheet
import android.content.Context
import android.net.Uri
import com.himyjan.kizzy.data.utils.getFileName
import com.himyjan.kizzy.domain.model.Game
import kotlinx.serialization.json.Json
import java.io.File

/** App-private directory for Console RPC game-list import/export files. */
internal fun Context.gamesDir() =
    // App-scoped storage: filesDir is private to this app, no storage permission needed on any Android version.
    // Covered by <files-path name="files" path="." /> in provider_paths.xml.
    File(this.filesDir, "Games")

/** Serializes [games] to the Console RPC game-list JSON format. */
internal fun List<Game>.toGamesJson(): String =
    json.encodeToString(this)

/** Parses Console RPC game-list JSON into [List][Game], returning empty on any error. */
internal fun String.gamesToList(): List<Game> {
    return try {
        json.decodeFromString(this)
    } catch (ex: Exception) {
        emptyList()
    }
}

/** Picks a game-list JSON file via SAF GetContent and hands the parsed [List][Game] to [onSuccess]. */
internal fun Context.handleGamesImportResult(uri: Uri?, onSuccess: (games: List<Game>) -> Unit) {
    if (uri == null) return
    val fileName = this.getFileName(uri)
    if (!fileName.endsWith(".json")) return

    val file = File(this.cacheDir, "tmp_games.json")
    val inputStream = this.contentResolver.openInputStream(uri)
    inputStream?.use { input ->
        file.outputStream().use { out -> input.copyTo(out) }
    }
    file.readText().gamesToList().takeIf { it.isNotEmpty() }?.let(onSuccess)
}
