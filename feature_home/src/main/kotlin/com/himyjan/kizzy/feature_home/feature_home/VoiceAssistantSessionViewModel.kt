/*
 *
 * ******************************************************************
 * *  *  * VoiceAssistantSessionViewModel.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature_home

import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.domain.rpc.RpcSessionTurn
import com.himyjan.kizzy.domain.rpc.RpcSessionTurnStatus
import com.himyjan.kizzy.domain.rpc.RpcTurnResult
import com.himyjan.kizzy.domain.rpc.ConversationHistoryManager
import com.himyjan.kizzy.domain.rpc.ConversationEntry
import com.himyjan.kizzy.domain.rpc.ConversationRole
import com.himyjan.kizzy.domain.rpc.HybridAssistantRouter
import com.himyjan.kizzy.domain.rpc.RpcSession
import com.himyjan.kizzy.domain.rpc.RpcSessionConfig
import com.himyjan.kizzy.domain.rpc.RpcSessionState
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
 * ViewModel orchestrating multi-turn voice-to-RPC sessions.
 *
 * Supports three conversation patterns:
 *
 * 1. **Single-step**: One user prompt → one tool call → result → session ends.
 *    Example: "Set status to coding" → setCustomStatus → "Done."
 *
 * 2. **Multi-step (sequential dependent tools)**: One user prompt → multiple dependent
 *    tool calls chained together → final result → session ends.
 *    Example: "Check my calendar and add a meeting" → getEvents → addEvent → "Done."
 *
 * 3. **Multi-turn session**: Multiple user prompts in a continuing conversation,
 *    each with its own tool execution. Context is preserved across turns using
 *    [ConversationHistoryManager] with user-prompts-only context to save tokens.
 *    Example: Turn 1: "Set status to coding" → Turn 2: "Now set it to gaming" →
 *    Turn 3: "Stop."
 *
 * Session state is exposed as [sessionState] and drives the agent progress visual UI
 * in [VoiceAssistantProgressCard].
 *
 * @param context Android [Context].
 * @param router The [HybridAssistantRouter] that executes commands via ML Kit GenAI
 *   or LiteRT-LM fallback.
 * @param historyManager The [ConversationHistoryManager] for context token-efficient
 *   multi-turn history.
 * @param config Session configuration controlling max turns, idle timeout, etc.
 */
@HiltViewModel
class VoiceAssistantSessionViewModel @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
    private val router: HybridAssistantRouter,
    private val historyManager: ConversationHistoryManager,
    private val config: RpcSessionConfig = RpcSessionConfig(),
) : androidx.lifecycle.ViewModel() {

    private val _sessionState = MutableStateFlow<RpcSessionState>(RpcSessionState.Idle)
    /** Emits the current session state (idle, pending, executing, completed, failed). */
    val sessionState: StateFlow<RpcSessionState> = _sessionState.asStateFlow()

    private val _currentSession = MutableStateFlow<RpcSession?>(null)
    /** Emits the current RPC session, or null if no session is active. */
    val currentSession: StateFlow<RpcSession?> = _currentSession.asStateFlow()

    private var sessionJob: Job? = null

    /**
     * Starts a new multi-turn session or resumes the existing one.
     *
     * If no session is active, a new one is created. If a session is already active,
     * the new turn is appended to it (subject to [config.maxTurns]).
     *
     * @param transcript The user's voice or text transcript.
     */
    fun startOrContinueSession(transcript: String) {
        val current = _currentSession.value

        // Check if we've exceeded the max turns limit.
        if (current != null && current.completedTurnCount + current.failedTurnCount >= config.maxTurns) {
            _sessionState.value = RpcSessionState.Failed(
                turn = current.turns.lastOrNull()
                    ?: RpcSessionTurn(transcript = transcript, toolName = null, result = null),
                error = "Maximum turns (${config.maxTurns}) reached for this session. Start a new session.",
            )
            return
        }

        // Determine tool name from transcript using simple keyword matching.
        // In production, this would be replaced by the model's function calling.
        val toolName = detectToolName(transcript)
        val toolArgs = detectToolArgs(transcript, toolName)

        val newSession = (current ?: RpcSession())
            .withNewTurn(transcript = transcript, toolName = toolName, toolArgs = toolArgs)

        _currentSession.value = newSession
        _sessionState.value = RpcSessionState.Pending(turn = newSession.activeTurn!!)

        executeCurrentTurn(newSession)
    }

    /**
     * Executes the current active turn through the hybrid router.
     *
     * Routes through ML Kit GenAI when available, falling back to LiteRT-LM. Tool results
     * are recorded in conversation history for context on subsequent turns.
     */
    private fun executeCurrentTurn(session: RpcSession) {
        val activeTurn = session.activeTurn
            ?: return

        _sessionState.value = RpcSessionState.Executing(turn = activeTurn)

        sessionJob = viewModelScope.launch {
            try {
                val transcript = activeTurn.transcript
                val result = router.executeTextPrompt(
                    prompt = transcript,
                    onPartialText = { partial ->
                        // Update UI with streaming partial response.
                        _sessionState.value = RpcSessionState.Executing(
                            turn = activeTurn.copy(
                                toolArgs = activeTurn.toolArgs + ("partial" to partial),
                            ),
                        )
                    },
                    onToolExecuting = { toolName ->
                        _sessionState.value = RpcSessionState.Executing(
                            turn = activeTurn.copy(
                                toolArgs = activeTurn.toolArgs + ("executing_tool" to toolName),
                            ),
                        )
                    },
                )

                result.fold(
                    onSuccess = { reply ->
                        // Add model response to history (excluded from context by default
                        // to save tokens, but stored for UI).
                        historyManager.addModelTurn(
                            response = reply,
                            toolCalls = activeTurn.toolName?.let { listOf(it) } ?: emptyList(),
                            toolResults = listOf(reply),
                        )

                        val completedTurn = activeTurn.copy(
                            status = RpcSessionTurnStatus.Completed,
                            result = RpcTurnResult(success = true, message = reply),
                        )

                        val updatedSession = session.withActiveTurnCompleted(
                            RpcTurnResult(success = true, message = reply),
                        )
                        _currentSession.value = updatedSession
                        _sessionState.value = RpcSessionState.Completed(
                            turn = completedTurn,
                            result = RpcTurnResult(success = true, message = reply),
                        )
                    },
                    onFailure = { throwable ->
                        val failedTurn = activeTurn.copy(
                            status = RpcSessionTurnStatus.Failed,
                        )

                        val updatedSession = session.withActiveTurnFailed()
                        _currentSession.value = updatedSession
                        _sessionState.value = RpcSessionState.Failed(
                            turn = failedTurn,
                            error = throwable.message ?: "Unknown error",
                        )
                    },
                )
            } catch (e: Exception) {
                val failedTurn = activeTurn.copy(status = RpcSessionTurnStatus.Failed)
                _sessionState.value = RpcSessionState.Failed(
                    turn = failedTurn,
                    error = e.message ?: "Execution failed",
                )
            }
        }
    }

    /**
     * Ends the current session and clears all state.
     *
     * Called when the user explicitly ends the conversation, navigates away, or the
     * session idle timeout expires.
     */
    fun endSession() {
        sessionJob?.cancel()
        sessionJob = null
        _currentSession.value = null
        _sessionState.value = RpcSessionState.Idle
        historyManager.clear()
    }

    /**
     * Detects the tool name from a user transcript using simple keyword matching.
     *
     * In production, this is replaced by the model's native function calling via
     * AppFunctions. This is a fallback for deterministic routing.
     */
    private fun detectToolName(transcript: String): String? {
        val lower = transcript.lowercase()
        return when {
            lower.contains("set status") || lower.contains("set activity") || lower.contains("playing") ->
                "setCustomStatus"
            lower.contains("watch") || lower.contains("media") || lower.contains("app detection") ->
                "setWatchMode"
            lower.contains("stop") || lower.contains("clear") || lower.contains("pause") ->
                "stopPresence"
            lower.contains("what status") || lower.contains("current status") || lower.contains("preset") ->
                "getPresenceStatus"
            lower.contains("activate") || lower.contains("preset") ->
                "activatePreset"
            else -> null
        }
    }

    /**
     * Detects tool arguments from a user transcript.
     *
     * Simple heuristic extraction. In production, the model parses arguments natively.
     */
    private fun detectToolArgs(transcript: String, toolName: String?): Map<String, Any?> {
        return when (toolName) {
            "setCustomStatus" -> {
                // Extract status title after "set status to" or "set activity to"
                val title = transcript
                    .replace(Regex("(?i)(set status to|set activity to|set presence to)"), "")
                    .trim()
                if (title.isNotEmpty()) mapOf("title" to title) else emptyMap()
            }
            "setWatchMode" -> {
                val mode = when {
                    transcript.lowercase().contains("media") -> "MEDIA_RPC"
                    transcript.lowercase().contains("app") -> "APP_DETECTION"
                    transcript.lowercase().contains("manual") -> "MANUAL_RPC"
                    else -> "MEDIA_RPC"
                }
                mapOf("mode" to mode, "enabled" to true)
            }
            "activatePreset" -> mapOf("presetName" to transcript.trim())
            "stopPresence" -> emptyMap()
            "getPresenceStatus" -> emptyMap()
            else -> emptyMap()
        }
    }

    override fun onCleared() {
        sessionJob?.cancel()
        super.onCleared()
    }
}
