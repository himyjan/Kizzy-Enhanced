/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * utils.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_custom_rpc.components.sheet
import androidx.compose.ui.graphics.vector.ImageVector
import com.himyjan.kizzy.resources.R
import androidx.compose.ui.res.vectorResource

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.data.utils.getFileName
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.preference.Prefs
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FilenameFilter

internal val FILE_FILTER = FilenameFilter { _: File?, f: String ->
    f.endsWith(".json")
}

internal fun Context.dir() =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        File(this.filesDir, "Configs")
    else {
        val selected = Prefs[Prefs.CONFIGS_DIRECTORY, Constants.DOWNLOADS_DIRECTORY]
        if (selected == Constants.DOWNLOADS_DIRECTORY)
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Kizzy"
            )
        else
            File(this.filesDir, "Configs")
    }

internal fun Context.handleUriResult(uri: Uri?, onSuccess: (json: String) -> Unit) {
    if (uri == null)
        return
    val fileName = this.getFileName(uri)
    if (!fileName.endsWith(".json"))
        return

    val file = File(this.cacheDir, "tmp.json")
    val inputStream = this.contentResolver.openInputStream(uri)
    inputStream?.use { input ->
        file.outputStream().use { out ->
            input.copyTo(out)
        }
    }
    file.readText().also { json ->
        onSuccess(json)
    }
}

internal val json = Json {
    ignoreUnknownKeys = true
}

internal fun RpcConfig.dataToString(): String {
    return json.encodeToString(this)
}

internal fun String.stringToData(): RpcConfig {
    return try {
        json.decodeFromString(this)
    } catch (ex: Exception) {
        RpcConfig()
    }
}
