/*
 *
 * ******************************************************************
 * *  *  * VoiceToRpcController.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.voice

import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import com.himyjan.kizzy.assistant.audio.WavAudioRecorder
import com.himyjan.kizzy.assistant.rpc.RpcCommandDispatcher
import com.himyjan.kizzy.assistant.rpc.RpcDispatchOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update

/** UI state for one push-to-talk voice-to-RPC turn. */
sealed interface VoiceRpcUiState {
    data object Idle : VoiceRpcUiState
    data object Recording : VoiceRpcUiState
    data class Processing(val partialResponse: String = "") : VoiceRpcUiState
    data class Completed(val modelText: String, val rpcSummary: String? = null) : VoiceRpcUiState
    data class Error(val message: String) : VoiceRpcUiState
}

/**
 * Coordinates push-to-talk recording, model inference, and typed RPC dispatch.
 *
 * `startPushToTalk()` begins 16 kHz mono WAV capture. `finishPushToTalkAndRunTurn()` stops
 * capture, short-circuits empty clips (`size <= 44`), streams the WAV + prompt through
 * [KizzyAssistantBridge.streamTurnAudio], accumulates the model text, and dispatches the
 * completed output through [RpcCommandDispatcher] only on clean completion.
 *
 * Cancellation mid-stream rethrows [CancellationException] (preserving structured concurrency)
 * and resets the UI to [VoiceRpcUiState.Idle] so no half-baked RPC payload is applied.
 */
class VoiceToRpcController(
    private val bridge: KizzyAssistantBridge,
    private val dispatcher: RpcCommandDispatcher,
    private val recorder: WavAudioRecorder = WavAudioRecorder(sampleRateHz = 16_000),
) {
    private val _uiState = MutableStateFlow<VoiceRpcUiState>(VoiceRpcUiState.Idle)
    /** Emits the current voice-turn UI state. */
    val uiState: StateFlow<VoiceRpcUiState> = _uiState.asStateFlow()

    /** Starts audio capture; transitions UI to [VoiceRpcUiState.Recording] on success. */
    fun startPushToTalk(): Result<Unit> {
        val result = recorder.startRecording()
        _uiState.value = if (result.isSuccess) {
            VoiceRpcUiState.Recording
        } else {
            VoiceRpcUiState.Error(result.exceptionOrNull()?.message ?: "Failed to start audio recording")
        }
        return result
    }

    /** Cancels recording and returns the UI to idle. */
    fun cancelPushToTalk() {
        recorder.cancelRecording()
        _uiState.value = VoiceRpcUiState.Idle
    }

    /**
     * Stops capture, runs one model turn with the WAV bytes, and dispatches the resulting
     * command. Empty captures and stream errors short-circuit without touching RPC state.
     */
    suspend fun finishPushToTalkAndRunTurn(rpcSystemPrompt: String = DEFAULT_RPC_PROMPT) {
        val wavBytes = recorder.stopRecording()

        // 44 bytes = header only (zero PCM samples captured).
        if (wavBytes.size <= 44) {
            _uiState.value = VoiceRpcUiState.Error("No voice audio captured.")
            return
        }

        _uiState.value = VoiceRpcUiState.Processing(partialResponse = "")
        val responseBuilder = StringBuilder()

        try {
            bridge.streamTurnAudio(audioBytes = wavBytes, prompt = rpcSystemPrompt)
                .catch { throwable ->
                    if (throwable is CancellationException) throw throwable
                    _uiState.value = VoiceRpcUiState.Error(throwable.message ?: "Voice inference failed")
                }
                .onCompletion { cause ->
                    if (cause == null && _uiState.value is VoiceRpcUiState.Processing) {
                        val fullText = responseBuilder.toString().trim()
                        val summary = when (val outcome = dispatcher.dispatchRawOutput(fullText)) {
                            is RpcDispatchOutcome.Applied -> "RPC updated: ${outcome.command::class.simpleName}"
                            is RpcDispatchOutcome.ValidationFailed -> outcome.reason
                            is RpcDispatchOutcome.BridgeFailed -> outcome.message
                        }
                        _uiState.value = VoiceRpcUiState.Completed(modelText = fullText, rpcSummary = summary)
                    }
                }
                .collect { chunk ->
                    responseBuilder.append(chunk)
                    _uiState.update { current ->
                        if (current is VoiceRpcUiState.Processing) {
                            current.copy(partialResponse = responseBuilder.toString())
                        } else current
                    }
                }
        } catch (cancelled: CancellationException) {
            _uiState.value = VoiceRpcUiState.Idle
            throw cancelled
        }
    }

    companion object {
        /** System instruction that asks the model to emit one bounded RpcCommand JSON object. */
        const val DEFAULT_RPC_PROMPT =
            "You are Kizzy's on-device voice assistant for Discord Rich Presence. " +
                "Reply briefly and include exactly one JSON object matching the RpcCommand schema: " +
                "{\"type\":\"set_activity|update_fields|set_timer_mode|clear_activity|set_paused\", ...}. " +
                "If no presence change is requested, answer concisely without an RPC action."
    }
}
