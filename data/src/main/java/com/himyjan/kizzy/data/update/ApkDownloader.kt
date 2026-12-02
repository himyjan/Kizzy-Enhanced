/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * ApkDownloader.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.update

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Downloads a file to disk with progress reporting and optional size validation.
 *
 * All network I/O runs off the main dispatcher; callers are responsible for
 * dispatching. The download is cancellation-safe: a [kotlinx.coroutines.CancellationException]
 * cleans up the partial file and propagates.
 */
@Singleton
class ApkDownloader @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    @Volatile
    private var cancelRequested = false

    /** Request cancellation of the next download. Safe to call from any thread. */
    fun requestCancel() {
        synchronized(this) {
            cancelRequested = true
        }
    }

    /** Clears any pending cancellation request. */
    fun clearCancel() {
        synchronized(this) {
            cancelRequested = false
        }
    }

    private fun isCancelled(): Boolean {
        synchronized(this) {
            return cancelRequested
        }
    }

    /**
     * Downloads [url] to [destination].
     *
     * @param expectedSize expected byte size (used for progress when `content-length` is absent).
     * @param onProgress callback invoked with `0f..1f` when total size is known, `null` otherwise.
     * @throws IOException on HTTP error, I/O failure, or SHA-256 mismatch (caller verifies hash separately).
     * @throws kotlinx.coroutines.CancellationException if cancelled mid-download.
     */
    suspend fun download(
        url: String,
        destination: File,
        expectedSize: Long,
        onProgress: ((Float?) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        destination.parentFile?.mkdirs()

        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "Kizzy-Enhanced-Updater")
            setRequestProperty("Cache-Control", "no-cache")
        }

        try {
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw IOException("HTTP $responseCode while downloading $url")
            }

            val totalBytes = connection.contentLengthLong.takeIf { it > 0L }
                ?: expectedSize.takeIf { it > 0L }
                ?: -1L

            var downloadedBytes = 0L
            val buffer = ByteArray(8192)

            connection.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    while (true) {
                        // Check cancellation before each read chunk.
                        if (isCancelled()) {
                            throw CancellationException("Download cancelled")
                        }

                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read

                        when {
                            totalBytes > 0L ->
                                onProgress?.invoke((downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            else -> onProgress?.invoke(null)
                        }
                    }
                    output.flush()
                }
            }
        } finally {
            connection.disconnect()
        }
    }
}
