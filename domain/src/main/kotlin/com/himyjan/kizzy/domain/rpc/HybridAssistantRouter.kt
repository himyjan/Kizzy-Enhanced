/*
 *
 * ******************************************************************
 * *  *  * HybridAssistantRouter.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.rpc

import kotlinx.coroutines.flow.Flow
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * UI-facing state emissions for a single voice-to-RPC turn across ML Kit GenAI
 * (`genai-speech-recognition` + `genai-agent` + `genai-prompt`) and LiteRT-LM.
 */
sealed interface VoiceRpcTurnState {
    data object Listening : VoiceRpcTurnState
    data class DownloadingModel(val bytesDownloaded: Long) : VoiceRpcTurnState
    data class Transcribing(val partialText: String) : VoiceRpcTurnState
    data class ExecutingTool(val toolName: String) : VoiceRpcTurnState
    data class StreamingResponse(val partialReply: String) : VoiceRpcTurnState
    data class Completed(val transcript: String, val reply: String) : VoiceRpcTurnState
    data class Failed(val reason: String) : VoiceRpcTurnState
}

/**
 * Selects the optimal local inference backend at runtime:
 *
 * 1. ML Kit GenAI (Gemini Nano via AICore) when available on supported flagships
 *    (Pixel 10/11, Galaxy S25/S26, Z Fold8/Z Flip8) and the app is foregrounded.
 * 2. LiteRT-LM (`gemma-4-E2B-it.litertlm`) as the universal offline fallback
 *    for non-AICore hardware (e.g., Galaxy Tab S9 FE) or GitHub builds without Play Services.
 */
@Singleton
interface HybridAssistantRouter {

    /**
     * Runs a hands-free voice-to-RPC command turn and streams [VoiceRpcTurnState] updates.
     *
     * @param languageTag BCP-47 locale tag for speech recognition; defaults to current locale.
     */
    fun executeVoiceCommand(
        languageTag: String = java.util.Locale.getDefault().toLanguageTag(),
    ): Flow<VoiceRpcTurnState>

    /**
     * Executes a text or transcribed voice prompt via ML Kit GenAI when ready,
     * falling back immediately to LiteRT-LM on [GenAiFallbackException]
     * or when ML Kit GenAI is unavailable.
     *
     * @param prompt Normalized command text.
     * @param onPartialText Callback receiving incremental response text.
     * @param onToolExecuting Callback receiving invoked AppFunction tool names.
     * @return `Result.success(reply)` on success, `Result.failure(throwable)` on error.
     */
    suspend fun executeTextPrompt(
        prompt: String,
        onPartialText: (String) -> Unit,
        onToolExecuting: (String) -> Unit,
    ): kotlin.Result<String>

    /**
     * Releases all backend resources. Called when the assistant feature is disabled.
     */
    suspend fun releaseAll()
}

/**
 * Thrown when ML Kit GenAI fails so callers such as [HybridAssistantRouter]
 * can immediately fall back to LiteRT-LM.
 */
class GenAiFallbackException(
    message: String,
    cause: Throwable,
) : RuntimeException(message, cause)
