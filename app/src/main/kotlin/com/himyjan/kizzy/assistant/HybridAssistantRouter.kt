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
import com.google.ai.edge.litertlm.Backend
import com.google.mlkit.genai.agent.AgentEvent
import com.himyjan.kizzy.assistant.download.WebFetchTool
import com.himyjan.kizzy.assistant.model.ModelCatalogRepository
import com.himyjan.kizzy.assistant.service.LiteRtEngineManager
import com.himyjan.kizzy.data.ai.MlKitGenAiEngineManager
import com.himyjan.kizzy.data.ai.MlKitSpeechEvent
import com.himyjan.kizzy.data.ai.MlKitSpeechTranscriber
import com.himyjan.kizzy.domain.rpc.DiagnosticLogStore
import com.himyjan.kizzy.domain.rpc.GenAiFallbackException
import com.himyjan.kizzy.domain.rpc.HybridAssistantRouter
import com.himyjan.kizzy.domain.rpc.VoiceRpcTurnState
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Default [HybridAssistantRouter] implementation routing voice and text RPC prompts through
 * ML Kit GenAI first and falling back to [LiteRtEngineManager] when unavailable or quota-limited.
 *
 * @property speechTranscriber On-device speech recognizer flow provider.
 * @property mlKitManager Manager for ML Kit GenAI Gemini Nano + AppFunctions agent turns.
 * @property liteRtManager Fallback LiteRT-LM engine manager for offline/non-AICore devices.
 * @property modelCatalogRepository Repository for model specs and active model ID.
 * @property diagnosticLogStore Bounded diagnostic log store for backend selection events.
 */
@Singleton
class HybridAssistantRouterImpl @Inject constructor(
    private val speechTranscriber: MlKitSpeechTranscriber,
    private val mlKitManager: MlKitGenAiEngineManager,
    private val liteRtManager: LiteRtEngineManager,
    private val modelCatalogRepository: ModelCatalogRepository,
    private val diagnosticLogStore: DiagnosticLogStore,
    private val webFetchTool: WebFetchTool,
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
            diagnosticLogStore.record("Voice", "Speech model readiness check failed: ${e.message}")
            false
        }

        if (!speechModelReady) {
            diagnosticLogStore.record("Voice", "On-device speech recognition unavailable")
            emit(VoiceRpcTurnState.Failed("On-device speech recognition unavailable"))
            return@flow
        }

        diagnosticLogStore.record("Voice", "On-device speech recognition ready")
        emit(VoiceRpcTurnState.Listening)

        var latestPartial = ""
        var finalTranscript: String? = null
        var speechError: String? = null

        speechTranscriber.transcribeFromMic().collect { event ->
            when (event) {
                is MlKitSpeechEvent.Downloading -> {
                    emit(VoiceRpcTurnState.DownloadingModel(event.bytesDownloaded))
                    diagnosticLogStore.record("Voice", "Speech model downloading: ${event.bytesDownloaded} bytes")
                }
                is MlKitSpeechEvent.Partial -> {
                    latestPartial = event.text
                    emit(VoiceRpcTurnState.Transcribing(event.text))
                }
                is MlKitSpeechEvent.Final -> {
                    finalTranscript = event.text
                    emit(VoiceRpcTurnState.Transcribing(event.text))
                    diagnosticLogStore.record("Voice", "Final transcript: ${event.text}")
                }
                is MlKitSpeechEvent.Failed -> {
                    speechError = event.reason
                    diagnosticLogStore.record("Voice", "Speech recognition failed: ${event.reason}")
                }
            }
        }

        if (speechError != null) {
            emit(VoiceRpcTurnState.Failed(speechError))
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
            diagnosticLogStore.record("MLKit", "Gemini Nano available, executing via AgentRunner")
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
                    }
                }
                diagnosticLogStore.record("MLKit", "AgentRunner completed: ${reply.toString().trim()}")
                return kotlin.Result.success(reply.toString().trim())
            } catch (fallbackException: GenAiFallbackException) {
                diagnosticLogStore.record(
                    "MLKit",
                    "Gemini Nano failed (${fallbackException.cause}), falling back to LiteRT-LM",
                )
                Log.w(
                    TAG,
                    "ML Kit GenAI failed (${fallbackException.cause}); falling back to LiteRT-LM.",
                    fallbackException,
                )
                return runLiteRtFallback(prompt, onPartialText)
            } catch (throwable: Throwable) {
                diagnosticLogStore.record("MLKit", "Gemini Nano error: ${throwable.message}")
                return kotlin.Result.failure(throwable)
            }
        }

        diagnosticLogStore.record("LiteRT", "ML Kit GenAI not available; routing to LiteRT-LM")
        Log.d(TAG, "ML Kit GenAI not ready; routing directly to LiteRT-LM.")
        return runLiteRtFallback(prompt, onPartialText)
    }

    override suspend fun releaseAll() {
        // Clean up active assistant managers if needed
    }


    // LiteRtEngineManager exposes streamTurnAudio rather than a text-only runTextPrompt helper.
    // LiteRT-LM doesn't have built-in tool calling, so we implement a manual tool-calling loop:
    // send prompt -> parse for tool calls -> execute tool -> feed result back -> repeat.
    private suspend fun runLiteRtFallback(
        prompt: String,
        onPartialText: (String) -> Unit,
    ): kotlin.Result<String> = runCatching {
        // Ensure the LiteRT-LM engine is initialized with the active Gemma model before
        // streaming a turn. Without this, streamTurnAudio() throws
        // "No active LiteRT-LM Engine initialized" because currentEngine is null.
        val activeModelId = modelCatalogRepository.activeModelId.value
        val spec = modelCatalogRepository.getAvailableSpecs().firstOrNull { it.id == activeModelId }
            ?: modelCatalogRepository.getAvailableSpecs().firstOrNull()
        if (spec == null) {
            throw IllegalStateException(
                "No Gemma model available in catalog. Download a model first via the Model Manager.",
            )
        }
        val modelFile = modelCatalogRepository.modelFileFor(spec)
        if (!modelFile.exists() || modelFile.length() <= 0L) {
            throw IllegalStateException(
                "Model file not found: ${modelFile.absolutePath}. Download ${spec.displayName} first.",
            )
        }
        val initResult = liteRtManager.switchActiveModel(
            modelId = spec.id,
            modelPath = modelFile.absolutePath,
            backend = Backend.CPU(4),
        )
        if (initResult.isFailure) {
            throw initResult.exceptionOrNull() ?: IllegalStateException(
                "Failed to initialize LiteRT-LM engine with ${spec.displayName}",
            )
        }

        // System prompt instructing Gemma 4 E2B on available tools
        val systemPrompt = """
        You are Kizzy's on-device AI assistant. You have access to the following tools:
        
        1. fetch_web_page(url: String): Fetches a web page and returns extracted text.
           Use this when the user asks about current information, news, weather, or anything
           that requires live data from the internet. Returns truncated text (~2000 chars).
        
        Instructions:
        - Use tools ONLY when the user asks for current/live information or facts you don't know.
        - For general conversation, answer directly without tools.
        - When you need to call a tool, output ONLY: {"tool": "fetch_web_page", "args": {"url": "..."}}
        - After receiving tool results, continue the conversation with the new information.
        - Do NOT call tools for general knowledge questions you can answer directly.
        - Keep responses concise and helpful.
        """
        
        val fullPrompt = "$systemPrompt\n\nUser: $prompt\n\nAssistant:"
        
        var currentPrompt = fullPrompt
        var finalResponse = ""
        var iteration = 0
        val maxIterations = 5 // Prevent infinite loops
        
        while (iteration < maxIterations) {
            iteration++
            val buffer = StringBuilder()
            
            liteRtManager.streamTurnAudio(
                audioBytes = ByteArray(0),
                prompt = currentPrompt,
                conversationConfig = ConversationConfig(),
            ).collect { chunk ->
                buffer.append(chunk)
                onPartialText(buffer.toString())
            }
            
            val response = buffer.toString().trim()
            
            // Check if the response contains a tool call
            val toolCall = extractToolCall(response)
            if (toolCall == null) {
                // No tool call - this is the final response
                finalResponse = response
                break
            }
            
            // Execute the tool
            val toolResult = when (toolCall.name) {
                "fetch_web_page" -> {
                    val url = toolCall.args["url"] ?: "No URL provided"
                    webFetchTool.fetchWebPage(url)
                }
                else -> "Error: Unknown tool: ${toolCall.name}"
            }
            
            // Feed the result back to Gemma 4 E2B
            currentPrompt = "$fullPrompt\n\nTool result for ${toolCall.name}:\n$toolResult\n\nContinue your response based on the tool result above."
        }
        
        if (iteration >= maxIterations) {
            finalResponse = "I reached the maximum number of tool calls. Here's what I found so far:\n$finalResponse"
        }
        
        finalResponse
    }

    /**
     * Parses a tool call from Gemma 4 E2B's response text.
     * Expected format: {"tool": "fetch_web_page", "args": {"url": "..."}}
     */
    private fun extractToolCall(response: String): ToolCall? {
        // Strip markdown code fences (```json ... ```) that Gemma 4 E2B often wraps
        val cleaned = response
            .replace(Regex("```(?:json)?\\s*"), "")
            .replace(Regex("```\\s*$"), "")
            .trim()
        val jsonMatch = Regex("\\{\\s*\"tool\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"args\"\\s*:\\s*\\{([^}]*)\\}\\s*\\}").find(cleaned)
        val toolName = jsonMatch?.groups?.get(1) ?: return null
        val argsJson = jsonMatch?.groups?.get(2) ?: return null
        
        val args = mutableMapOf<String, String>()
        val argsJsonText = argsJson.value
        for (pair in argsJsonText.split(",")) {
            val kv = pair.trim().split(":", limit = 2)
            if (kv.size == 2) {
                val key = kv[0].trim().trim('"')
                val value = kv[1].trim().trim('"').trim('"')
                args[key] = value
            }
        }
        return ToolCall(toolName.value, args)
    }

    /**
     * Represents a tool call parsed from Gemma 4 E2B's response.
     */
    private data class ToolCall(
        val name: String,
        val args: Map<String, String>,
    )
}

