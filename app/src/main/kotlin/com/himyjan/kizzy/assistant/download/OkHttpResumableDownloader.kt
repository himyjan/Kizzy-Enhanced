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

import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Resumable multi-GB model downloader backed by OkHttp.
 *
 * Supports pause/resume via HTTP `Range` requests, bounded parallel `Range` chunks on large
 * known-size downloads with seamless single-stream fallback, atomic `.part` → `.litertlm`
 * finalization, SHA-256 integrity verification before rename, and coroutine cancellation safety.
 */
class OkHttpResumableDownloader(
    private val client: OkHttpClient,
    private val maxParallelChunks: Int = DEFAULT_MAX_PARALLEL_CHUNKS,
    private val minParallelBytes: Long = DEFAULT_MIN_PARALLEL_BYTES,
    private val maxTransientRetries: Int = DEFAULT_MAX_TRANSIENT_RETRIES,
) {
    private val fileWriteMutex = Mutex()

    fun downloadModel(
        url: String,
        targetFile: File,
        expectedBytes: Long? = null,
        expectedSha256: String? = null,
    ): Flow<DownloadState> = channelFlow {
        targetFile.parentFile?.mkdirs()
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")

        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (expectedBytes != null && existingBytes > expectedBytes) {
            partFile.delete()
            existingBytes = 0L
        }

        val tryParallel =
            maxParallelChunks > 1 &&
                existingBytes == 0L &&
                expectedBytes != null &&
                expectedBytes >= minParallelBytes

        val completedBytes = AtomicLong(existingBytes)
        var usedParallel = false

        if (tryParallel) {
            usedParallel = runCatching {
                downloadParallelRanges(
                    url = url,
                    partFile = partFile,
                    totalBytes = expectedBytes,
                    completedBytes = completedBytes,
                    emitProgress = { done, total -> send(DownloadState.Progress(done, total)) },
                )
            }.getOrElse { err ->
                ensureActive()
                // Clean partial pre-allocated file before falling back to single-stream download.
                partFile.delete()
                completedBytes.set(0L)
                existingBytes = 0L
                false
            }
        }

        if (!usedParallel) {
            var attempt = 0
            var backoffMs = INITIAL_RETRY_DELAY_MS
            var done = false
            while (!done) {
                ensureActive()
                existingBytes = if (partFile.exists()) partFile.length() else 0L
                if (expectedBytes != null && existingBytes > expectedBytes) { partFile.delete(); existingBytes = 0L }
                completedBytes.set(existingBytes)
                val req = Request.Builder().url(url).get().apply { if (existingBytes > 0L) header("Range", "bytes=$existingBytes-") }.build()
                try {
                    client.newCall(req).execute().use { response ->
                        val code = response.code
                        if (code == 408 || code == 429 || code in 500..599) {
                            if (attempt < maxTransientRetries) { attempt++; kotlinx.coroutines.delay(backoffMs); backoffMs = (backoffMs * 2L).coerceAtMost(MAX_RETRY_DELAY_MS); return@use }
                            send(DownloadState.Error("Download failed with transient HTTP $code after $attempt retries")); return@channelFlow
                        }
                        val appendMode: Boolean = when (code) {
                            206 -> existingBytes > 0L
                            200 -> { existingBytes = 0L; completedBytes.set(0L); false }
                            416 -> { partFile.delete(); send(DownloadState.Error("Stale partial file range (HTTP 416); partial file cleared. Next retry will start from byte 0.")); return@channelFlow }
                            else -> { send(DownloadState.Error("Download failed with HTTP $code")); return@channelFlow }
                        }
                        val body = response.body
                        val bodyLength = body.contentLength()
                        val totalBytes = when { bodyLength > 0L -> existingBytes + bodyLength; expectedBytes != null -> expectedBytes; else -> -1L }
                        var currentBytes = existingBytes
                        RandomAccessFile(partFile, "rw").use { raf ->
                            if (!appendMode) raf.setLength(0L)
                            raf.seek(currentBytes)
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 4)
                            body.byteStream().use { input -> while (true) { ensureActive(); val read = input.read(buffer); if (read == -1) break; raf.write(buffer, 0, read); currentBytes += read; completedBytes.set(currentBytes); send(DownloadState.Progress(currentBytes, totalBytes)) } }
                        }
                        done = true
                    }
                } catch (e: java.io.IOException) {
                    ensureActive()
                    if (attempt < maxTransientRetries) { attempt++; kotlinx.coroutines.delay(backoffMs); backoffMs = (backoffMs * 2L).coerceAtMost(MAX_RETRY_DELAY_MS) }
                    else { send(DownloadState.Error("Download failed after $attempt retries: ${e.message ?: e::class.simpleName}")); return@channelFlow }
                }
            }
        }
        val actualPartBytes = if (partFile.exists()) partFile.length() else 0L
        val finalByteCount = if (actualPartBytes > 0L) actualPartBytes else completedBytes.get()
        safeLog(Log.INFO, TAG, "Finalizing ${targetFile.name}: partBytes=$actualPartBytes, completedBytes=${completedBytes.get()}, expectedBytes=$expectedBytes")
        if (expectedBytes != null && finalByteCount != expectedBytes) {
            safeLog(Log.ERROR, TAG, "Byte count mismatch for ${targetFile.name}: got $finalByteCount of $expectedBytes bytes")
            send(
                DownloadState.Error(
                    "Incomplete file: got $finalByteCount of $expectedBytes bytes",
                )
            )
            return@channelFlow
        }

        val normalizedExpectedSha256 = expectedSha256
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }

        if (normalizedExpectedSha256 != null) {
            val actualSha256 = computeSha256Hex(partFile)
            if (actualSha256 != normalizedExpectedSha256) {
                safeLog(
                    Log.ERROR,
                    TAG,
                    "SHA-256 mismatch for ${targetFile.name}: expected $normalizedExpectedSha256, got $actualSha256",
                )
                if (partFile.exists()) {
                    partFile.delete()
                }
                send(
                    DownloadState.Error(
                        "SHA-256 mismatch for ${targetFile.name}: expected $normalizedExpectedSha256, got $actualSha256",
                    )
                )
                return@channelFlow
            } else {
                safeLog(Log.INFO, TAG, "SHA-256 verified for ${targetFile.name}: $actualSha256")
            }
        } else {
            safeLog(Log.WARN, TAG, "No expected SHA-256 provided for ${targetFile.name}; skipping hash check")
        }

        if (targetFile.exists()) {
            targetFile.delete()
        }
        var moved = partFile.renameTo(targetFile)
        if (!moved && partFile.exists()) {
            safeLog(Log.WARN, TAG, "renameTo returned false for ${partFile.name} -> ${targetFile.name}; falling back to copy+delete")
            val tempTarget = File(targetFile.parentFile, "${targetFile.name}.tmp")
            if (tempTarget.exists()) tempTarget.delete()
            runCatching {
                FileInputStream(partFile).use { input ->
                    FileOutputStream(tempTarget).use { output ->
                        val copyBuf = ByteArray(DEFAULT_BUFFER_SIZE * 8)
                        while (true) {
                            ensureActive()
                            val n = input.read(copyBuf)
                            if (n == -1) break
                            output.write(copyBuf, 0, n)
                        }
                        output.fd.sync()
                    }
                }
                check(tempTarget.exists() && tempTarget.length() == finalByteCount) {
                    "Copied temp size ${tempTarget.length()} != expected $finalByteCount"
                }
                if (targetFile.exists()) targetFile.delete()
                check(tempTarget.renameTo(targetFile)) { "Failed to rename temp file to ${targetFile.absolutePath}" }
                partFile.delete()
                moved = true
            }.onFailure { err ->
                if (tempTarget.exists()) tempTarget.delete()
                safeLog(Log.ERROR, TAG, "Fallback move failed for ${targetFile.name}: ${err.message}", err)
            }
        }
        if (!moved) {
            send(
                DownloadState.Error("Failed to move completed model to ${targetFile.absolutePath}")
            )
            return@channelFlow
        }

        safeLog(Log.INFO, TAG, "Completed finalization for ${targetFile.name} (${targetFile.length()} bytes)")
        send(DownloadState.Completed(targetFile))
    }.flowOn(Dispatchers.IO)

    private suspend fun downloadParallelRanges(
        url: String,
        partFile: File,
        totalBytes: Long,
        completedBytes: AtomicLong,
        emitProgress: suspend (Long, Long) -> Unit,
    ): Boolean {
        val chunkCount = maxParallelChunks.coerceAtLeast(2)
        val baseSlice = totalBytes / chunkCount
        val remainder = totalBytes % chunkCount

        coroutineScope {
            var cursor = 0L
            val jobs = (0 until chunkCount).map { idx ->
                val extra = if (idx < remainder) 1L else 0L
                val start = cursor
                val end = start + baseSlice + extra - 1L
                cursor = end + 1L
                async(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url(url)
                        .get()
                        .header("Range", "bytes=$start-$end")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.code != 206) {
                            error("Range chunk returned HTTP ${resp.code}")
                        }
                        val body = resp.body
                        val expectedSlice = end - start + 1L
                        var writtenInSlice = 0L
                        val buf = ByteArray(DEFAULT_BUFFER_SIZE * 4)
                        body.byteStream().use { input ->
                            while (writtenInSlice < expectedSlice) {
                                ensureActive()
                                val toRead = minOf(buf.size.toLong(), expectedSlice - writtenInSlice).toInt()
                                val read = input.read(buf, 0, toRead)
                                if (read == -1) break
                                val offset = start + writtenInSlice
                                fileWriteMutex.withLock {
                                    RandomAccessFile(partFile, "rw").use { raf ->
                                        raf.seek(offset)
                                        raf.write(buf, 0, read)
                                    }
                                }
                                writtenInSlice += read
                                val totalDone = completedBytes.addAndGet(read.toLong())
                                emitProgress(totalDone, totalBytes)
                            }
                        }
                        check(writtenInSlice == expectedSlice) {
                            "Short chunk $start-$end: $writtenInSlice/$expectedSlice"
                        }
                    }
                }
            }
            jobs.awaitAll()
        }
        return completedBytes.get() == totalBytes
    }

        private fun safeLog(level: Int, tag: String, msg: String, tr: Throwable? = null) {
            runCatching {
                when (level) {
                    Log.DEBUG -> if (tr != null) Log.d(tag, msg, tr) else Log.d(tag, msg)
                    Log.INFO -> if (tr != null) Log.i(tag, msg, tr) else Log.i(tag, msg)
                    Log.WARN -> if (tr != null) Log.w(tag, msg, tr) else Log.w(tag, msg)
                    else -> if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
                }
            }.fold({ }, { })
        }

    companion object {
        private const val TAG = "OkHttpResumableDL"
        const val DEFAULT_MAX_PARALLEL_CHUNKS = 6
        const val DEFAULT_MIN_PARALLEL_BYTES = 16L * 1024L * 1024L
        const val DEFAULT_MAX_TRANSIENT_RETRIES = 3
        const val INITIAL_RETRY_DELAY_MS = 500L
        const val MAX_RETRY_DELAY_MS = 8_000L
    }
}
