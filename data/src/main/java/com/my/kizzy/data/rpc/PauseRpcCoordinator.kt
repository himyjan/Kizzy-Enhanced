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

class PauseRpcCoordinator private constructor(
    private val appContext: Context,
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
        if (source != null) lastSource = source
        PauseHidePrefs.setHideRpcOnMediaPause(appContext, enabled)
        if (!enabled) WorkManagerHelper.cancelHideRpcOnPause(appContext)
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
        stateMutex.withLock {
            lastSource = source
            mediaPausedOrStopped = isPausedOrStopped
            reconcileLocked()
        }

        // WorkManager owns delayed hide; resume cancels pending hide immediately.
        if (isPausedOrStopped && hideFeatureEnabled) {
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

    suspend fun applyHideNow() = stateMutex.withLock {
        if (hideFeatureEnabled && mediaPausedOrStopped) {
            controller()?.hideManualAndCloned(includeClones = true)
        }
        publishLocked()
    }

    private suspend fun onHidePreferenceChanged(enabled: Boolean) = stateMutex.withLock {
        hideFeatureEnabled = enabled
        reconcileLocked()
    }

    private suspend fun reconcileLocked() {
        val host = controller()
        val shouldHide = hideFeatureEnabled && mediaPausedOrStopped
        if (shouldHide) {
            host?.hideManualAndCloned(includeClones = true)
        } else {
            host?.restoreIfHiddenByPause()
        }
        publishLocked()
    }

    private fun publishLocked() {
        _state.value = PauseCoordinationState(
            hideOnMediaPauseEnabled = hideFeatureEnabled,
            isMediaPausedOrStopped = mediaPausedOrStopped,
            isRpcHiddenByPause = controller()?.isCurrentlyHidingAny == true,
            lastTriggeredFrom = lastSource,
        )
    }

    private fun controller(): ManualAndClonedRpcController? =
        PauseRpcHostRegistry.current()?.let { currentHost ->
            ManualAndClonedRpcController(appContext, currentHost)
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
