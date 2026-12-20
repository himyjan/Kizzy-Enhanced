/*
 *
 * ******************************************************************
 * *  *  * ModelStoragePaths.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.storage

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

/**
 * Single source of truth for where local AI models live on disk.
 *
 * All layers (ModelCatalogRepository, ModelDownloadWorker, LocalAiEligibility,
 * LiteRtEngineManager) resolve paths through this helper so E2B/E4B never collide and the
 * flavor-isolated `litertlm_models/` directory is used consistently.
 */
object ModelStoragePaths {

    /** Directory name under `context.filesDir`, isolated per flavor/package. */
    const val MODELS_DIR_NAME = "litertlm_models"

    /** Finalized E2B and E4B file names inside [MODELS_DIR_NAME]. */
    const val E2B_FILE_NAME = "gemma-4-E2B-it.litertlm"
    const val E4B_FILE_NAME = "gemma-4-E4B-it.litertlm"

    private const val PREFS_NAME = "litertlm_storage_prefs"
    private const val KEY_PREFERRED_DIR = "preferred_models_dir"

    /** Persists a chosen model storage directory (such as a mounted SD card directory). */
    fun setPreferredModelsDirectory(context: Context, dir: File?) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (dir == null) {
            prefs.edit().remove(KEY_PREFERRED_DIR).apply()
        } else {
            if (!dir.exists()) dir.mkdirs()
            prefs.edit().putString(KEY_PREFERRED_DIR, dir.absolutePath).apply()
        }
    }

    /** Returns the configured preferred model directory if valid/mounted, else null. */
    fun preferredModelsDirectory(context: Context): File? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedPath = prefs.getString(KEY_PREFERRED_DIR, null)?.takeIf { it.isNotBlank() } ?: return null
        val savedFile = File(savedPath)
        val mountedSdDirs = mountedSdModelDirectories(context).map { it.absolutePath }.toSet()
        val isInternal = savedFile.absolutePath == File(context.filesDir, MODELS_DIR_NAME).absolutePath
        if (!isInternal && savedFile.absolutePath !in mountedSdDirs && savedFile.parentFile?.canWrite() != true) { // Avoid NPE when parentFile is null
            return null
        }
        return savedFile.apply { if (!exists()) mkdirs() }
    }

    /** Returns the active flavor-isolated model directory (SD card if selected & mounted, else internal), creating it if needed. */
    fun modelsDirectory(context: Context): File =
        preferredModelsDirectory(context)
            ?: File(context.filesDir, MODELS_DIR_NAME).apply { if (!exists()) mkdirs() }

    /** Returns the file for a given model fileName inside [MODELS_DIR_NAME]. */
    fun modelFile(context: Context, fileName: String): File = File(modelsDirectory(context), fileName)

    /** HTTP Range resume staging file path (sits beside the final file). */
    fun partFile(context: Context, fileName: String): File =
        File(modelsDirectory(context), "$fileName.part")

    /** True if any finalized model (E2B or E4B) is present and non-empty. */
    fun hasAnyInstalledModel(context: Context): Boolean =
        listOf(E2B_FILE_NAME, E4B_FILE_NAME).any { name ->
            val file = modelFile(context, name)
            file.exists() && file.length() > 0L
        }

    /** Returns a temporary read-grantable FileProvider content URI for [file]. */
    fun contentUriForModel(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /** Attempts to resolve a SAF tree URI to a writable local directory path if exposed by the provider. */
    fun resolveTreeUriToDirectory(context: Context, treeUri: Uri): File? {
        val docId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val parts = docId.split(":", limit = 2)
        if (parts.size != 2) return null
        val volumeId = parts[0]
        val relPath = parts[1].trimStart('/')
        val baseDir = when (volumeId) {
            "primary" -> android.os.Environment.getExternalStorageDirectory()
            else -> context.getExternalFilesDirs(null)
                .filterNotNull()
                .firstOrNull { it.absolutePath.contains(volumeId) }
                ?.let { File("/storage/$volumeId") }
        } ?: return null
        val target = if (relPath.isEmpty()) baseDir else File(baseDir, relPath)
        return target.apply { if (!exists()) mkdirs() }.takeIf { it.exists() && it.canWrite() }
    }

    /** Returns mounted secondary external app-files directories (e.g., removable SD card). */
    @Suppress("DEPRECATION")
    fun mountedSdModelDirectories(context: Context): List<File> =
        ContextCompat.getExternalFilesDirs(context, null)
            .drop(1)
            .filterNotNull()
            .filter { dir ->
                runCatching { Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED }
                    .getOrDefault(false)
            }
            .map { base -> File(base, MODELS_DIR_NAME).apply { if (!exists()) mkdirs() } }
}
