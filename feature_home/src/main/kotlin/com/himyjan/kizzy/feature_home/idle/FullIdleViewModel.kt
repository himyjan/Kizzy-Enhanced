package com.himyjan.kizzy.feature_home.idle

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.domain.idle.FullIdleEffect
import com.himyjan.kizzy.domain.idle.FullIdlePreferences
import com.himyjan.kizzy.domain.idle.FullIdleSnapshot
import com.himyjan.kizzy.domain.idle.FullIdleUiState
import com.himyjan.kizzy.domain.idle.RpcServiceKind
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Owns Full Idle state, snapshot capture, and the confirmation flow. */
@HiltViewModel
class FullIdleViewModel @Inject constructor(
    private val preferences: FullIdlePreferences,
    private val controller: IdleBackgroundController,
) : ViewModel() {

    private val showConfirmDialog = MutableStateFlow(false)
    private val activeServices = MutableStateFlow<Set<RpcServiceKind>>(emptySet())
    private val activeWorkNames = MutableStateFlow<Set<String>>(emptySet())

    init {
        controller.observeActiveRpcServices()
            .onEach { activeServices.value = it }
            .launchIn(viewModelScope)
        controller.observeActiveWorkNames()
            .onEach { activeWorkNames.value = it }
            .launchIn(viewModelScope)
    }

    private val _effects = MutableSharedFlow<FullIdleEffect>(extraBufferCapacity = 1)
    val effects: SharedFlow<FullIdleEffect> = _effects.asSharedFlow()

    val uiState: StateFlow<FullIdleUiState> = combine(
        combine(preferences.isFullIdle, preferences.lastSnapshot) { idle, snapshot ->
            idle to snapshot
        },
        combine(
            activeServices,
            controller.observeActiveWorkCount(),
            controller.observeActiveDownloads(),
            showConfirmDialog,
        ) { services, workCount, hasDownload, confirm ->
            Quad(services, workCount, hasDownload, confirm)
        },
    ) { (isFullIdle, snapshot), (services, workCount, hasDownload, confirm) ->
        FullIdleUiState(
            isFullIdle = isFullIdle,
            // Never show stale service counts while paused; the snapshot keeps restore data.
            activeServiceCount = if (isFullIdle) 0 else services.size,
            queuedWorkCount = workCount,
            hasActiveDownload = hasDownload,
            showConfirmDialog = confirm,
            lastSnapshot = snapshot,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = FullIdleUiState(),
    )

    fun onRequestToggleFullIdle(targetFullIdle: Boolean) {
        if (!targetFullIdle) {
            exitFullIdle()
            return
        }
        val current = uiState.value
        val hasRunningWork = current.hasActiveDownload ||
            current.activeServiceCount > 0 ||
            current.queuedWorkCount > 0
        if (hasRunningWork) {
            showConfirmDialog.value = true
        } else {
            applyEnterFullIdle(hardCancelAllWork = false)
        }
    }

    fun onConfirmHardIdle() {
        showConfirmDialog.value = false
        applyEnterFullIdle(hardCancelAllWork = true)
    }

    fun onDismissConfirmDialog() {
        showConfirmDialog.value = false
    }

    fun exitFullIdle() {
        viewModelScope.launch {
            val snapshot = preferences.lastSnapshot.value
            preferences.setFullIdle(false)
            // The controller owns restoring both services and the recurring jobs that were
            // paused, so the status counts reflect the real state again on this tick.
            controller.exitFullIdle(snapshot)
            _effects.tryEmit(FullIdleEffect.ShowMessage("Background activity restored"))
        }
    }

    fun isFullIdle(): Boolean = preferences.isFullIdle.value

    private fun applyEnterFullIdle(hardCancelAllWork: Boolean) {
        viewModelScope.launch {
            val running = activeServices.value
            val pausedWork = activeWorkNames.value
            val snapshot = FullIdleSnapshot(
                appDetectionRunning = RpcServiceKind.APP_DETECTION in running,
                manualRpcRunning = RpcServiceKind.MANUAL in running,
                mediaRpcRunning = RpcServiceKind.MEDIA in running,
                widgetSyncWasActive = pausedWork.isNotEmpty(),
                activeWorkNames = pausedWork,
            )
            // Persist the snapshot first: a crash mid-toggle must never leave the app
            // paused with an empty restore mask.
            preferences.saveSnapshot(snapshot)
            preferences.setFullIdle(true)
            controller.enterFullIdle(snapshot = snapshot, hardCancelAllWork = hardCancelAllWork)
            _effects.tryEmit(FullIdleEffect.ShowMessage("Full Idle Mode enabled"))
        }
    }

    private data class Quad(
        val services: Set<RpcServiceKind>,
        val workCount: Int,
        val hasDownload: Boolean,
        val confirm: Boolean,
    )
}
