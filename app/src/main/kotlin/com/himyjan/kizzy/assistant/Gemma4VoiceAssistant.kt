/*
 *
 * ******************************************************************
 * *  *  * Gemma4VoiceAssistant.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.tool
import com.himyjan.kizzy.data.rpc.KizzyRpcController
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Manages Gemma 4 E2B via LiteRT-LM with single-thread affinity and safe teardown.
 *
 * Best practices enforced here:
 * 1. Run initialize(), sendMessageAsync(), and close() on a dedicated single-thread dispatcher.
 * 2. Load the .litertlm model from a writable filesystem path outside APK assets/.
 * 3. Pass cacheDir so compiled GPU/runtime caches persist across restarts.
 * 4. Close Conversation before closing Engine, and guard against double-close.
 *
 * @param cacheDirPath path to the app's cache directory for LiteRT-LM compiled caches
 * @param rpcController the [`KizzyRpcController`] backing the [`KizzyAssistantTools`] ToolSet
 */
class Gemma4VoiceAssistant(
    private val cacheDirPath: String,
    private val rpcController: KizzyRpcController,
) {
    // Dedicated single-thread dispatcher for native LiteRT-LM Engine / Conversation calls.
    private val modelDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var isClosed = false

    suspend fun initialize(modelFile: File) = withContext(modelDispatcher) {
        if (isClosed || engine != null) return@withContext

        // Speculative decoding is intentionally disabled: the legacy global flag is deprecated
        // in litertlm-android 0.19.1 and the replacement SpeculativeDecodingConfig requires
        // model-specific validation. Enable it per-model after on-device QA if beneficial.

        // Engine.initialize() can take several seconds to load model weights, so always call off the main thread.
        val engineConfig = EngineConfig(
            modelPath = modelFile.absolutePath,
            backend = Backend.GPU(), // Requires OpenCL/VNDK <uses-native-library> tags in AndroidManifest.xml.
            cacheDir = cacheDirPath, // Reuses compiled caches to speed up subsequent startups.
        )

        val initializedEngine = Engine(engineConfig).apply {
            initialize()
        }
        engine = initializedEngine

        // Keep thinking disabled or tightly budgeted for low-latency voice command routing.
        val conversationConfig = ConversationConfig(
            systemInstruction = Contents.of(
                """
                You are the voice controller and app assistant for Kizzy Enhanced.
                - Always call the appropriate tool before claiming an RPC state or setting changed.
                - Keep responses concise and clear for spoken or on-screen confirmation.
                - If a tool reports missing info or an error, state it plainly without guessing.
                """.trimIndent(),
            ),
            tools = listOf(tool(KizzyAssistantTools(rpcController))),
            samplerConfig = SamplerConfig(
                topK = 20,
                topP = 0.9,
                temperature = 0.2,
            ),
            thinkingConfig = ThinkingConfig(
                enableThinking = false,
                thinkingTokenBudget = 0,
            ),
            automaticToolCalling = true, // Lets LiteRT-LM execute @Tool methods and feed results back automatically.
        )

        conversation = initializedEngine.createConversation(conversationConfig)
    }

    /**
     * Sends voice audio bytes alongside a text instruction and streams response chunks.
     * Ensure audioBytes is properly encoded (e.g., WAV/PCM audio supported by the model build).
     */
    fun sendVoiceCommand(
        audioBytes: ByteArray,
        instruction: String = "Execute the user's voice command or answer their app question.",
    ): Flow<String> = flow {
        val activeConversation = checkNotNull(conversation) {
            "Conversation is not initialized. Call initialize(modelFile) first."
        }
        val messageContents = Contents.of(
            Content.AudioBytes(audioBytes),
            Content.Text(instruction),
        )
        activeConversation.sendMessageStream(messageContents).collect { chunk ->
            emit(chunk.toString())
        }
    }.flowOn(modelDispatcher)

    /**
     * Sends a text-only prompt for App Q&A or auto-setup and streams response chunks.
     */
    fun sendTextPrompt(prompt: String): Flow<String> = flow {
        val activeConversation = checkNotNull(conversation) {
            "Conversation is not initialized. Call initialize(modelFile) first."
        }
        activeConversation.sendMessageStream(prompt).collect { chunk ->
            emit(chunk.toString())
        }
    }.flowOn(modelDispatcher)

    /**
     * Releases native resources in strict order: Conversation first, then Engine, then dispatcher.
     */
    suspend fun close() = withContext(modelDispatcher) {
        if (isClosed) return@withContext
        isClosed = true

        try {
            conversation?.close()
        } finally {
            conversation = null
            try {
                engine?.close()
            } finally {
                engine = null
            }
        }
        modelDispatcher.close()
    }
}
