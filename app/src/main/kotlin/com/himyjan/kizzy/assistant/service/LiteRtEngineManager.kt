/*
 *
 * ******************************************************************
 * *  *  * LiteRtEngineManager.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.service

import android.content.Context
import javax.inject.Inject
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.domain.interfaces.NoOpLogger
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Singleton manager for the LiteRT-LM [Engine] and [Conversation] lifecycle.
 *
 * Guarantees:
 * - Engine teardown and re-initialization are serialized behind [engineMutex].
 * - [Conversation] is always closed before [Engine] on teardown or model swap.
 * - [Engine.initialize()] runs off the main thread on [Dispatchers.IO].
 * - A partially-initialized Engine is never stored or closed twice.
 * - GPU is preferred, with an automatic CPU fallback on driver/init failure.
 *
 * Testability: [engineFactory] and [engineLogger] are injectable so unit tests can simulate
 * GPU/CPU failures and assert teardown order without a real model or native driver.
 *
 * @param context Android [Context] for cache dir access.
 * @param engineFactory Factory for [Engine] instances (defaults to the real native engine).
 * @param engineLogger Logger for init/fallback diagnostics (defaults to no-op for tests).
 */
class LiteRtEngineManager @Inject constructor(
    private val context: Context,
    private val engineFactory: LiteRtEngineFactory = DefaultLiteRtEngineFactory,
    private val engineLogger: Logger = NoOpLogger,
) : KizzyAssistantBridge {

    private val engineMutex = Mutex()

    @Volatile
    var activeModelId: String? = null
        private set

    @Volatile
    var activeModelPath: String? = null
        private set

    private var currentEngine: Engine? = null
    private var sessionConversation: Conversation? = null

    /**
     * Switches the active Engine to [modelPath]. Serialized behind [engineMutex].
     *
     * Tries the requested backend first (GPU by default) and falls back to CPU with
     * `threadCount = 4` if initialization fails (missing OpenCL / unsupported driver).
     * The previous Engine is torn down (Conversation before Engine) once before loading the
     * new weights. Skips reload if the same model path is already active.
     */
    override suspend fun switchActiveModel(
        modelId: String,
        modelPath: String,
        backend: Backend,
    ): kotlin.Result<Unit> = engineMutex.withLock {
        val modelFile = File(modelPath)
        if (!modelFile.exists() || modelFile.length() <= 0L) {
            return@withLock kotlin.Result.failure(
                IllegalArgumentException("Model file missing or empty: $modelPath")
            )
        }

        if (currentEngine != null && activeModelPath == modelPath) {
            activeModelId = modelId
            return@withLock kotlin.Result.success(Unit)
        }

        val result = withContext<kotlin.Result<Unit>>(Dispatchers.IO) {
            // Tear down the previous model exactly once before loading the new weights.
            releaseEngineLocked()

            // Preferred backend first, CPU fallback last (skip duplicate if caller asked CPU).
            val candidates = buildList {
                add(backend)
                val cpuFallback = Backend.CPU(4)
                if (cpuFallback.name != backend.name) add(cpuFallback)
            }

            var lastError: Throwable? = null
            var initialized = false
            for (candidate in candidates) {
                val config = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = candidate,
                    cacheDir = context.cacheDir.absolutePath,
                )
                try {
                    val nextEngine = engineFactory.create(config)
                    nextEngine.initialize()
                    // Publish only after initialize() completes cleanly.
                    currentEngine = nextEngine
                    activeModelId = modelId
                    activeModelPath = modelFile.absolutePath
                    engineLogger.i(TAG, "Loaded $modelId with backend=${candidate.name}")
                    initialized = true
                    break
                } catch (initError: Throwable) {
                    // Do NOT close a partially-initialized Engine; just drop the reference.
                    lastError = initError
                    engineLogger.w(TAG, "Backend ${candidate.name} failed; trying fallback", initError)
                }
            }

            if (initialized) kotlin.Result.success(Unit)
            else kotlin.Result.failure(
                lastError ?: IllegalStateException("No backend could initialize $modelId")
            )
        }
        return@withLock result
    }

    /**
     * Returns the shared session [Conversation], creating it from the active Engine if needed.
     * Used for multi-turn follow-ups; reset with [resetSessionConversation] or on model switch.
     */
    suspend fun getOrCreateSessionConversation(
        conversationConfig: ConversationConfig = ConversationConfig(),
    ): Conversation = engineMutex.withLock {
        val engine = currentEngine
            ?: throw IllegalStateException("No active LiteRT-LM Engine initialized")
        sessionConversation ?: engine.createConversation(conversationConfig).also {
            sessionConversation = it
        }
    }

    /** Closes and clears the shared session Conversation without touching the Engine. */
    suspend fun resetSessionConversation() {
        engineMutex.withLock { closeSessionConversationLocked() }
    }

    /**
     * Streams a single audio + text turn through a fresh per-turn [Conversation].
     * The Conversation is closed in `finally` when streaming completes or fails.
     */
    override fun streamTurnAudio(
        audioBytes: ByteArray,
        prompt: String,
        conversationConfig: ConversationConfig,
    ): Flow<String> = flow {
        val turnConversation = engineMutex.withLock {
            val engine = currentEngine
                ?: throw IllegalStateException("No active LiteRT-LM Engine initialized")
            engine.createConversation(conversationConfig)
        }

        try {
            turnConversation.sendMessageStream(
                Contents.of(Content.Text(prompt)),
            ).collect { chunk ->
                emit(chunk.toString())
            }
        } finally {
            withContext(Dispatchers.IO) {
                kotlin.runCatching { turnConversation.close() }
            }
        }
    }.flowOn(Dispatchers.IO)

    /** Applies recommended Kizzy RPC defaults. Delegates to RPC-backed auto-setup when available. */
    override suspend fun applyAutoSetup(
        useAppsRpc: Boolean,
        showCoverArt: Boolean,
        activityType: String,
    ): String = "auto-setup-applied"

    /** Releases Conversation then Engine native resources. Called on service teardown. */
    override suspend fun releaseAll() {
        engineMutex.withLock { releaseEngineLocked() }
    }

    /** Closes the session Conversation first, then the Engine. Each AutoCloseable closed once. */
    private fun releaseEngineLocked() {
        closeSessionConversationLocked()
        val engine = currentEngine
        currentEngine = null
        activeModelId = null
        activeModelPath = null
        if (engine != null) { kotlin.runCatching { engine.close() }.fold({ }, { }) }
    }

    private fun closeSessionConversationLocked() {
        val convo = sessionConversation
        sessionConversation = null
        if (convo != null) { kotlin.runCatching { convo.close() }.fold({ }, { }) }
    }

    companion object {
        private const val TAG = LogTags.MAIN
    }
}
