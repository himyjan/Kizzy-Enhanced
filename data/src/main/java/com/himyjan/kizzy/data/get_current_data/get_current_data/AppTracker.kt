/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * AppTracker.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.get_current_data

import android.util.Log
import com.himyjan.kizzy.data.get_current_data.app.GetCurrentlyRunningApp
import com.himyjan.kizzy.data.get_current_data.media.GetCurrentPlayingMedia
import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.domain.interfaces.LogTags
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Periodically polls active media sessions and foreground app state to produce a
 * deduplicated stream of [CommonRpc] presence payloads for an optional [instanceId][cite: 18].
 *
 * Resolution priority per poll tick:
 * 1. Active/enabled media playback from [GetCurrentPlayingMedia].
 * 2. Current foreground application from [GetCurrentlyRunningApp].
 * 3. Empty [CommonRpc] when neither is active (so downstream consumers can clear presence).
 */
class AppTracker @Inject constructor(
    private val getCurrentlyRunningApp: GetCurrentlyRunningApp,
    private val getCurrentPlayingMedia: GetCurrentPlayingMedia,
) {

    /**
     * Returns a cold [Flow] of [CommonRpc] snapshots polled every [POLL_INTERVAL_MS].
     *
     * Runs media and usage-stats queries on [Dispatchers.IO] and deduplicates consecutive
     * identical payloads via [distinctUntilChanged][cite: 18].
     */
    fun getCurrentAppData(instanceId: String? = null): Flow<CommonRpc> = flow {
        while (currentCoroutineContext().isActive) {
            currentCoroutineContext().ensureActive()

            val nextRpc = try {
                pollSnapshot(instanceId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(
                    LogTags.APP_DETECTION,
                    "$TAG: transient error polling snapshot for instanceId=$instanceId",
                    e,
                )
                null
            }

            if (nextRpc != null) {
                emit(nextRpc)
            }

            delay(POLL_INTERVAL_MS)
        }
    }
        .distinctUntilChanged()
        .catch { exception ->
            if (exception is CancellationException) throw exception
            Log.e(
                LogTags.APP_DETECTION,
                "$TAG: fatal error while tracking current app/media data (instanceId=$instanceId)",
                exception,
            )
        }

    private suspend fun pollSnapshot(instanceId: String?): CommonRpc = withContext(Dispatchers.IO) {
        val currentMedia = getCurrentPlayingMedia(instanceId)
        if (currentMedia.name.isNotBlank()) {
            Log.d(
                LogTags.APP_DETECTION,
                "$TAG: media active -> name=${currentMedia.name} pkg=${currentMedia.packageName} instanceId=$instanceId",
            )
            return@withContext currentMedia
        }

        val currentApp = getCurrentlyRunningApp()
        if (currentApp.name.isNotBlank()) {
            Log.d(
                LogTags.APP_DETECTION,
                "$TAG: foreground app active -> name=${currentApp.name} pkg=${currentApp.packageName} instanceId=$instanceId",
            )
            return@withContext currentApp
        }

        Log.d(LogTags.APP_DETECTION, "$TAG: no active media or foreground app (instanceId=$instanceId)")
        CommonRpc()
    }

    private companion object {
        const val TAG = "AppTracker"
        const val POLL_INTERVAL_MS = 5_000L
    }
}