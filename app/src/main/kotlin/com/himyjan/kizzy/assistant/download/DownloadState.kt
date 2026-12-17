/*
 *
 * ******************************************************************
 * *  *  * DownloadState.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import java.io.File

/**
 * Emitted by [`OkHttpResumableDownloader`] to report progress, completion, or errors
 * during a resumable multi-GB model download (e.g. `gemma-4-E2B-it.litertlm`).
 *
 * Implementations observe this sealed interface to drive Compose progress bars,
 * pause/resume buttons, and WorkManager progress notifications.
 */
sealed interface DownloadState {

    /**
     * Periodic progress emitted while chunks are being written to the `.part` file.
     *
     * @param downloadedBytes cumulative bytes written so far (including pre-existing `.part` bytes)
     * @param totalBytes expected total size, or -1L when the server did not report `Content-Length`
     * @param fraction convenience value in `0f..1f` suitable for [androidx.compose.material3.LinearWavyProgressIndicator]
     */
    data class Progress(
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : DownloadState {
        /** Fraction of the download completed, clamped to `0f..1f`. */
        val fraction: Float
            get() = if (totalBytes > 0L) {
                (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f)
            } else {
                0f
            }
    }

    /**
     * Final success state emitted after all bytes are received and the `.part` file
     * has been atomically renamed to the target `.litertlm` path.
     *
     * @param modelFile the finalized model file ready for [`EngineConfig`](com.google.ai.edge.litertlm.EngineConfig)
     */
    data class Completed(val modelFile: File) : DownloadState

    /**
     * Error state emitted when the download fails, is cancelled, or produces a
     * truncated or SHA-256-mismatched file.
     *
     * @param message human-readable error text suitable for display in UI or WorkManager output
     */
    data class Error(val message: String) : DownloadState
}
