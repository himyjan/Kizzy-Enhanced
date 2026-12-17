package com.himyjan.kizzy.data.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import com.himyjan.kizzy.data.get_current_data.media.GetCurrentPlayingMedia
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.enhanced.rpc.pause.PauseRpcCoordinator
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.Prefs.MEDIA_RPC_ENABLE_TIMESTAMPS
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Shared IO helper for catalog/game metadata refreshes with retry and cancellation safety.
 */
private suspend fun refreshCatalogWithRetry(
    repository: KizzyRepository,
    logger: Logger,
    tag: String,
    operationName: String,
): Result = withContext(Dispatchers.IO) {
    try {
        repository.getGames()
        Result.success()
    } catch (e: CancellationException) {
        // Rethrow so WorkManager marks cancelled work cleanly rather than retrying.
        throw e
    } catch (e: Exception) {
        logger.w(tag, "$operationName failed: ${e.message}")
        Result.retry()
    }
}

/**
 * Hilt-injected worker for periodic Discord RPC catalog/metadata synchronization.
 */
@HiltWorker
class RpcSyncHiltWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val kizzyRepository: KizzyRepository,
    private val logger: Logger,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result =
        refreshCatalogWithRetry(
            repository = kizzyRepository,
            logger = logger,
            tag = TAG,
            operationName = "RPC sync",
        )

    companion object {
        const val TAG = "RpcSyncHiltWorker"
    }
}

/**
 * Hilt-injected worker for periodic cache and log directory cleanup.
 */
@HiltWorker
class CleanupHiltWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val logger: Logger,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val appCtx = applicationContext
            deleteContentsRecursively(appCtx.cacheDir, keepRoot = true)

            val logsDir = File(appCtx.filesDir, "logs")
            if (logsDir.exists()) {
                deleteContentsRecursively(logsDir, keepRoot = true)
            }

            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Cleanup failed: ${e.message}")
            Result.retry()
        }
    }

    /**
     * Recursively deletes children of [fileOrDirectory]. Preserves [fileOrDirectory] itself
     * when [keepRoot] is `true`.
     */
    private fun deleteContentsRecursively(fileOrDirectory: File, keepRoot: Boolean) {
        if (fileOrDirectory.isDirectory) {
            fileOrDirectory.listFiles()?.forEach { child ->
                deleteContentsRecursively(child, keepRoot = false)
            }
        }
        if (!keepRoot && !fileOrDirectory.delete()) {
            logger.w(TAG, "Failed to delete ${fileOrDirectory.absolutePath}")
        }
    }

    companion object {
        const val TAG = "CleanupHiltWorker"
    }
}

/**
 * Hilt-injected worker for background application/catalog checks.
 */
@HiltWorker
class AppDetectionHiltWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val kizzyRepository: KizzyRepository,
    private val logger: Logger,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result =
        refreshCatalogWithRetry(
            repository = kizzyRepository,
            logger = logger,
            tag = TAG,
            operationName = "App detection check",
        )

    companion object {
        const val TAG = "AppDetectionHiltWorker"
    }
}

/**
 * Hilt-injected worker that restores Rich Presence state after process death or task removal
 * when RPC options and an active media session are present.
 */
@HiltWorker
class RpcRecoveryHiltWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val kizzyRPC: KizzyRPC,
    private val getCurrentPlayingMedia: GetCurrentPlayingMedia,
    private val logger: Logger,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        logger.d(LOG_TAG, "[$startTime] Recovery worker started")

        try {
            // Never rebuild presence after the user explicitly turned RPC off. A recovery
            // worker may already be queued from an earlier onTaskRemoved before the stop;
            // the durable guard is the source of truth at execution time.
            if (Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false] ||
                Prefs[Prefs.RPC_LOGOUT_SUPPRESSED, false]
            ) {
                logger.d(LOG_TAG, "Recovery work skipped: RPC was explicitly stopped")
                return@withContext Result.success()
            }

            val rpcFeaturesEnabled = Prefs[Prefs.RPC_DEFAULT_BUTTON1_LABEL, ""].isNotBlank() ||
                Prefs[Prefs.RPC_DEFAULT_BUTTON2_LABEL, ""].isNotBlank()

            if (!rpcFeaturesEnabled) {
                logger.d(LOG_TAG, "Recovery work skipped: RPC not enabled")
                return@withContext Result.success()
            }

            val playingMedia = getCurrentPlayingMedia()
            if (playingMedia.name.isBlank()) {
                logger.d(LOG_TAG, "Recovery work: no active media session")
                return@withContext Result.success()
            }

            val enableTimestamps = Prefs[MEDIA_RPC_ENABLE_TIMESTAMPS, true]
            kizzyRPC.apply {
                setName(playingMedia.name)
                setType(
                    ActivityTypeResolver.resolve(
                        packageName = playingMedia.appPackage,
                        isMusicMetadata = playingMedia.isMusicMetadata,
                        fallback = Prefs[Prefs.CUSTOM_ACTIVITY_TYPE, ActivityTypeResolver.PLAYING],
                        useAutomaticDetection = Prefs[Prefs.AUTO_ACTIVITY_TYPE, true],
                    )
                )
                setDetails(playingMedia.details)
                setState(playingMedia.state)
                setStartOffsetMs(if (enableTimestamps) playingMedia.startOffset?.inWholeMilliseconds else null)
                setEndOffsetMs(if (enableTimestamps) playingMedia.endOffset?.inWholeMilliseconds else null)
                setStatus(Prefs[Prefs.CUSTOM_ACTIVITY_STATUS, "dnd"])
                setLargeImage(playingMedia.largeImage, playingMedia.largeText)
                setSmallImage(playingMedia.smallImage, playingMedia.smallText)
                build()
            }

            val elapsed = System.currentTimeMillis() - startTime
            logger.d(
                LOG_TAG,
                "Recovery work completed in ${elapsed}ms: RPC presence restored for ${playingMedia.name}",
            )
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startTime
            logger.e(LOG_TAG, "RPC recovery failed after ${elapsed}ms: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        const val TAG = "RpcRecoveryHiltWorker"
        private const val LOG_TAG = "MediaRPC"
    }
}

/**
 * Hilt-injected worker that applies the delayed or safety-net hide-on-pause RPC action.
 */
@HiltWorker
class HideRpcOnPauseHiltWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val logger: Logger,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            PauseRpcCoordinator.get(applicationContext).applyHideNow()
            logger.d(LOG_TAG, "Hide-on-pause worker executed")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(LOG_TAG, "Hide-on-pause worker failed: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        const val TAG = "HideRpcOnPauseHiltWorker"
        private const val LOG_TAG = "MediaRPC"
    }
}

/**
 * Hilt-injected worker that restores active persisted home/clone RPC sessions in `:data`
 * after process death or task removal without depending on `:feature-rpc-base`.
 */
@HiltWorker
class CloneRpcHiltWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val multiRpcManager: MultiRpcManager,
    private val logger: Logger,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            // Ensure slot groups for active instance IDs are initialized first.
            multiRpcManager.loadSessionsFromPrefs()

            val activeInstanceIds = Prefs.getActiveRpcInstanceIds()
            val clonesToRestore = Prefs.getHomeRpcInstances()
                .distinctBy { it.id }
                .filter { instance -> instance.id.isNotBlank() && instance.id in activeInstanceIds }

            if (clonesToRestore.isEmpty()) {
                logger.d(LOG_TAG, "No active persisted clone RPC instances to restore")
                return@withContext Result.success()
            }

            val restoredCount: Int = coroutineScope {
                clonesToRestore.map { instance ->
                    async {
                        // Slot IDs must match MultiRpcManager constants:
                        // "1"=Media, "2"=Custom, "3"=Manual, "4"=App Detection.
                        val slotId = when (instance.type) {
                            "media_rpc" -> "1"
                            "custom_rpc" -> "2"
                            "manual_rpc" -> "3"
                            "app_detection_rpc" -> "4"
                            else -> return@async 0
                        }

                        if (instance.type == "custom_rpc" && instance.config.isNotBlank()) {
                            val existingCfg = Prefs.getCustomRpcConfig(instance.id)
                            if (existingCfg.isBlank()) {
                                Prefs[Prefs.customRpcConfigKey(instance.id)] = instance.config
                            }
                        }

                        multiRpcManager.addInstance(
                            slotId = slotId,
                            instanceId = instance.id,
                            oauthIndex = instance.oauthIndex,
                        )
                        1
                    }
                }.awaitAll().sum()
            }

            logger.d(LOG_TAG, "Restored $restoredCount clone RPC session(s) in parallel")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(LOG_TAG, "Clone RPC worker failed: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        const val TAG = "CloneRpcHiltWorker"
        private const val LOG_TAG = "CloneRPC"
    }
}