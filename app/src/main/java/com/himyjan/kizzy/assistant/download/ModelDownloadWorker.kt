/*
 *
 * ******************************************************************
 * *  *  * ModelDownloadWorker.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [`CoroutineWorker`] that downloads the ~2.58 GB `gemma-4-E2B-it.litertlm` model in the
 * background with HTTP Range resume, SHA-256 verification, and foreground-service progress
 * notifications.
 *
 * Promotes itself to a `dataSync` foreground worker via [`setForeground`](androidx.work.ListenableWorker.setForeground)
 * so the download survives screen rotations and the user leaving the setup screen. Progress
 * is reported via [`setProgress`](androidx.work.ListenableWorker.setProgress) and notification
 * updates throttled to ~350 ms intervals.
 *
 * On success, [`Result.success`](androidx.work.ListenableWorker.Result.success) is returned
 * with [`KEY_MODEL_PATH`](#KEY_MODEL_PATH) in output data pointing to the verified
 * `.litertlm` file. On failure, [`Result.failure`](androidx.work.ListenableWorker.Result.failure)
 * is returned with [`KEY_ERROR_MESSAGE`](#KEY_ERROR_MESSAGE). A `.part` file is always
 * preserved on cancellation so the next enqueue resumes via `Range: bytes=<offset>-`.
 *
 * @param appContext Android [Context] (Hilt-assisted).
 * @param workerParams [WorkerParameters] (Hilt-assisted).
 * @param downloader The [`OkHttpResumableDownloader`] performing byte-range streaming.
 */
@HiltWorker
class ModelDownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val downloader: OkHttpResumableDownloader,
) : CoroutineWorker(appContext, workerParams) {

    private val notificationManager: NotificationManager? =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    override suspend fun getForegroundInfo(): ForegroundInfo =
        createForegroundInfo(
            downloadedBytes = 0L,
            totalBytes = inputData.getLong(KEY_EXPECTED_BYTES, 0L),
            statusText = "Preparing Gemma 4 E2B download...",
        )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val url = inputData.getString(KEY_DOWNLOAD_URL)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@withContext Result.failure(
                workDataOf(KEY_ERROR_MESSAGE to "Missing download URL")
            )

        val fileName = inputData.getString(KEY_FILE_NAME)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: MODEL_FILE_NAME

        val expectedBytes = inputData.getLong(KEY_EXPECTED_BYTES, -1L)
            .takeIf { it > 0L }

        val expectedSha256 = inputData.getString(KEY_EXPECTED_SHA256)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val modelsDir = com.himyjan.kizzy.assistant.storage.ModelStoragePaths.modelsDirectory(applicationContext)
        val targetFile = File(modelsDir, fileName)

        ensureNotificationChannel()
        setForeground(
            createForegroundInfo(
                downloadedBytes = 0L,
                totalBytes = expectedBytes ?: 0L,
                statusText = "Starting $fileName download...",
            )
        )

        var lastUiNotifyMs = 0L
        var runAttemptCount = 0L
        var finalResult: Result = Result.failure(
            workDataOf(KEY_ERROR_MESSAGE to "Download stream ended unexpectedly")
        )

        downloader.downloadModel(
            url = url,
            targetFile = targetFile,
            expectedBytes = expectedBytes,
            expectedSha256 = expectedSha256,
        ).collect { state ->
            when (state) {
                is DownloadState.Progress -> {
                    val now = System.currentTimeMillis()
                    val total = if (state.totalBytes > 0L) state.totalBytes else (expectedBytes ?: 0L)
                    val isFinalByte = total > 0L && state.downloadedBytes >= total
                    if (now - lastUiNotifyMs >= PROGRESS_THROTTLE_MS || isFinalByte) {
                        val shouldPostForeground = isFinalByte || (now - lastUiNotifyMs >= PROGRESS_THROTTLE_MS * 2L)
                        lastUiNotifyMs = now
                        setProgress(
                            workDataOf(
                                KEY_DOWNLOADED_BYTES to state.downloadedBytes,
                                KEY_TOTAL_BYTES to total,
                            )
                        )
                        // Pace foreground notification posts to avoid NotificationService rate-limit shedding.
                        if (shouldPostForeground) {
                            setForeground(
                                createForegroundInfo(
                                    downloadedBytes = state.downloadedBytes,
                                    totalBytes = total,
                                    statusText = formatProgressLabel(state.downloadedBytes, total),
                                )
                            )
                        }
                    }
                }

                is DownloadState.Completed -> {
                    setProgress(
                        workDataOf(
                            KEY_DOWNLOADED_BYTES to state.modelFile.length(),
                            KEY_TOTAL_BYTES to state.modelFile.length(),
                        )
                    )
                    finalResult = Result.success(
                        workDataOf(
                            KEY_MODEL_PATH to state.modelFile.absolutePath,
                            KEY_DOWNLOADED_BYTES to state.modelFile.length(),
                        )
                    )
                }

                is DownloadState.Error -> {
                    runAttemptCount++
                    finalResult = if (isTransientErrorMessage(state.message) && runAttemptCount < MAX_WORK_RETRY_ATTEMPTS) {
                        Log.d(TAG, "Transient download error, retry $runAttemptCount/$MAX_WORK_RETRY_ATTEMPTS: ${state.message}")
                        Result.retry()
                    } else {
                        Result.failure(
                            workDataOf(KEY_ERROR_MESSAGE to state.message)
                        )
                    }
                }
            }
        }

        return@withContext finalResult
    }

    private fun createForegroundInfo(
        downloadedBytes: Long,
        totalBytes: Long,
        statusText: String,
    ): ForegroundInfo {
        val notification = buildNotification(
            downloadedBytes = downloadedBytes,
            totalBytes = totalBytes,
            statusText = statusText,
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        downloadedBytes: Long,
        totalBytes: Long,
        statusText: String,
    ): Notification {
        ensureNotificationChannel()
        val hasKnownTotal = totalBytes > 0L
        val maxProgress = if (hasKnownTotal) 1000 else 0
        val currentProgress = if (hasKnownTotal) {
            ((downloadedBytes.toDouble() / totalBytes.toDouble()) * 1000.0)
                .toInt()
                .coerceIn(0, 1000)
        } else {
            0
        }

        return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle("Local AI Model Download")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(maxProgress, currentProgress, !hasKnownTotal)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Model Downloads",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Foreground progress for downloading LiteRT-LM model files"
            setShowBadge(false)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    private fun formatProgressLabel(downloadedBytes: Long, totalBytes: Long): String {
        val dlGb = downloadedBytes / (1024.0 * 1024.0 * 1024.0)
        return if (totalBytes > 0L) {
            val totalGb = totalBytes / (1024.0 * 1024.0 * 1024.0)
            val pct = ((downloadedBytes.toDouble() / totalBytes.toDouble()) * 100.0)
                .toInt()
                .coerceIn(0, 100)
            String.format(Locale.US, "%.2f / %.2f GB (%d%%)", dlGb, totalGb, pct)
        } else {
            String.format(Locale.US, "%.2f GB downloaded", dlGb)
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "gemma_4_e2b_model_download"
        const val MODELS_DIR_NAME = "litertlm_models"
        const val MODEL_FILE_NAME = "gemma-4-E2B-it.litertlm"

        const val KEY_DOWNLOAD_URL = "download_url"
        const val KEY_FILE_NAME = "file_name"
        const val KEY_MODEL_ID = "model_id"
        const val KEY_EXPECTED_BYTES = "expected_bytes"
        const val KEY_EXPECTED_SHA256 = "expected_sha256"

        const val KEY_DOWNLOADED_BYTES = "downloaded_bytes"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_MODEL_PATH = "model_path"
        const val KEY_PAUSED = "paused"
        const val KEY_ERROR_MESSAGE = "error_message"

        private const val CHANNEL_ID = "kizzy_model_download_channel"
        private const val NOTIFICATION_ID = 4021
    internal fun isTransientErrorMessage(message: String): Boolean {
        val lower = message.lowercase(Locale.US)
        return "transient http" in lower ||
            "http 408" in lower ||
            "http 429" in lower ||
            Regex("""\bhttp 5\d\d\b""").containsMatchIn(lower) ||
            "ioexception" in lower ||
            "sockettimeout" in lower ||
            "connectexception" in lower ||
            "unknownhostexception" in lower ||
            "ssl" in lower ||
            "timed out" in lower ||
            "connection reset" in lower ||
            "unexpected end of stream" in lower
    }

        private const val PROGRESS_THROTTLE_MS = 350L
        internal const val MAX_WORK_RETRY_ATTEMPTS = 5

        private const val TAG = "ModelDownloadWorker"
    }
}

/**
 * Extension to enqueue a unique Gemma model download with proper constraints and retry policy.
 *
 * @param workManager The [WorkManager] instance.
 * @param url The model download URL.
 * @param fileName The target `.litertlm` file name.
 * @param expectedBytes Expected file size (used for validation; -1 if unknown).
 * @param expectedSha256 Optional SHA-256 hex digest for integrity verification.
 * @param requireUnmetered Whether to require an unmetered network connection.
 */
fun WorkManager.enqueueGemmaModelDownload(
    url: String,
    fileName: String = ModelDownloadWorker.MODEL_FILE_NAME,
    modelId: String = fileName.substringBeforeLast("."),
    expectedBytes: Long = -1L,
    expectedSha256: String? = null,
    requireUnmetered: Boolean = false,
) {
    val constraints = Constraints.Builder()
        .setRequiredNetworkType(
            if (requireUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED
        )
        .setRequiresStorageNotLow(true)
        .build()

    val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
        .setConstraints(constraints)
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        // Retry failed downloads with exponential backoff (1s → 4s → 9s …) so transient
        // network blips during a multi-GB transfer don't require manual re-tap.
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
        .setInputData(
            workDataOf(
                ModelDownloadWorker.KEY_DOWNLOAD_URL to url,
                ModelDownloadWorker.KEY_FILE_NAME to fileName,
                ModelDownloadWorker.KEY_MODEL_ID to modelId,
                ModelDownloadWorker.KEY_EXPECTED_BYTES to expectedBytes,
                ModelDownloadWorker.KEY_EXPECTED_SHA256 to expectedSha256,
            )
        )
        .build()

    enqueueUniqueWork(
        "${ModelDownloadWorker.UNIQUE_WORK_NAME}_$modelId",
        ExistingWorkPolicy.REPLACE,
        request,
    )
}
