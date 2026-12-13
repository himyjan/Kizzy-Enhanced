package com.himyjan.kizzy.enhanced.rpc.pause

import android.content.Context
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import com.himyjan.kizzy.preference.RpcPauseSource
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates hiding Discord Rich Presence when media playback pauses or stops.
 *
 * Debounces brief pauses/buffering transitions and guards against race conditions between
 * [MediaPauseBridge], resume events, and [com.himyjan.kizzy.data.work.HideRpcOnPauseHiltWorker].
 */
class PauseRpcCoordinator private constructor(
    private val appContext: Context,
    private val multiRpcManager: MultiRpcManager,
    private val logger: Logger,
) {

    // Hilt generates HiltWrapper_PauseRpcCoordinator_CoordinatorEntryPoint in this package,
    // which must be able to extend CoordinatorEntryPoint (so it cannot be `private`).
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface CoordinatorEntryPoint {
        fun multiRpcManager(): MultiRpcManager
        fun logger(): Logger
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateMutex = Mutex()
    private val hideGeneration = AtomicLong(0L)

    private var pendingHideJob: Job? = null
    private var isPausedTracked: Boolean = false
    private var isHiddenOnPause: Boolean = false

    /**
     * Handles playback state transitions reported by [MediaPauseBridge].
     *
     * When playback resumes (`isPausedOrStopped == false`), any pending hide timer is cancelled
     * and [isHiddenOnPause] is cleared so the next media update can re-publish presence immediately.
     */
    suspend fun onMediaPlaybackChanged(
        isPausedOrStopped: Boolean,
        source: RpcPauseSource = RpcPauseSource.MEDIA_RPC,
    ) {
        if (!isHideOnPauseEnabled()) {
            // Reset any tracked pause state if the feature is disabled.
            stateMutex.withLock {
                hideGeneration.incrementAndGet()
                pendingHideJob?.cancel()
                pendingHideJob = null
                isPausedTracked = false
                isHiddenOnPause = false
            }
            return
        }

        if (!isPausedOrStopped) {
            stateMutex.withLock {
                val wasHidden = isHiddenOnPause
                hideGeneration.incrementAndGet()
                pendingHideJob?.cancel()
                pendingHideJob = null
                isPausedTracked = false
                isHiddenOnPause = false
                if (wasHidden) {
                    logger.d(LOG_TAG, "Playback resumed ($source); cleared pause-hide state")
                }
            }
            return
        }

        val delayMs = hideDelayMs()
        stateMutex.withLock {
            if (isPausedTracked || isHiddenOnPause) {
                return@withLock
            }
            isPausedTracked = true
            val token = hideGeneration.incrementAndGet()
            pendingHideJob?.cancel()

            if (delayMs <= 0L) {
                logger.d(LOG_TAG, "Playback paused ($source); hiding RPC immediately")
                applyHideInternal(expectedGeneration = token)
            } else {
                logger.d(LOG_TAG, "Playback paused ($source); scheduling RPC hide in ${delayMs}ms")
                pendingHideJob = scope.launch {
                    try {
                        delay(delayMs)
                        applyHideInternal(expectedGeneration = token)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.w(LOG_TAG, "Delayed pause-hide failed: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Resets pause tracking when the tracked media session is released/destroyed.
     */
    suspend fun onMediaSessionReleased() {
        stateMutex.withLock {
            hideGeneration.incrementAndGet()
            pendingHideJob?.cancel()
            pendingHideJob = null
            isPausedTracked = false
            isHiddenOnPause = false
            logger.d(LOG_TAG, "Media session released; reset pause coordinator state")
        }
    }

    /**
     * Immediately applies the hide-on-pause RPC action (used by [HideRpcOnPauseHiltWorker]
     * as a delayed or safety-net execution path).
     */
    suspend fun applyHideNow() {
        if (!isHideOnPauseEnabled()) {
            logger.d(LOG_TAG, "applyHideNow skipped: hide-on-pause disabled")
            return
        }
        val token = stateMutex.withLock {
            pendingHideJob?.cancel()
            pendingHideJob = null
            isPausedTracked = true
            hideGeneration.incrementAndGet()
        }
        applyHideInternal(expectedGeneration = token)
    }

    private suspend fun applyHideInternal(expectedGeneration: Long) {
        withContext(NonCancellable) {
            // Snapshot target sessions under lock to avoid holding stateMutex across IPC calls.
            val targets = stateMutex.withLock {
                if (expectedGeneration != hideGeneration.get()) {
                    logger.d(LOG_TAG, "Skipping stale hide generation=$expectedGeneration")
                    return@withLock emptyList()
                }
                if (!isPausedTracked) {
                    logger.d(LOG_TAG, "Skipping hide: playback is no longer paused")
                    return@withLock emptyList()
                }
                buildList {
                    multiRpcManager.sessionWithoutBuiltIn(SLOT_MEDIA)?.let { add(it) }
                    val activeIds = Prefs.getActiveRpcInstanceIds()
                    val mediaClones = Prefs.getHomeRpcInstances()
                        .filter { it.type == "media_rpc" && it.id in activeIds && it.id != RPC_INSTANCE_MEDIA }
                    for (clone in mediaClones) {
                        multiRpcManager.customSession(clone.id)?.let { add(it) }
                    }
                }
            }

            try {
                for (session in targets) {
                    // Re-verify generation before clearing in case resume or release happened concurrently.
                    val stillValid = stateMutex.withLock {
                        expectedGeneration == hideGeneration.get() && isPausedTracked
                    }
                    if (!stillValid) {
                        logger.d(LOG_TAG, "Aborting clearPresence: hide generation=$expectedGeneration superseded")
                        return@withContext
                    }
                    session.clearPresence()
                }
                stateMutex.withLock {
                    if (expectedGeneration == hideGeneration.get() && isPausedTracked) {
                        isHiddenOnPause = true
                        logger.d(LOG_TAG, "Media RPC presence cleared on pause")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(LOG_TAG, "Failed to clear Media RPC presence on pause: ${e.message}")
            }
        }
    }

    private fun isHideOnPauseEnabled(): Boolean =
        runCatching { Prefs[Prefs.MEDIA_RPC_HIDE_ON_PAUSE, false] }.getOrDefault(false)

    // Replace with your Prefs key once confirmed (e.g., Prefs[Prefs.<YOUR_DELAY_KEY>, DEFAULT_HIDE_DELAY_MS]).
    private fun hideDelayMs(): Long = DEFAULT_HIDE_DELAY_MS

    companion object {
        private const val LOG_TAG = "PauseRpcCoordinator"
        private const val SLOT_MEDIA = "1"
        private const val DEFAULT_HIDE_DELAY_MS = 2_500L

        @Volatile
        private var instance: PauseRpcCoordinator? = null

        fun get(context: Context): PauseRpcCoordinator {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: run {
                    val entryPoint = EntryPointAccessors.fromApplication(
                        appCtx,
                        CoordinatorEntryPoint::class.java,
                    )
                    PauseRpcCoordinator(
                        appContext = appCtx,
                        multiRpcManager = entryPoint.multiRpcManager(),
                        logger = entryPoint.logger(),
                    ).also { instance = it }
                }
            }
        }
    }
}