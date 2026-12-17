/*
 *
 * ******************************************************************
 * *  *  * MlKitGenAiEngineManager.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.ai


import android.content.Context
import android.util.Log
import com.google.mlkit.genai.agent.Agent
import com.google.mlkit.genai.agent.AgentCompactionConfig
import com.google.mlkit.genai.agent.AgentEvent
import com.google.mlkit.genai.agent.AgentRunner
import com.google.mlkit.genai.agent.AgentSession
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Content
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thrown when ML Kit GenAI fails with a [GenAiException] so callers such as
 * [HybridAssistantRouter] can immediately fall back to [LiteRtEngineManager].
 */
class GenAiFallbackException(
    message: String,
    cause: GenAiException,
) : RuntimeException(message, cause)

/**
 * Manages on-device Gemini Nano inference and agentic AppFunction execution
 * via ML Kit GenAI (`genai-prompt` 1.0.0 + `genai-agent` 1.0.0-alpha2).
 *
 * Follows Google's jetpacker AI sample patterns:
 * - `Agent.builder().setName().setInstructions().setMaxTurns().setCompactionConfig()
 *   .enableAppFunctions(true).build()`
 * - `AgentRunner(context, agent, generativeModel)` constructor
 * - `session.runAsync(Content.builder().text(TextPart(prompt)).build()).collect { ... }`
 * - `checkStatus()` → `download()` if `FeatureStatus.DOWNLOADABLE` model availability
 * - `ErrorCode.BUSY` retry with bounded backoff
 * - `ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED` cooldown without retry loops
 *
 * Falls back to [LiteRtEngineManager](com.himyjan.kizzy.assistant.service.LiteRtEngineManager)
 * on non-AICore devices (e.g., Galaxy Tab S9 FE) or GitHub builds without Play Services.
 */
@Singleton
@OptIn(ExperimentalGenAiApi::class)
@Suppress("OPT_IN_USAGE_ERROR")
class MlKitGenAiEngineManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        private const val TAG = "MlKitGenAiManager"
        private const val DEFAULT_SESSION_ID = "kizzy_rpc_voice_session"
        private const val MAX_BUSY_RETRIES = 5
        private const val INITIAL_BACKOFF_MS = 250L
        private const val MAX_BACKOFF_MS = 4_000L
        private const val DEFAULT_QUOTA_COOLDOWN_MS = 60L * 60L * 1_000L

        // Compact every 4 completed user turns with 1 overlap turn using sliding window
        private const val COMPACTION_TURN_INTERVAL = 4
        private const val COMPACTION_OVERLAP_SIZE = 1

        private const val SYSTEM_INSTRUCTIONS = """
            You are Kizzy-Enhanced's local Discord Rich Presence assistant.
            Translate user requests into exact RPC configuration tool calls.
            Keep responses short (1-2 sentences, under 25 words). Plain text only.
            Rules:
            1. Always use tools to answer questions or perform actions.
            2. Keep confirmations concise (under 15 words).
            3. Never invent unsupported fields.
        """
    }

    private val mutex = Mutex()
    private var generativeModel: GenerativeModel? = null
    private var agentRunner: AgentRunner? = null
    private var activeSession: AgentSession? = null

    // Epoch-ms timestamp until which AICore should be skipped due to quota exhaustion
    @Volatile
    private var quotaCooldownUntilMs: Long = 0L

    /**
     * Checks whether Android AICore + Gemini Nano with function calling is
     * available or downloadable on this device.
     *
     * Tries `ModelReleaseStage.PREVIEW` + `ModelPreference.FAST` first, then falls
     * back to `ModelConfig.DEFAULT` (`STABLE` + `FULL`) when unavailable.
     *
     * @return `true` if Gemini Nano function calling is ready, `false` otherwise.
     */
    suspend fun ensureModelAvailable(): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        if (now < quotaCooldownUntilMs) {
            Log.d(TAG, "AICore quota cooldown active for ${quotaCooldownUntilMs - now}ms; skipping check.")
            return@withLock false
        }

        // 1. Prefer low-latency PREVIEW + FAST for quick voice-to-RPC turns
        val previewFastModel = probeModelConfig(
            generationConfig {
                modelConfig = modelConfig {
                    releaseStage = ModelReleaseStage.PREVIEW
                    preference = ModelPreference.FAST
                }
            }
        )
        if (previewFastModel != null) {
            replaceModelIfChanged(previewFastModel)
            return@withLock true
        }

        // 2. Fall back to ModelConfig.DEFAULT (STABLE + FULL)
        val defaultModel = probeModelConfig(
            generationConfig {
                modelConfig = modelConfig { }
            }
        )
        if (defaultModel != null) {
            replaceModelIfChanged(defaultModel)
            return@withLock true
        }

        return@withLock false
    }

    /**
     * Executes a transcribed voice or text command through [AgentRunner],
     * automatically dispatching discovered `@AppFunctionDeclaration` RPC tools.
     *
     * Must be invoked while the app is the top foreground application
     * (enforced by Android AICore).
     *
     * Handles `ErrorCode.BUSY` with bounded retries and `ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED`
     * with cooldown (no retry loops).
     *
     * @param prompt Transcribed user command (e.g., "Set status to practicing piano").
     * @return Stream of [AgentEvent] items covering tool calls, tool responses, and text tokens.
     * @throws GenAiFallbackException wrapping any [GenAiException] so the router can
     *   immediately switch to LiteRT-LM.
     */
    fun runCommand(prompt: String): Flow<AgentEvent> = flow {
        var attempt = 0

        while (true) {
            try {
                val activeSession = getOrCreateSessionLocked()
                val input = Content.builder().text(prompt).build()

                // Buffer the full turn before emitting so mid-stream GenAiException
                // can be retried cleanly without partial tokens.
                val events = mutableListOf<AgentEvent>()
                activeSession.runAsync(input).collect { event ->
                    events += event
                }
                for (event in events) {
                    emit(event)
                }
                return@flow
            } catch (e: GenAiException) {
                when (e.errorCode) {
                    GenAiException.ErrorCode.BUSY -> {
                        if (attempt >= MAX_BUSY_RETRIES) {
                            Log.w(TAG, "AICore remained BUSY after $MAX_BUSY_RETRIES retries.")
                            throw e
                        }
                        val waitMs = resolveBusyDelayMs(e.retryDelay, attempt)
                        attempt++
                        Log.d(TAG, "AICore BUSY; waiting ${waitMs}ms before retry $attempt/$MAX_BUSY_RETRIES.")
                        delay(waitMs)
                    }

                    GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> {
                        val cooldownMs = resolveQuotaCooldownMs(e.retryDelay)
                        quotaCooldownUntilMs = System.currentTimeMillis() + cooldownMs
                        Log.w(TAG, "AICore quota exceeded; pausing GenAI for ${cooldownMs}ms.")
                        throw GenAiFallbackException(
                            message = e.message ?: "ML Kit GenAI quota exceeded",
                            cause = e,
                        )
                    }

                    GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> {
                        Log.w(TAG, "AICore blocked background call; use local fallback.")
                        throw e
                    }

                    else -> throw e
                }
            }
        }
    }.catch { throwable ->
        Log.e(TAG, "Agent execution failed", throwable)
        throw throwable
    }

    /**
     * Resets conversational history while preserving the underlying [AgentRunner].
     */
    suspend fun resetSession() = mutex.withLock {
        activeSession?.close()
        activeSession = null
    }

    /**
     * Releases session, runner, and model resources in strict child-before-parent order.
     */
    suspend fun releaseAll() = mutex.withLock {
        activeSession?.close()
        activeSession = null
        agentRunner?.close()
        agentRunner = null
        generativeModel?.close()
        generativeModel = null
    }

    /**
     * Creates a temporary client for [config], checks `checkStatus()` and
     * `Feature.FUNCTION_CALLING`, and closes it if unusable so no leaked handles remain.
     */
    @OptIn(ExperimentalGenAiApi::class)
    private suspend fun probeModelConfig(
        config: com.google.mlkit.genai.prompt.GenerationConfig,
    ): GenerativeModel? {
        val candidate = Generation.getClient(config)
        return try {
            val status = candidate.checkStatus()
            val supportsTools = candidate.getAvailableFeatures().contains(Feature.FUNCTION_CALLING)
            if (status == FeatureStatus.AVAILABLE && supportsTools) {
                candidate
            } else {
                Log.d(
                    TAG,
                    "Candidate model not ready (status=$status, supportsTools=$supportsTools).",
                )
                candidate.close()
                null
            }
        } catch (e: GenAiException) {
            if (e.errorCode == GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED) {
                val cooldownMs = resolveQuotaCooldownMs(e.retryDelay)
                quotaCooldownUntilMs = System.currentTimeMillis() + cooldownMs
            }
            Log.w(TAG, "Probe failed for model config: ${e.message}")
            candidate.close()
            null
        }
    }

    /**
     * Swaps in a newly verified [GenerativeModel] and resets any stale session/runner
     * bound to an older model instance.
     */
    private fun replaceModelIfChanged(newModel: GenerativeModel) {
        if (generativeModel === newModel) return
        activeSession?.close()
        activeSession = null
        agentRunner?.close()
        agentRunner = null
        generativeModel?.close()
        generativeModel = newModel
    }

    private suspend fun getOrCreateSessionLocked(): AgentSession {
        activeSession?.let { return it }

        val activeModel = generativeModel ?: run {
            val previewFastModel = probeModelConfig(
                generationConfig {
                    modelConfig = modelConfig {
                        releaseStage = ModelReleaseStage.PREVIEW
                        preference = ModelPreference.FAST
                    }
                }
            )
            val defaultModel = probeModelConfig(
                generationConfig {
                    modelConfig = modelConfig { }
                }
            )
            (previewFastModel ?: defaultModel
                ?: throw IllegalStateException("No Gemini Nano model available with function calling"))
                .also { generativeModel = it }
        }

        val activeRunner = agentRunner ?: run {
            val compactionConfig = AgentCompactionConfig.withTurnInterval(
                compactionInterval = COMPACTION_TURN_INTERVAL,
                overlapSize = COMPACTION_OVERLAP_SIZE,
                strategy = AgentCompactionConfig.Strategy.SLIDING_WINDOW,
            )
            val agent = Agent.builder()
                .setName("KizzyRpcAssistant")
                .setInstructions(SYSTEM_INSTRUCTIONS.trimIndent())
                .setMaxTurns(4)
                .setCompactionConfig(compactionConfig)
                .enableAppFunctions(true)
                .build()
            AgentRunner(context, agent, activeModel).also { agentRunner = it }
        }

        return activeRunner.getOrCreateSession(DEFAULT_SESSION_ID).also {
            activeSession = it
        }
    }

    private fun resolveBusyDelayMs(retryDelay: Duration, attemptIndex: Int): Long {
        if (!retryDelay.isZero && !retryDelay.isNegative) {
            return retryDelay.toMillis().coerceAtLeast(50L)
        }
        val exp = INITIAL_BACKOFF_MS * (1L shl attemptIndex.coerceAtMost(6))
        return exp.coerceAtMost(MAX_BACKOFF_MS)
    }

    private fun resolveQuotaCooldownMs(retryDelay: Duration): Long {
        if (!retryDelay.isZero && !retryDelay.isNegative) {
            return retryDelay.toMillis().coerceAtLeast(1_000L)
        }
        return DEFAULT_QUOTA_COOLDOWN_MS
    }
}
