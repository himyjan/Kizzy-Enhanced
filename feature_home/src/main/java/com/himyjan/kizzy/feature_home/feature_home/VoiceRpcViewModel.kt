/*
 *
 * ******************************************************************
 * *  *  * VoiceRpcViewModel.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature_home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.domain.rpc.DiagnosticLogStore
import com.himyjan.kizzy.domain.rpc.HybridAssistantRouter
import com.himyjan.kizzy.domain.rpc.VoiceRpcTurnState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * UI state rendered by [VoiceRpcHomeCard] and its surrounding screen.
 */
data class VoiceRpcUiState(
    val voiceRpcEnabled: Boolean = false,
    val isSpeakingConfirmation: Boolean = false,
    val hasRecordAudioPermission: Boolean = false,
    val showPermissionRationaleDialog: Boolean = false,
    val turnState: VoiceRpcTurnState? = null,
)

/**
 * Coordinates runtime `RECORD_AUDIO` permission state, single-turn voice RPC
 * execution via [HybridAssistantRouter.executeVoiceCommand], and non-overlapping
 * spoken confirmations via [VoiceConfirmationSpeaker].
 *
 * All voice turn state transitions are recorded to [DiagnosticLogStore] for
 * read-only observability on the diagnostic log page.
 */
@HiltViewModel
class VoiceRpcViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hybridAssistantRouter: HybridAssistantRouter,
    private val confirmationSpeaker: VoiceConfirmationSpeaker,
    private val diagnosticLogStore: DiagnosticLogStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        VoiceRpcUiState(
            hasRecordAudioPermission = checkRecordAudioPermission(),
        ),
    )
    val uiState: StateFlow<VoiceRpcUiState> = _uiState.asStateFlow()

    private var voiceJob: Job? = null
    private var confirmationJob: Job? = null

    init {
        viewModelScope.launch {
            confirmationSpeaker.isSpeaking.collect { speaking ->
                _uiState.update { it.copy(isSpeakingConfirmation = speaking) }
            }
        }
    }

    /**
     * Refreshes permission state (useful when returning from system App Info settings).
     */
    fun refreshPermissionState() {
        _uiState.update { it.copy(hasRecordAudioPermission = checkRecordAudioPermission()) }
    }

    /**
     * Handles the user tapping [VoiceRpcHomeCard] or toggling Voice RPC.
     *
     * - If currently listening or transcribing, cancels the active voice turn.
     * - If `RECORD_AUDIO` is already granted, enables Voice RPC and starts `executeVoiceCommand()`.
     * - Otherwise requests runtime permission.
     *
     * @param onRequestSystemPermission Invoked when the Compose permission launcher should open.
     */
    fun onVoiceRpcTriggered(onRequestSystemPermission: () -> Unit) {
        // Cancel active speech synthesis first so TTS and microphone never overlap
        confirmationSpeaker.stopSpeaking()

        diagnosticLogStore.record("Voice", "Voice RPC triggered by user")

        if (voiceJob?.isActive == true) {
            stopVoiceListening()
            return
        }

        if (checkRecordAudioPermission()) {
            startVoiceCommandInternal()
        } else {
            _uiState.update { it.copy(hasRecordAudioPermission = false) }
            onRequestSystemPermission()
        }
    }

    /**
     * Handles the result returned by `ActivityResultContracts.RequestPermission()`.
     *
     * @param isGranted True if the user granted `RECORD_AUDIO`.
     * @param shouldShowRationale True if Android indicates a rationale dialog should be shown
     * when permission is denied and not permanently blocked.
     */
    fun onPermissionResult(isGranted: Boolean, shouldShowRationale: Boolean) {
        _uiState.update {
            it.copy(
                hasRecordAudioPermission = isGranted,
                showPermissionRationaleDialog = !isGranted && shouldShowRationale,
            )
        }
        if (isGranted) {
            diagnosticLogStore.record("Voice", "RECORD_AUDIO permission granted")
            startVoiceCommandInternal()
        } else {
            diagnosticLogStore.record("Voice", "RECORD_AUDIO permission denied")
        }
    }

    fun dismissRationaleDialog() {
        _uiState.update { it.copy(showPermissionRationaleDialog = false) }
    }

    fun stopVoiceListening() {
        voiceJob?.cancel()
        voiceJob = null
        confirmationJob?.cancel()
        confirmationJob = null
        confirmationSpeaker.stopSpeaking()
        diagnosticLogStore.record("Voice", "Voice listening stopped by user")
        _uiState.update {
            it.copy(
                voiceRpcEnabled = false,
                isSpeakingConfirmation = false,
                turnState = null,
            )
        }
    }

    private fun startVoiceCommandInternal() {
        voiceJob?.cancel()
        confirmationJob?.cancel()
        confirmationSpeaker.stopSpeaking()

        _uiState.update {
            it.copy(
                voiceRpcEnabled = true,
                turnState = VoiceRpcTurnState.Listening,
            )
        }

        voiceJob = viewModelScope.launch {
            hybridAssistantRouter.executeVoiceCommand().collect { state ->
                val isTerminal = state is VoiceRpcTurnState.Completed ||
                    state is VoiceRpcTurnState.Failed

                _uiState.update { current ->
                    current.copy(
                        voiceRpcEnabled = !isTerminal,
                        turnState = state,
                    )
                }

                when (state) {
                    is VoiceRpcTurnState.Listening ->
                        diagnosticLogStore.record("Voice", "Listening for voice command")
                    is VoiceRpcTurnState.Transcribing ->
                        diagnosticLogStore.record("Voice", "Transcribing: ${state.partialText}")
                    is VoiceRpcTurnState.ExecutingTool ->
                        diagnosticLogStore.record("Voice", "Executing tool: ${state.toolName}")
                    is VoiceRpcTurnState.StreamingResponse ->
                        diagnosticLogStore.record("Voice", "Streaming response: ${state.partialReply}")
                    is VoiceRpcTurnState.Completed -> {
                        diagnosticLogStore.record(
                            "Voice",
                            "Command completed: ${state.transcript} -> ${state.reply}",
                        )
                        val spokenMessage = state.reply.trim().ifEmpty {
                            "Updated RPC from ${state.transcript}"
                        }
                        speakConfirmationNonOverlapping(spokenMessage)
                    }
                    is VoiceRpcTurnState.Failed -> {
                        diagnosticLogStore.record("Voice", "Command failed: ${state.reason}")
                    }
                    is VoiceRpcTurnState.DownloadingModel -> {
                        diagnosticLogStore.record(
                            "Voice",
                            "Downloading model: ${state.bytesDownloaded} bytes",
                        )
                    }
                }
            }
        }
    }

    private fun speakConfirmationNonOverlapping(message: String) {
        confirmationJob?.cancel()
        confirmationJob = viewModelScope.launch {
            confirmationSpeaker.speakAndAwaitCompletion(message)
        }
    }

    private fun checkRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    override fun onCleared() {
        voiceJob?.cancel()
        confirmationJob?.cancel()
        confirmationSpeaker.shutdown()
        super.onCleared()
    }
}
