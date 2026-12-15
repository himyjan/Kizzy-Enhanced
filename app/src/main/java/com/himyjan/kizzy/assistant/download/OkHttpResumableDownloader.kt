/*
 *
 * ******************************************************************
 * *  *  * OkHttpResumableDownloader.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import java.io.File
import java.io.RandomAccessFile
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * Resumable multi-GB model downloader backed by OkHttp.
 *
 * Supports pause/resume via HTTP `Range` requests, atomic `.part` → `.litertlm` finalization,
 * SHA-256 integrity verification before rename, and coroutine cancellation safety.
 *
 * Usage:
 * ```kotlin
 * downloader.downloadModel(
 *     url = "https://.../gemma-4-E2B-it.litertlm",
 *     targetFile = File(context.filesDir, "gemma-4-E2B-it.litertlm"),
 *     expectedBytes = 2_770_000_000L,
 *     expectedSha256 = "abc123...",
 * ).collect { state ->
 *     when (state) {
 *         is DownloadState.Progress -> updateProgressBar(state.fraction)
 *         is DownloadState.Completed -> onModelReady(state.modelFile)
 *         is DownloadState.Error -> showError(state.message)
 *     }
 * }
 * ```
 *
 * @param client the OkHttp client used for all requests
 */
class OkHttpResumableDownloader(
    private val client: OkHttpClient,
) {

    /**
     * Downloads a model file to [targetFile], resuming from an existing `.part` file if present.
     *
     * Flow emissions:
     * - [`DownloadState.Progress`] — periodic progress while writing chunks to `.part`
     * - [`DownloadState.Completed`] — file fully downloaded, verified, and renamed to target
     * - [`DownloadState.Error`] — download failed, was cancelled, or failed integrity checks
     *
     * @param url the model file URL
     * @param targetFile the final destination path (`.litertlm`)
     * @param expectedBytes expected total size in bytes; used for truncation/416 reset and final size validation
     * @param expectedSha256 optional expected SHA-256 hex digest; verified before rename
     * @return a cold [`Flow`] of [`DownloadState`] emissions on [`Dispatchers.IO`]
     */
    fun downloadModel(
        url: String,
        targetFile: File,
        expectedBytes: Long? = null,
        expectedSha256: String? = null,
    ): Flow<DownloadState> = flow {
        targetFile.parentFile?.mkdirs()
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")

        // Determine how many bytes we already have on disk from a previous partial download.
        var existingBytes = if (partFile.exists()) partFile.length() else 0L

        // If we somehow have more bytes than expected, the .part file is corrupt; start fresh.
        if (expectedBytes != null && existingBytes > expectedBytes) {
            partFile.delete()
            existingBytes = 0L
        }

        // Build the request with a Range header if we have bytes to resume from.
        val requestBuilder = Request.Builder().url(url).get()
        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        client.newCall(requestBuilder.build()).execute().use { response ->
            val code = response.code

            // Decide append vs. truncate mode based on the server's response.
            val appendMode: Boolean = when (code) {
                206 -> existingBytes > 0L // Server honored our Range; append to existing .part
                200 -> {
                    // Server sent the full body from byte 0; start fresh to avoid offset misalignment.
                    existingBytes = 0L
                    false
                }
                416 -> {
                    // Range not satisfiable — the .part file is stale; delete and signal error.
                    partFile.delete()
                    existingBytes = 0L
                    emit(
                        DownloadState.Error(
                            "Stale partial file range (HTTP 416); partial file cleared. " +
                                    "Next retry will start from byte 0.",
                        )
                    )
                    return@flow
                }
                else -> {
                    emit(DownloadState.Error("Download failed with HTTP $code"))
                    return@flow
                }
            }

            val body = response.body
                ?: run {
                    emit(DownloadState.Error("Empty response body"))
                    return@flow
                }

            val bodyLength = body.contentLength()
            val totalBytes = when {
                bodyLength > 0L -> existingBytes + bodyLength
                expectedBytes != null -> expectedBytes
                else -> -1L
            }

            var currentBytes = existingBytes

            RandomAccessFile(partFile, "rw").use { raf ->
                if (!appendMode) {
                    raf.setLength(0L) // Truncate when server ignored Range (200) or fresh start
                }
                raf.seek(currentBytes)

                val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 4)
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        raf.write(buffer, 0, read)
                        currentBytes += read
                        emit(DownloadState.Progress(currentBytes, totalBytes))
                    }
                }
            }

            // Validate total byte count when expectedBytes is known.
            if (expectedBytes != null && currentBytes != expectedBytes) {
                emit(
                    DownloadState.Error(
                        "Incomplete file: got $currentBytes of $expectedBytes bytes",
                    )
                )
                return@flow
            }

            // SHA-256 integrity gate: verify before renaming .part to the target .litertlm.
            val normalizedExpectedSha256 = expectedSha256
                ?.trim()
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() }

            if (normalizedExpectedSha256 != null) {
                val actualSha256 = computeSha256Hex(partFile)
                if (actualSha256 != normalizedExpectedSha256) {
                    // Mismatch — delete the corrupt .part so a future Range resume starts clean.
                    partFile.delete()
                    emit(
                        DownloadState.Error(
                            "SHA-256 mismatch for ${targetFile.name}: " +
                                    "expected $normalizedExpectedSha256, got $actualSha256",
                        )
                    )
                    return@flow
                }
            }

            // Atomic finalization: rename .part → target only after all checks pass.
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!partFile.renameTo(targetFile)) {
                emit(
                    DownloadState.Error("Failed to move completed model to ${targetFile.absolutePath}")
                )
                return@flow
            }

            emit(DownloadState.Completed(targetFile))
        }
    }.flowOn(Dispatchers.IO)
}
