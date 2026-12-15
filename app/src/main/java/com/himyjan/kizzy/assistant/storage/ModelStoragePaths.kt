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

    /** Returns the flavor-isolated model directory, creating it if needed. */
    fun modelsDirectory(context: Context): File =
        File(context.filesDir, MODELS_DIR_NAME).apply { if (!exists()) mkdirs() }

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
}
