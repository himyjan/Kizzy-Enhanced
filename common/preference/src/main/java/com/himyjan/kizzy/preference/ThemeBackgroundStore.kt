package com.himyjan.kizzy.preference

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Owns the app-private copy of the transparent background image.
 *
 * The Android Photo Picker only grants temporary read access to the selected URI,
 * so the bytes are copied into `filesDir/theme_backgrounds` immediately on IO and
 * only the local path is persisted. No broad storage permission is requested, and
 * no URI is kept in preferences across process restarts.
 */
object ThemeBackgroundStore {

    private const val DIRECTORY_NAME = "theme_backgrounds"

    /** Copies a Photo Picker URI into app-owned storage and returns the durable path. */
    suspend fun import(context: Context, sourceUri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val directory = File(context.filesDir, DIRECTORY_NAME)
            if (!directory.exists() && !directory.mkdirs()) return@runCatching null

            val mime = context.contentResolver.getType(sourceUri).orEmpty()
            val extension = when {
                mime.contains("webp", ignoreCase = true) -> "webp"
                mime.contains("png", ignoreCase = true) -> "png"
                mime.contains("jpeg", ignoreCase = true) || mime.contains("jpg", ignoreCase = true) -> "jpg"
                else -> "png"
            }
            val target = File(directory, "background_${System.currentTimeMillis()}.$extension")

            val input = context.contentResolver.openInputStream(sourceUri) ?: return@runCatching null
            input.use { stream ->
                FileOutputStream(target).use { output -> stream.copyTo(output) }
            }
            if (!target.exists() || target.length() <= 0L) {
                target.delete()
                return@runCatching null
            }

            // Keep only the newest background to avoid accumulating large images.
            directory.listFiles()?.forEach { file ->
                if (file != target && isOwnedByStore(directory, file)) file.delete()
            }
            target.absolutePath
        }.getOrNull()
    }

    /** Deletes a previously saved background, ignoring paths outside our own directory. */
    suspend fun delete(context: Context, path: String?) = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) return@withContext
        val directory = File(context.filesDir, DIRECTORY_NAME)
        val file = File(path)
        if (isOwnedByStore(directory, file)) {
            if (runCatching { file.delete() }.getOrDefault(false)) Unit
        }
    }

    private fun isOwnedByStore(directory: File, file: File): Boolean = runCatching {
        file.canonicalPath.startsWith(directory.canonicalPath + File.separator)
    }.getOrDefault(false)
}
