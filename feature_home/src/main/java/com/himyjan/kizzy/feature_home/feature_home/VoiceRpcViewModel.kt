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
 *
 * All fields are read-only from the UI perspective. State transitions are driven
 * exclusively by [VoiceRpcViewModel] methods to guarantee a single source of truth
 * for voice RPC lifecycle, permission state, and confirmation playback.
 *
 * @property voiceRpcEnabled Whether voice RPC is currently active (listening, processing,
 *   or speaking a confirmation).
 * @property isSpeakingConfirmation Whether [VoiceConfirmationSpeaker] is currently talking.
 *   The microphone never opens while this is `true` (non-overlapping TTS + mic).
 * @property hasRecordAudioPermission Whether `RECORD_AUDIO` runtime permission is granted.
 * @property showPermissionRationaleDialog Whether the permission rationale dialog is visible.
 * @property turnState Current [VoiceRpcTurnState] emitted by the voice pipeline, or null when idle.
 * @property continuousMode Whether continuous hands-free mode is active. When `true`, the
 *   microphone re-arms automatically after each completed turn without user interaction.
 */
data class VoiceRpcUiState(
    val voiceRpcEnabled: Boolean = false,
    val isSpeakingConfirmation: Boolean = false,
    val hasRecordAudioPermission: Boolean = false,
    val showPermissionRationaleDialog: Boolean = false,
    val turnState: VoiceRpcTurnState? = null,
    val continuousMode: Boolean = false,
)

/**
 * Coordinates runtime `RECORD_AUDIO` permission state, voice RPC execution via
 * [HybridAssistantRouter.executeVoiceCommand], and non-overlapping spoken confirmations via
 * [VoiceConfirmationSpeaker].
 *
 * Hands-free design principles:
 * - **Non-overlapping TTS + mic**: [confirmationSpeaker.stopSpeaking()] is always called before
 *   opening the microphone, so the mic never hears Kizzy-Enhanced's own spoken reply.
 * - **Auto re-listen**: When [continuousMode] is enabled, the microphone re-arms automatically
 *   after each completed turn, enabling true hands-free multi-command operation.
 * - **Foreground-only execution**: Voice turns run only while the app is foregrounded. On
 *   [Lifecycle.Event.ON_STOP], [stopVoiceListening] is invoked to release the microphone.
 * - **Read-only observability**: All state transitions are logged to [DiagnosticLogStore] for
 *   diagnostics on the diagnostic log page. No state mutation is possible from that page.
 * - **Permission safety**: `RECORD_AUDIO` is checked before every turn. If denied, the user is
 *   routed to system settings via the rationale dialog.
 *
 * @property context Android [Context] for permission checks and TTS initialization.
 * @property hybridAssistantRouter Routes commands through ML Kit GenAI (Gemini Nano) with
 *   LiteRT-LM fallback.
 * @property confirmationSpeaker Non-overlapping [TextToSpeech] coordinator.
 * @property diagnosticLogStore Bounded diagnostic log store for voice/AI/RPC events.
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
    /** Emits the current [VoiceRpcUiState] snapshot. */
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
     * Toggles continuous hands-free mode on or off.
     *
     * When enabled, the microphone re-arms automatically after each completed voice turn
     * without requiring user interaction. When disabled, each turn requires an explicit tap.
     *
     * @param enabled Whether continuous mode should be active.
     */
    fun setContinuousMode(enabled: Boolean) {
        diagnosticLogStore.record(
            "Voice",
            "Continuous mode ${if (enabled) "enabled" else "disabled"}",
        )
        _uiState.update { it.copy(continuousMode = enabled) }
        if (enabled && checkRecordAudioPermission() && voiceJob?.isActive != true) {
            startVoiceCommandInternal()
        }
    }

    /**
     * Handles the user tapping [VoiceRpcHomeCard] or toggling Voice RPC.
     *
     * Behavior:
     * 1. Cancels active speech synthesis so TTS and microphone never overlap.
     * 2. If a voice turn is active, stops it and returns to idle.
     * 3. If `RECORD_AUDIO` is granted, starts a new voice command turn.
     * 4. Otherwise, requests runtime permission via [onRequestSystemPermission].
     *
     * @param onRequestSystemPermission Invoked when the Compose permission launcher should open.
     */
    fun onVoiceRpcTriggered(onRequestSystemPermission: () -> Unit) {
        // Cancel active speech synthesis first so TTS and microphone never overlap.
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
            _uiState.update { it.copy(voiceRpcEnabled = false) }
        }
    }

    fun dismissRationaleDialog() {
        _uiState.update { it.copy(showPermissionRationaleDialog = false) }
    }

    /**
     * Stops the active voice turn, cancels TTS, and returns the UI to idle.
     *
     * Called when:
     * - The user taps the card while a turn is in progress.
     * - The screen is paused ([Lifecycle.Event.ON_STOP]).
     * - [VoiceRpcViewModel] is cleared ([ViewModel.onCleared]).
     */
    fun stopVoiceListening() {
        val wasActive = voiceJob?.isActive == true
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
        if (wasActive) {
            speakConfirmationNonOverlapping("Voice listening cancelled", autoRelisten = false)
        }
    }

    /**
     * Starts a single voice command turn.
     *
     * Cancels any in-flight voice job and confirmation job, stops TTS, then launches
     * [HybridAssistantRouter.executeVoiceCommand] inside a coroutine. Each emitted
     * [VoiceRpcTurnState] is applied to [uiState] and logged to [DiagnosticLogStore].
     *
     * Terminal states ([VoiceRpcTurnState.Completed] and [VoiceRpcTurnState.Failed]) trigger
     * spoken confirmation via [speakConfirmationNonOverlapping]. When [continuousMode] is
     * enabled and TTS completes, the microphone re-arms automatically for the next turn.
     */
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
                        voiceRpcEnabled = !isTerminal || current.continuousMode,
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
                        speakConfirmationNonOverlapping(spokenMessage, autoRelisten = true)
                    }
                    is VoiceRpcTurnState.Failed -> {
                        diagnosticLogStore.record("Voice", "Command failed: ${state.reason}")
                        // Speak failure reason so the user knows what happened without looking.
                        speakConfirmationNonOverlapping(
                            "Voice command failed: ${state.reason}",
                            autoRelisten = true,
                        )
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

    /**
     * Speaks [message] via [VoiceConfirmationSpeaker] without overlapping any active TTS.
     *
     * After TTS completes, if [autoRelisten] is `true` and [continuousMode] is enabled,
     * the microphone re-arms automatically for the next voice turn.
     *
     * @param message Confirmation or failure message to speak aloud.
     * @param autoRelisten Whether to start listening again after TTS finishes (continuous mode only).
     */
    private fun speakConfirmationNonOverlapping(message: String, autoRelisten: Boolean = false) {
        confirmationJob?.cancel()
        confirmationJob = viewModelScope.launch {
            confirmationSpeaker.speakAndAwaitCompletion(message)
            if (autoRelisten && _uiState.value.continuousMode) {
                // Small delay to ensure TTS audio has fully stopped before opening the mic.
                // This prevents the microphone from picking up Kizzy-Enhanced's own voice.
                kotlinx.coroutines.delay(300L)
                if (_uiState.value.continuousMode && voiceJob?.isActive != true) {
                    diagnosticLogStore.record("Voice", "Auto re-listening for next command")
                    startVoiceCommandInternal()
                }
            }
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
