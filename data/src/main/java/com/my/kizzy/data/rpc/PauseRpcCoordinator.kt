package com.my.kizzy.enhanced.rpc.pause

import android.content.Context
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
    val lastTriggeredFrom: RpcPauseSource? = null
)

class PauseRpcCoordinator private constructor(
    private val appContext: Context,
    private val controller: ManualAndClonedRpcController
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateMutex = Mutex()

    private var hideFeatureEnabled: Boolean = false
    private var mediaPausedOrStopped: Boolean = false
    private var lastSource: RpcPauseSource? = null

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
        if (source != null) {
            lastSource = source
        }
        PauseHidePrefs.setHideRpcOnMediaPause(appContext, enabled)
        scope.launch {
            stateMutex.withLock {
                hideFeatureEnabled = enabled
                reconcileLocked()
            }
        }
    }

    suspend fun onMediaPlaybackChanged(
        isPausedOrStopped: Boolean,
        source: RpcPauseSource = RpcPauseSource.MEDIA_RPC
    ) = stateMutex.withLock {
        lastSource = source
        mediaPausedOrStopped = isPausedOrStopped
        reconcileLocked()
    }

    suspend fun onMediaSessionReleased() = stateMutex.withLock {
        mediaPausedOrStopped = false
        reconcileLocked()
    }

    private suspend fun onHidePreferenceChanged(enabled: Boolean) = stateMutex.withLock {
        hideFeatureEnabled = enabled
        reconcileLocked()
    }

    private suspend fun reconcileLocked() {
        val shouldHide = hideFeatureEnabled && mediaPausedOrStopped
        if (shouldHide) {
            controller.hideManualAndCloned(includeClones = true)
        } else {
            controller.restoreIfHiddenByPause()
        }

        _state.value = PauseCoordinationState(
            hideOnMediaPauseEnabled = hideFeatureEnabled,
            isMediaPausedOrStopped = mediaPausedOrStopped,
            isRpcHiddenByPause = controller.isCurrentlyHidingAny,
            lastTriggeredFrom = lastSource
        )
    }

    companion object {
        @Volatile
        private var instance: PauseRpcCoordinator? = null

        fun getInstance(context: Context, host: RpcTargetHost): PauseRpcCoordinator {
            return instance ?: synchronized(this) {
                instance ?: PauseRpcCoordinator(
                    appContext = context.applicationContext,
                    controller = ManualAndClonedRpcController(context.applicationContext, host)
                ).also { instance = it }
            }
        }
    }
}