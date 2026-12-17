package com.himyjan.kizzy.data.update

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Downloads release artifacts (APKs, `.7z` archives, or `.hdiff` patches) to disk
 * using [ParallelResumableDownloader] with progress reporting and cancellation safety.
 */
@Singleton
class ApkDownloader @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val parallelDownloader = ParallelResumableDownloader(maxParallel = 4)

    @Volatile
    private var cancelRequested = false

    /** Request cancellation of an active or next download. Safe to call from any thread. */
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
     * Downloads [url] to [destination] and reports exact byte progress.
     */
    suspend fun downloadBytes(
        url: String,
        destination: File,
        expectedSize: Long? = null,
        onProgress: ((DownloadByteProgress) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        destination.parentFile?.mkdirs()
        val jobContext = currentCoroutineContext()

        try {
            if (isCancelled()) {
                throw CancellationException("Download cancelled")
            }
            jobContext.ensureActive()

            parallelDownloader.download(
                url = url,
                destination = destination,
                expectedSize = expectedSize,
                onProgress = { progress ->
                    if (isCancelled() || !jobContext.isActive) {
                        throw CancellationException("Download cancelled")
                    }
                    onProgress?.invoke(progress)
                },
            )

            if (isCancelled()) {
                throw CancellationException("Download cancelled")
            }
            jobContext.ensureActive()
        } catch (e: CancellationException) {
            cleanupTempFiles(destination)
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Failed to download $url: ${e.message}", e)
        }
    }

    /**
     * Downloads [url] to [destination] and reports normalized fraction (`0f..1f` or `null`).
     */
    suspend fun download(
        url: String,
        destination: File,
        expectedSize: Long,
        onProgress: ((Float?) -> Unit)? = null,
    ) {
        downloadBytes(
            url = url,
            destination = destination,
            expectedSize = expectedSize.takeIf { it > 0L },
            onProgress = onProgress?.let { cb ->
                { byteProgress ->
                    val total = byteProgress.totalBytes ?: expectedSize.takeIf { it > 0L }
                    if (total != null && total > 0L) {
                        cb((byteProgress.bytesRead.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                    } else {
                        cb(null)
                    }
                }
            },
        )
    }

    private fun cleanupTempFiles(destination: File) {
        val parent = destination.parentFile ?: return
        File(parent, "${destination.name}.part").delete()
        File(parent, "${destination.name}.meta").delete()
        File(parent, "${destination.name}.chunks").delete()
    }
}
