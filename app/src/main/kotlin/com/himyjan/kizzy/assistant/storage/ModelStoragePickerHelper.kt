/*
 *
 * ******************************************************************
 * *  *  * ModelStoragePickerHelper.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.storage

import android.content.Context
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/** Outcome of picking an existing `.litertlm` file or choosing a custom model directory. */
sealed interface ModelPickerOutcome {
    /** A picked file was imported into the managed `litertlm_models/` folder. */
    data class ImportedModelFile(
        val localModelPath: String,
        val displayName: String,
        val sizeBytes: Long,
    ) : ModelPickerOutcome

    /** A custom SAF tree URI was selected with persisted read/write permission. */
    data class CustomDirectorySelected(val treeUri: Uri) : ModelPickerOutcome

    /** User cancelled the picker. */
    data object Cancelled : ModelPickerOutcome

    /** Import or permission persistence failed. */
    data class Error(val message: String) : ModelPickerOutcome
}

/**
 * Handles SAF URI permission persistence and atomic `.part`-staged import of a user-picked
 * `.litertlm` file into `context.filesDir/litertlm_models/`, giving the Engine a stable local
 * filesystem path (it cannot read `content://` URIs directly).
 *
 * @param context Android [Context] used for ContentResolver access.
 * @param ioDispatcher Dispatcher for streaming copy (default Dispatchers.IO).
 */
class ModelStoragePickerHelper(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Imports a picked `.litertlm` URI into `litertlm_models/` via a `.part` staging file. */
    suspend fun importModelFileFromUri(uri: Uri): ModelPickerOutcome = withContext(ioDispatcher) {
        takeReadPermissionSafely(uri)

        val rawName = queryDisplayName(uri) ?: "imported-model$MODEL_EXTENSION"
        val sanitized = sanitizeModelFileName(rawName)
        if (!sanitized.lowercase(Locale.ROOT).endsWith(MODEL_EXTENSION)) {
            return@withContext ModelPickerOutcome.Error(
                "Selected file must end with $MODEL_EXTENSION (got '$rawName').",
            )
        }

        val dir = ModelStoragePaths.modelsDirectory(context)
        val finalFile = File(dir, sanitized)
        val tempFile = File(dir, "$sanitized.part")

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext ModelPickerOutcome.Error("Unable to open selected model file.")
            var total = 0L
            input.use { source ->
                FileOutputStream(tempFile, false).use { out ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = source.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        total += read
                    }
                    out.fd.sync()
                }
            }
            if (total <= 0L) {
                tempFile.delete()
                return@withContext ModelPickerOutcome.Error("Selected model file is empty (0 bytes).")
            }
            if (finalFile.exists() && !finalFile.delete()) {
                tempFile.delete()
                return@withContext ModelPickerOutcome.Error("Unable to replace existing model file.")
            }
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }
            ModelPickerOutcome.ImportedModelFile(
                localModelPath = finalFile.absolutePath,
                displayName = finalFile.name,
                sizeBytes = finalFile.length(),
            )
        } catch (e: IOException) {
            tempFile.delete()
            ModelPickerOutcome.Error(e.message ?: "Failed to import model file.")
        } catch (e: SecurityException) {
            tempFile.delete()
            ModelPickerOutcome.Error(e.message ?: "Permission denied while reading model file.")
        }
    }

    /** Persists read/write (or read-only fallback) permission for a chosen SAF tree URI. */
    suspend fun persistCustomDirectoryUri(treeUri: Uri): ModelPickerOutcome = withContext(ioDispatcher) {
        val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            context.contentResolver.takePersistableUriPermission(treeUri, rw)
            ModelPickerOutcome.CustomDirectorySelected(treeUri)
        } catch (_: SecurityException) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
                ModelPickerOutcome.CustomDirectorySelected(treeUri)
            } catch (e: SecurityException) {
                ModelPickerOutcome.Error(e.message ?: "Could not persist directory permission.")
            }
        }
    }

    private fun takeReadPermissionSafely(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (_: SecurityException) {
            // Temporary picker URIs may not grant persistable permission; stream copy still works.
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return try {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
        } catch (_: SecurityException) {
            uri.lastPathSegment
        }
    }

    /** Builds a temporary read-grantable share Intent backed by FileProvider for [modelFile]. */
    fun buildShareModelIntent(modelFile: File): Intent {
        val uri = ModelStoragePaths.contentUriForModel(context, modelFile)
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, modelFile.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Streams [sourceFile] into a SAF destination [destUri] on [ioDispatcher]. */
    suspend fun exportModelFileToUri(sourceFile: File, destUri: Uri): Result<Long> = withContext(ioDispatcher) {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return@withContext Result.failure(IOException("Model file is missing or empty."))
        }
        try {
            val out = context.contentResolver.openOutputStream(destUri, "w")
                ?: return@withContext Result.failure(IOException("Unable to open destination URI."))
            var total = 0L
            out.use { dst ->
                sourceFile.inputStream().use { src ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        ensureActive()
                        val read = src.read(buffer)
                        if (read <= 0) break
                        dst.write(buffer, 0, read)
                        total += read
                    }
                    dst.flush()
                }
            }
            Result.success(total)
        } catch (e: Exception) {
            runCatching { context.contentResolver.delete(destUri, null, null) }.fold({ }, { })
            Result.failure(e)
        }
    }

    /** Strips path separators/unsafe characters and guarantees a `.litertlm` suffix. */
    private fun sanitizeModelFileName(raw: String): String = sanitizeModelFileNameInternal(raw)
}

/** ".litertlm" suffix enforced for all imported model files. */
const val MODEL_EXTENSION = ".litertlm"

/** Streaming copy buffer size (64 KB) for SAF imports. */
private const val BUFFER_SIZE = 64 * 1024

/** Pure JVM helper for filename sanitization (testable without Android framework). */
internal fun sanitizeModelFileNameInternal(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
    val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "imported-model" }
    return if (cleaned.lowercase(Locale.ROOT).endsWith(MODEL_EXTENSION)) {
        cleaned
    } else {
        "$cleaned$MODEL_EXTENSION"
    }
}
