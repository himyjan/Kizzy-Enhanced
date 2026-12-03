package com.himyjan.kizzy.enhanced.rpc.pause

import android.content.Context
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.preference.PauseHidePrefs
import com.himyjan.kizzy.preference.RpcPauseSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Immutable snapshot of pause-hide preferences, media playback state, and active RPC hide state.
 */
data class PauseCoordinationState(
    val hideOnMediaPauseEnabled: Boolean = false,
    val hideManualAndClonedOnPauseEnabled: Boolean = false,
    val isMediaPausedOrStopped: Boolean = false,
    val isRpcHiddenByPause: Boolean = false,
    val lastTriggeredFrom: RpcPauseSource? = null,
)

/**
 * Single coordinator reconciling media playback state, [PauseHidePrefs],
 * WorkManager safety-net scheduling, and [ManualAndClonedRpcController].
 *
 * Reads both [PauseHidePrefs.hideRpcOnMediaPauseFlow] and
 * [PauseHidePrefs.hideManualAndClonedOnPauseFlow] so pausing or stopping media
 * can independently hide Media RPC and/or Manual & cloned RPCs.
 */
class PauseRpcCoordinator private constructor(
    context: Context,
) {
    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateMutex = Mutex()

    private var hideFeatureEnabled: Boolean = false
    private var hideManualAndClonedEnabled: Boolean = false
    private var mediaPausedOrStopped: Boolean = false
    private var lastSource: RpcPauseSource? = null
    private var cachedController: ManualAndClonedRpcController? = null

    private val _state = MutableStateFlow(PauseCoordinationState())

    /** Observable state flow reflecting current pause-hide preferences and runtime hide status. */
    val state: StateFlow<PauseCoordinationState> = _state.asStateFlow()

    init {
        scope.launch {
            combine(
                PauseHidePrefs.hideRpcOnMediaPauseFlow(appContext),
                PauseHidePrefs.hideManualAndClonedOnPauseFlow(appContext),
            ) { hideMedia, hideManual ->
                Pair(hideMedia, hideManual)
            }
                .collectLatest { (hideMedia, hideManual) ->
                    onHidePreferencesChanged(hideMedia, hideManual)
                }
        }
    }

    /** Updates whether Media RPC should be hidden while media is paused or stopped. */
    fun setHideRpcOnMediaPause(enabled: Boolean, source: RpcPauseSource? = null) {
        PauseHidePrefs.setHideRpcOnMediaPause(appContext, enabled)
        scope.launch {
            stateMutex.withLock {
                if (source != null) lastSource = source
                hideFeatureEnabled = enabled
                if (!enabled && !hideManualAndClonedEnabled) {
                    WorkManagerHelper.cancelHideRpcOnPause(appContext)
                }
                reconcileLocked()
            }
        }
    }

    /** Updates whether Manual RPC and cloned RPCs should be hidden while media is paused or stopped. */
    fun setHideManualAndClonedOnPause(enabled: Boolean, source: RpcPauseSource? = null) {
        PauseHidePrefs.setHideManualAndClonedOnPause(appContext, enabled)
        scope.launch {
            stateMutex.withLock {
                if (source != null) lastSource = source
                hideManualAndClonedEnabled = enabled
                if (!enabled && !hideFeatureEnabled) {
                    WorkManagerHelper.cancelHideRpcOnPause(appContext)
                }
                reconcileLocked()
            }
        }
    }

    /** Reconciles RPC hide state when media playback transitions between active and paused/stopped. */
    suspend fun onMediaPlaybackChanged(
        isPausedOrStopped: Boolean,
        source: RpcPauseSource = RpcPauseSource.MEDIA_RPC,
    ) {
        val shouldScheduleSafetyNet = stateMutex.withLock {
            lastSource = source
            mediaPausedOrStopped = isPausedOrStopped
            reconcileLocked()
            isPausedOrStopped && (hideFeatureEnabled || hideManualAndClonedEnabled)
        }

        if (shouldScheduleSafetyNet) {
            WorkManagerHelper.scheduleHideRpcOnPause(appContext, delaySeconds = 1L)
        } else if (!isPausedOrStopped) {
            WorkManagerHelper.cancelHideRpcOnPause(appContext)
        }
    }

    /** Clears paused media state when the tracked media session is released. */
    suspend fun onMediaSessionReleased() {
        stateMutex.withLock {
            mediaPausedOrStopped = false
            reconcileLocked()
        }
        WorkManagerHelper.cancelHideRpcOnPause(appContext)
    }

    /**
     * Called by `HideRpcOnPauseHiltWorker` to enforce hide state after delay or
     * if a host registered after the initial pause event.
     */
    suspend fun applyHideNow() = stateMutex.withLock {
        val ctrl = controllerLocked()
        if (mediaPausedOrStopped) {
            if (hideFeatureEnabled) {
                ctrl?.hideMediaOnly()
            }
            if (hideManualAndClonedEnabled) {
                ctrl?.hideManualAndClonesOnly(includeClones = true)
            }
        }
        publishLocked()
    }

    private suspend fun onHidePreferencesChanged(hideMedia: Boolean, hideManual: Boolean) = stateMutex.withLock {
        hideFeatureEnabled = hideMedia
        hideManualAndClonedEnabled = hideManual
        reconcileLocked()
    }

    private suspend fun reconcileLocked() {
        val ctrl = controllerLocked()
        val shouldHideMedia = hideFeatureEnabled && mediaPausedOrStopped
        val shouldHideManualAndClones = hideManualAndClonedEnabled && mediaPausedOrStopped

        if (!shouldHideMedia && !shouldHideManualAndClones) {
            ctrl?.restoreIfHiddenByPause()
        } else {
            if (shouldHideMedia) {
                ctrl?.hideMediaOnly()
            }
            if (shouldHideManualAndClones) {
                ctrl?.hideManualAndClonesOnly(includeClones = true)
            }
        }
        publishLocked()
    }

    private suspend fun publishLocked() {
        val hiddenAny = cachedController?.isCurrentlyHidingAny() == true
        _state.value = PauseCoordinationState(
            hideOnMediaPauseEnabled = hideFeatureEnabled,
            hideManualAndClonedOnPauseEnabled = hideManualAndClonedEnabled,
            isMediaPausedOrStopped = mediaPausedOrStopped,
            isRpcHiddenByPause = hiddenAny,
            lastTriggeredFrom = lastSource,
        )
    }

    private fun controllerLocked(): ManualAndClonedRpcController? {
        val currentHost = PauseRpcHostRegistry.current()
        if (currentHost == null) {
            cachedController = null
            return null
        }
        val existing = cachedController
        if (existing != null && existing.host == currentHost) {
            return existing
        }
        return ManualAndClonedRpcController(appContext, currentHost).also {
            cachedController = it
        }
    }

    companion object {
        @Volatile
        private var instance: PauseRpcCoordinator? = null

        /** Returns the singleton [PauseRpcCoordinator] for the application. */
        fun get(context: Context): PauseRpcCoordinator =
            instance ?: synchronized(this) {
                instance ?: PauseRpcCoordinator(context.applicationContext).also { instance = it }
            }
    }
}