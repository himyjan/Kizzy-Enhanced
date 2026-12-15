/*
 *
 * ******************************************************************
 * *  *  * KizzyAssistantBridge.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import kotlinx.coroutines.flow.Flow
import kotlin.Result

/**
 * Narrow boundary between the UI/ViewModel layer and the LiteRT-LM Engine/Conversation state
 * owned by [`LiteRtEngineManager`] / [`GemmaHostService`].
 *
 * Implementations serialize all Engine teardown / re-initialization behind a mutex so that
 * model switching never closes an Engine underneath an active conversation, and close
 * Conversation before Engine on teardown.
 */
interface KizzyAssistantBridge {

    /**
     * Switches the active LiteRT-LM Engine to [modelPath]. Closes any active Conversation and
     * the previous Engine first, then initializes the new Engine off the main thread.
     *
     * Returns `Result.success(Unit)` when the new model is loaded, or `Result.failure` if the
     * file is missing/empty or `Engine.initialize()` throws.
     */
    suspend fun switchActiveModel(
        modelId: String,
        modelPath: String,
        backend: Backend = Backend.GPU(),
    ): Result<Unit>

    /**
     * Streams a single audio + text turn through a fresh per-turn [`Conversation`], closing
     * it in `finally` when streaming completes or fails. Ideal for voice-to-RPC commands so
     * history doesn't drift across turns.
     */
    fun streamTurnAudio(
        audioBytes: ByteArray,
        prompt: String,
        conversationConfig: ConversationConfig = ConversationConfig(),
    ): Flow<String>

    /**
     * Applies recommended Kizzy RPC defaults (app detection, cover art, activity type).
     * Delegates to [`KizzyRpcController`]-backed auto-setup logic.
     */
    suspend fun applyAutoSetup(
        useAppsRpc: Boolean,
        showCoverArt: Boolean,
        activityType: String,
    ): String

    /** Releases all Engine and Conversation native resources. Called on service teardown. */
    suspend fun releaseAll()
}
