/*
 *
 * ******************************************************************
 * *  *  * HybridAssistantRouter.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant

import android.util.Log
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.mlkit.genai.agent.AgentEvent
import com.himyjan.kizzy.assistant.service.LiteRtEngineManager
import com.himyjan.kizzy.data.ai.MlKitGenAiEngineManager
import com.himyjan.kizzy.data.ai.MlKitSpeechEvent
import com.himyjan.kizzy.data.ai.MlKitSpeechTranscriber
import com.himyjan.kizzy.domain.rpc.GenAiFallbackException
import com.himyjan.kizzy.domain.rpc.HybridAssistantRouter
import com.himyjan.kizzy.domain.rpc.VoiceRpcTurnState
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Default [HybridAssistantRouter] implementation routing voice and text RPC prompts through
 * ML Kit GenAI first and falling back to [LiteRtEngineManager] when unavailable or quota-limited.
 *
 * @property speechTranscriber On-device speech recognizer flow provider.
 * @property mlKitManager Manager for ML Kit GenAI Gemini Nano + AppFunctions agent turns.
 * @property liteRtManager Fallback LiteRT-LM engine manager for offline/non-AICore devices.
 */
@Singleton
class HybridAssistantRouterImpl @Inject constructor(
    private val speechTranscriber: MlKitSpeechTranscriber,
    private val mlKitManager: MlKitGenAiEngineManager,
    private val liteRtManager: LiteRtEngineManager,
) : HybridAssistantRouter {

    companion object {
        private const val TAG = "HybridAssistantRouter"
    }

    // Overridden interface methods must omit default argument values in Kotlin.
    override fun executeVoiceCommand(languageTag: String): Flow<VoiceRpcTurnState> = flow {
        val speechModelReady = try {
            speechTranscriber.ensureSpeechModelReady { bytes ->
                Log.d(TAG, "Speech model download progress: $bytes bytes")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Speech model readiness check failed", e)
            false
        }

        if (!speechModelReady) {
            emit(VoiceRpcTurnState.Failed("On-device speech recognition unavailable"))
            return@flow
        }

        emit(VoiceRpcTurnState.Listening)

        var latestPartial = ""
        var finalTranscript: String? = null
        var speechError: String? = null

        speechTranscriber.transcribeFromMic().collect { event ->
            when (event) {
                is MlKitSpeechEvent.Downloading -> {
                    emit(VoiceRpcTurnState.DownloadingModel(event.bytesDownloaded))
                }
                is MlKitSpeechEvent.Partial -> {
                    latestPartial = event.text
                    emit(VoiceRpcTurnState.Transcribing(event.text))
                }
                is MlKitSpeechEvent.Final -> {
                    finalTranscript = event.text
                    emit(VoiceRpcTurnState.Transcribing(event.text))
                }
                is MlKitSpeechEvent.Failed -> {
                    speechError = event.reason
                }
            }
        }

        if (speechError != null) {
            emit(VoiceRpcTurnState.Failed(speechError!!))
            return@flow
        }

        val command = (finalTranscript ?: latestPartial).trim()
        if (command.isEmpty()) {
            emit(VoiceRpcTurnState.Failed("Heard empty voice command"))
            return@flow
        }

        var streamedReply = ""
        val toolEvents = Channel<String>(capacity = Channel.UNLIMITED)
        // Bridge non-suspend tool callbacks into FlowCollector.emit inside the flow coroutine.
        val result = coroutineScope {
            val promptJob = async {
                try {
                    executeTextPrompt(
                        prompt = command,
                        onPartialText = { partial -> streamedReply = partial },
                        onToolExecuting = { toolName -> toolEvents.trySend(toolName) },
                    )
                } finally {
                    toolEvents.close()
                }
            }
            for (toolName in toolEvents) {
                emit(VoiceRpcTurnState.ExecutingTool(toolName))
            }
            promptJob.await()
        }

        if (streamedReply.isNotBlank()) {
            emit(VoiceRpcTurnState.StreamingResponse(streamedReply))
        }

        result.fold(
            onSuccess = { reply ->
                val resolvedReply = reply.ifBlank { streamedReply }
                emit(VoiceRpcTurnState.Completed(transcript = command, reply = resolvedReply))
            },
            onFailure = { throwable ->
                emit(
                    VoiceRpcTurnState.Failed(
                        throwable.message ?: "Failed to execute RPC voice command",
                    ),
                )
            },
        )
    }

    override suspend fun executeTextPrompt(
        prompt: String,
        onPartialText: (String) -> Unit,
        onToolExecuting: (String) -> Unit,
    ): kotlin.Result<String> {
        if (mlKitManager.ensureModelAvailable()) {
            try {
                val reply = StringBuilder()
                mlKitManager.runCommand(prompt).collect { event ->
                    when (event) {
                        is AgentEvent.FunctionCall -> onToolExecuting(event.name)
                        is AgentEvent.TextMessage -> {
                            reply.append(event.text)
                            if (event.isPartial) onPartialText(reply.toString())
                        }
                        is AgentEvent.FunctionResponse -> Unit
                        else -> Unit
                    }
                }
                return kotlin.Result.success(reply.toString().trim())
            } catch (fallbackException: GenAiFallbackException) {
                Log.w(
                    TAG,
                    "ML Kit GenAI failed (${fallbackException.cause}); falling back to LiteRT-LM.",
                    fallbackException,
                )
                return runLiteRtFallback(prompt, onPartialText)
            } catch (throwable: Throwable) {
                return kotlin.Result.failure(throwable)
            }
        }

        Log.d(TAG, "ML Kit GenAI not ready; routing directly to LiteRT-LM.")
        return runLiteRtFallback(prompt, onPartialText)
    }

    // LiteRtEngineManager exposes streamTurnAudio rather than a text-only runTextPrompt helper.
    private suspend fun runLiteRtFallback(
        prompt: String,
        onPartialText: (String) -> Unit,
    ): kotlin.Result<String> = runCatching {
        val buffer = StringBuilder()
        liteRtManager.streamTurnAudio(
            audioBytes = ByteArray(0),
            prompt = prompt,
            conversationConfig = ConversationConfig(),
        ).collect { chunk ->
            buffer.append(chunk)
            onPartialText(buffer.toString())
        }
        buffer.toString().trim()
    }

    override suspend fun releaseAll() {
        mlKitManager.releaseAll()
        liteRtManager.releaseAll()
        speechTranscriber.close()
    }
}
