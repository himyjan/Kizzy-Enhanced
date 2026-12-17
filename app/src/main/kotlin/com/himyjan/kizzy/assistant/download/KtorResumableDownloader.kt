/*
 *
 * ******************************************************************
 * *  *  * KtorResumableDownloader.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * Resumable multi-GB model downloader backed by Ktor HttpClient.
 *
 * Uses [`HttpClient.prepareGet`](io.ktor.client.HttpClient.prepareGet) + [`execute`](io.ktor.client.statement.execute)
 * so the underlying HTTP connection stays open across chunk reads from [`bodyAsChannel`](io.ktor.client.statement.bodyAsChannel),
 * avoiding early stream closure that would break large file downloads.
 *
 * Mirrors [`OkHttpResumableDownloader`] semantics exactly: HTTP `Range` resume, atomic `.part` → `.litertlm`
 * finalization, SHA-256 integrity verification, and coroutine cancellation safety.
 *
 * @param httpClient the Ktor HttpClient used for all requests
 */
class KtorResumableDownloader(
    private val httpClient: HttpClient,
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

        // All response processing happens inside execute { } so bodyAsChannel() stays open
        // for the full duration of chunked reads.
        httpClient.prepareGet(url) {
            if (existingBytes > 0L) {
                header(HttpHeaders.Range, "bytes=$existingBytes-")
            }
        }.execute { response ->

            val code = response.status.value

            // Decide append vs. truncate mode based on the server's response.
            val appendMode: Boolean = when (code) {
                HttpStatusCode.PartialContent.value -> existingBytes > 0L // 206: honor Range, append
                HttpStatusCode.OK.value -> {
                    // 200: server sent full body from byte 0; start fresh.
                    existingBytes = 0L
                    false
                }
                HttpStatusCode.RequestedRangeNotSatisfiable.value -> {
                    // 416: Range not satisfiable — .part file is stale; delete and signal error.
                    partFile.delete()
                    existingBytes = 0L
                    emit(
                        DownloadState.Error(
                            "Range not satisfiable (HTTP 416); partial file cleared. " +
                                    "Next retry will start from byte 0.",
                        )
                    )
                    return@execute
                }
                else -> {
                    if (code !in 200..299) {
                        emit(DownloadState.Error("HTTP ${response.status.value} (${response.status.description})"))
                        return@execute
                    }
                    existingBytes = 0L
                    false
                }
            }

            val bodyLength = response.headers["Content-Length"]?.toLongOrNull()
            val totalBytes = when {
                bodyLength != null && bodyLength > 0L -> existingBytes + bodyLength
                expectedBytes != null -> expectedBytes
                else -> -1L
            }

            var currentBytes = existingBytes

            RandomAccessFile(partFile, "rw").use { raf ->
                if (!appendMode) {
                    raf.setLength(0L) // Truncate when server ignored Range (200) or fresh start
                }
                raf.seek(currentBytes)

                val channel = response.bodyAsChannel()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 4)
                while (!channel.isClosedForRead) {
                    val read = channel.readAvailable(buffer)
                    if (read <= 0) break
                    raf.write(buffer, 0, read)
                    currentBytes += read
                    emit(DownloadState.Progress(currentBytes, totalBytes))
                }
            }

            // Validate total byte count when expectedBytes is known.
            if (expectedBytes != null && currentBytes != expectedBytes) {
                emit(
                    DownloadState.Error(
                        "Incomplete file: got $currentBytes of $expectedBytes bytes",
                    )
                )
                return@execute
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
                    return@execute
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
                return@execute
            }

            emit(DownloadState.Completed(targetFile))
        }
    }.flowOn(Dispatchers.IO)
}
