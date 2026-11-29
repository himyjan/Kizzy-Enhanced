package com.my.kizzy.enhanced.rpc.pause

import android.content.Context
import com.my.kizzy.data.work.WorkManagerHelper
import com.my.kizzy.preference.PauseHidePrefs
import com.my.kizzy.preference.RpcPauseSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PauseCoordinationState(
    val hideOnMediaPauseEnabled: Boolean = false,
    val isMediaPausedOrStopped: Boolean = false,
    val isRpcHiddenByPause: Boolean = false,
    val lastTriggeredFrom: RpcPauseSource? = null,
)

/**
 * Single coordinator reconciling media playback state, [PauseHidePrefs],
 * WorkManager safety-net scheduling, and [ManualAndClonedRpcController][cite: 3, 7, 17].
 */
class PauseRpcCoordinator private constructor(
    context: Context,
) {
    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateMutex = Mutex()

    private var hideFeatureEnabled: Boolean = false
    private var mediaPausedOrStopped: Boolean = false
    private var lastSource: RpcPauseSource? = null
    private var cachedController: ManualAndClonedRpcController? = null

    private val _state = MutableStateFlow(PauseCoordinationState())
    val state: StateFlow<PauseCoordinationState> = _state.asStateFlow()

    init {
        scope.launch {
            PauseHidePrefs.hideRpcOnMediaPauseFlow(appContext).collectLatest { enabled ->
                onHidePreferenceChanged(enabled)
            }
        }
    }

    fun setHideRpcOnMediaPause(enabled: Boolean, source: RpcPauseSource? = null) {
        if (source != null) lastSource = source
        PauseHidePrefs.setHideRpcOnMediaPause(appContext, enabled)
        if (!enabled) {
            WorkManagerHelper.cancelHideRpcOnPause(appContext)
        }
        scope.launch {
            stateMutex.withLock {
                hideFeatureEnabled = enabled
                reconcileLocked()
            }
        }
    }

    suspend fun onMediaPlaybackChanged(
        isPausedOrStopped: Boolean,
        source: RpcPauseSource = RpcPauseSource.MEDIA_RPC,
    ) {
        val shouldScheduleSafetyNet = stateMutex.withLock {
            lastSource = source
            mediaPausedOrStopped = isPausedOrStopped
            reconcileLocked()
            isPausedOrStopped && hideFeatureEnabled
        }

        if (shouldScheduleSafetyNet) {
            WorkManagerHelper.scheduleHideRpcOnPause(appContext, delaySeconds = 1L)
        } else if (!isPausedOrStopped) {
            WorkManagerHelper.cancelHideRpcOnPause(appContext)
        }
    }

    suspend fun onMediaSessionReleased() {
        stateMutex.withLock {
            mediaPausedOrStopped = false
            reconcileLocked()
        }
        WorkManagerHelper.cancelHideRpcOnPause(appContext)
    }

    /**
     * Called by [com.my.kizzy.data.work.HideRpcOnPauseHiltWorker] to enforce hide state
     * after delay or if a host registered after the initial pause event[cite: 3, 16].
     */
    suspend fun applyHideNow() = stateMutex.withLock {
        if (hideFeatureEnabled && mediaPausedOrStopped) {
            controllerLocked()?.hideManualAndCloned(includeClones = true)
        }
        publishLocked()
    }

    private suspend fun onHidePreferenceChanged(enabled: Boolean) = stateMutex.withLock {
        hideFeatureEnabled = enabled
        reconcileLocked()
    }

    private suspend fun reconcileLocked() {
        val ctrl = controllerLocked()
        val shouldHide = hideFeatureEnabled && mediaPausedOrStopped
        if (shouldHide) {
            ctrl?.hideManualAndCloned(includeClones = true)
        } else {
            ctrl?.restoreIfHiddenByPause()
        }
        publishLocked()
    }

    private suspend fun publishLocked() {
        val hiddenAny = cachedController?.isCurrentlyHidingAny() == true
        _state.value = PauseCoordinationState(
            hideOnMediaPauseEnabled = hideFeatureEnabled,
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

        fun get(context: Context): PauseRpcCoordinator =
            instance ?: synchronized(this) {
                instance ?: PauseRpcCoordinator(context.applicationContext).also { instance = it }
            }
    }
}