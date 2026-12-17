/*
 *
 * ******************************************************************
 * *  *  * Sha256Helper.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Computes a streaming SHA-256 digest over a file in fixed-size chunks so memory usage
 * stays flat even for a ~2.58 GB `gemma-4-E2B-it.litertlm` model file.
 *
 * Used by both [`OkHttpResumableDownloader`] and [`KtorResumableDownloader`] as an
 * integrity gate before renaming `.part` to the final `.litertlm` path.
 *
 * @param file the file to hash
 * @param bufferSize chunk size for streaming reads (default 128 KB)
 * @return lowercase hexadecimal SHA-256 digest string
 */
fun computeSha256Hex(
    file: File,
    bufferSize: Int = DEFAULT_BUFFER_SIZE * 8,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(bufferSize)
    FileInputStream(file).use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString(separator = "") { byte ->
        String.format(Locale.US, "%02x", byte)
    }
}

/** Default buffer size used for streaming reads and WAV header construction. */
internal const val DEFAULT_BUFFER_SIZE = 16_384
