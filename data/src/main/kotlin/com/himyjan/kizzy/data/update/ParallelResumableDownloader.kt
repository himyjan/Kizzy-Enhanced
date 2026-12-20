package com.himyjan.kizzy.data.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * Progress snapshot emitted during multi-chunk or single-stream downloads.
 *
 * @property bytesRead Total bytes downloaded so far across all active/completed chunks.
 * @property totalBytes Total expected size in bytes, or `null` when unknown (`-1` / chunked).
 */
data class DownloadByteProgress(
    val bytesRead: Long,
    val totalBytes: Long?,
)

/**
 * Downloads large update artifacts (`.7z`, `.hdiff`, `.apk`) using bounded parallel HTTP
 * byte-range requests (`Range: bytes=start-end`) with resume support and automatic fallback
 * to a single sequential stream when range requests are unsupported or fail.
 */
class ParallelResumableDownloader(
    maxParallel: Int = 4,
    private val chunkSizeBytes: Long = 2L * 1024L * 1024L,
    private val minProgressIntervalMs: Long = 120L,
) {
    private val maxWorkers: Int = maxParallel.coerceIn(1, 8)
    private val workerSemaphore = Semaphore(maxWorkers)

    suspend fun download(
        url: String,
        destination: File,
        expectedSize: Long? = null,
        onProgress: ((DownloadByteProgress) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        destination.parentFile?.mkdirs()

        val partFile = File(destination.parentFile, "${destination.name}.part")
        val metaFile = File(destination.parentFile, "${destination.name}.meta")
        val chunksFile = File(destination.parentFile, "${destination.name}.chunks")

        val probe = probeRangeSupport(url = url, fallbackSize = expectedSize)
        val resolvedTotal = probe.totalBytes?.takeIf { it > 0L }

        if (metaFile.exists() && resolvedTotal != null) {
            val recordedSize = runCatching { metaFile.readText().trim().toLong() }.getOrNull()
            if (recordedSize != null && recordedSize != resolvedTotal) {
                partFile.delete()
                chunksFile.delete()
            }
        }
        if (!partFile.exists()) {
            chunksFile.delete()
        }
        if (resolvedTotal != null) {
            try { metaFile.writeText(resolvedTotal.toString()) } catch (_: Exception) {}
        }

        val lastEmitMs = AtomicLong(0L)
        fun emitThrottled(bytesRead: Long, total: Long?, force: Boolean = false) {
            val cb = onProgress ?: return
            val now = System.currentTimeMillis()
            val prev = lastEmitMs.get()
            if (force || now - prev >= minProgressIntervalMs) {
                if (force || lastEmitMs.compareAndSet(prev, now)) {
                    cb(DownloadByteProgress(bytesRead = bytesRead, totalBytes = total))
                }
            }
        }

        try {
            if (probe.supportsRanges && resolvedTotal != null && resolvedTotal > chunkSizeBytes) {
                try {
                    downloadParallelRanges(
                        url = url,
                        partFile = partFile,
                        chunksFile = chunksFile,
                        totalBytes = resolvedTotal,
                        emitProgress = { read -> emitThrottled(read, resolvedTotal, force = false) },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    downloadSingleStream(
                        url = url,
                        partFile = partFile,
                        chunksFile = chunksFile,
                        knownTotalBytes = resolvedTotal,
                        allowResume = true,
                        emitProgress = { read, total -> emitThrottled(read, total, force = false) },
                    )
                }
            } else {
                downloadSingleStream(
                    url = url,
                    partFile = partFile,
                    chunksFile = chunksFile,
                    knownTotalBytes = resolvedTotal,
                    allowResume = probe.supportsRanges && resolvedTotal != null,
                    emitProgress = { read, total -> emitThrottled(read, total, force = false) },
                )
            }

            if (destination.exists()) {
                destination.delete()
            }
            if (!partFile.renameTo(destination)) {
                partFile.copyTo(destination, overwrite = true)
                partFile.delete()
            }
            metaFile.delete()
            chunksFile.delete()

            val finalSize = destination.length().takeIf { it > 0L } ?: resolvedTotal
            emitThrottled(bytesRead = destination.length(), total = finalSize, force = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Failed to download $url: ${e.message}", e)
        }
    }

    private data class RangeProbeResult(
        val supportsRanges: Boolean,
        val totalBytes: Long?,
    )

    private fun probeRangeSupport(url: String, fallbackSize: Long?): RangeProbeResult {
        val knownFallback = fallbackSize?.takeIf { it > 0L }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("Range", "bytes=0-0")
            setRequestProperty("User-Agent", "Kizzy-Enhanced-Updater")
        }
        return try {
            val code = conn.responseCode
            val contentRange = conn.getHeaderField("Content-Range")
            val rangeTotal = contentRange
                ?.substringAfter('/', missingDelimiterValue = "")
                ?.toLongOrNull()
                ?.takeIf { it > 0L }

            val acceptRanges = conn.getHeaderField("Accept-Ranges")
                ?.contains("bytes", ignoreCase = true) == true

            val total = rangeTotal
                ?: conn.contentLengthLong.takeIf { code == HttpURLConnection.HTTP_OK && it > 0L }
                ?: knownFallback

            val supportsRanges = (code == HttpURLConnection.HTTP_PARTIAL || acceptRanges) && total != null
            RangeProbeResult(supportsRanges = supportsRanges, totalBytes = total)
        } catch (_: Exception) {
            RangeProbeResult(supportsRanges = false, totalBytes = knownFallback)
        } finally {
            conn.disconnect()
        }
    }

    private fun readCompletedChunks(chunksFile: File, chunkCount: Int): MutableSet<Int> {
        val completed = Collections.synchronizedSet(mutableSetOf<Int>())
        if (!chunksFile.exists()) return completed
        try {
            chunksFile.readText()
                .split(',', '\n')
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 0 until chunkCount }
                .forEach { completed.add(it) }
        } catch (_: Exception) {}
        return completed
    }

    private fun writeCompletedChunks(chunksFile: File, completed: Set<Int>) {
        try {
            chunksFile.writeText(completed.sorted().joinToString(","))
        } catch (_: Exception) {}
    }

    private suspend fun downloadParallelRanges(
        url: String,
        partFile: File,
        chunksFile: File,
        totalBytes: Long,
        emitProgress: (Long) -> Unit,
    ) = coroutineScope {
        RandomAccessFile(partFile, "rw").use { raf ->
            if (raf.length() != totalBytes) {
                raf.setLength(totalBytes)
                chunksFile.delete()
            }
        }

        val ranges = buildList {
            var offset = 0L
            while (offset < totalBytes) {
                val end = (offset + chunkSizeBytes - 1L).coerceAtMost(totalBytes - 1L)
                add(offset..end)
                offset = end + 1L
            }
        }

        val completedChunks = readCompletedChunks(chunksFile, ranges.size)
        val resumedBytes = ranges.withIndex()
            .filter { (idx, _) -> idx in completedChunks }
            .sumOf { (_, range) -> range.last - range.first + 1L }
            .coerceAtMost(totalBytes)

        val totalDownloaded = AtomicLong(resumedBytes)
        val lock = Any()
        if (resumedBytes > 0L) {
            emitProgress(resumedBytes)
        }

        ranges.mapIndexedNotNull { index, range ->
            if (index in completedChunks) return@mapIndexedNotNull null
            async(Dispatchers.IO) {
                workerSemaphore.withPermit {
                    ensureActive()
                    val start = range.first
                    val end = range.last
                    val expectedChunkLen = end - start + 1L

                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        instanceFollowRedirects = true
                        setRequestProperty("Range", "bytes=$start-$end")
                        setRequestProperty("User-Agent", "Kizzy-Enhanced-Updater")
                    }

                    try {
                        val code = conn.responseCode
                        if (code != HttpURLConnection.HTTP_PARTIAL) {
                            throw IOException("Expected HTTP 206 for range $start-$end, got $code")
                        }

                        var chunkWritten = 0L
                        conn.inputStream.use { input ->
                            RandomAccessFile(partFile, "rw").use { raf ->
                                raf.seek(start)
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    ensureActive()
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    val toWrite = read.toLong().coerceAtMost(expectedChunkLen - chunkWritten)
                                    synchronized(lock) {
                                        raf.seek(start + chunkWritten)
                                        raf.write(buffer, 0, toWrite.toInt())
                                    }
                                    chunkWritten += toWrite
                                    val aggregate = totalDownloaded.addAndGet(toWrite).coerceAtMost(totalBytes)
                                    emitProgress(aggregate)
                                    if (chunkWritten >= expectedChunkLen) break
                                }
                            }
                        }

                        if (chunkWritten != expectedChunkLen) {
                            throw IOException("Incomplete chunk $start-$end: wrote $chunkWritten/$expectedChunkLen")
                        }

                        synchronized(lock) {
                            completedChunks.add(index)
                            writeCompletedChunks(chunksFile, completedChunks)
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
            }
        }.awaitAll()
    }

    private fun downloadSingleStream(
        url: String,
        partFile: File,
        chunksFile: File,
        knownTotalBytes: Long?,
        allowResume: Boolean,
        emitProgress: (bytesRead: Long, totalBytes: Long?) -> Unit,
    ) {
        val existingBytes = if (allowResume && partFile.exists() && partFile.length() > 0L) {
            partFile.length()
        } else {
            partFile.delete()
            chunksFile.delete()
            0L
        }

        if (allowResume && knownTotalBytes != null && existingBytes >= knownTotalBytes) {
            emitProgress(knownTotalBytes, knownTotalBytes)
            return
        }

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Kizzy-Enhanced-Updater")
            if (existingBytes > 0L) {
                setRequestProperty("Range", "bytes=$existingBytes-")
            }
        }

        try {
            val code = conn.responseCode
            val append = existingBytes > 0L && code == HttpURLConnection.HTTP_PARTIAL
            if (!append && existingBytes > 0L) {
                partFile.delete()
                chunksFile.delete()
            }
            if (code !in 200..299) {
                throw IOException("HTTP $code while downloading $url")
            }

            val startOffset = if (append) existingBytes else 0L
            val headerLen = conn.contentLengthLong.takeIf { it > 0L }
            val resolvedTotal = knownTotalBytes ?: headerLen?.let { startOffset + it }

            var totalRead = startOffset
            emitProgress(totalRead, resolvedTotal)

            conn.inputStream.use { input ->
                FileOutputStream(partFile, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        totalRead += read
                        emitProgress(totalRead, resolvedTotal)
                    }
                    output.flush()
                }
            }
        } finally {
            conn.disconnect()
        }
    }
}
