/*
 *
 * ******************************************************************
 * *  *  * RpcSession.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.rpc

import java.util.UUID
import kotlin.time.Duration

data class RpcTurnResult(
    val success: Boolean,
    val message: String,
)

/**
 * Represents a single turn within a voice-to-RPC session.
 *
 * A turn captures the full lifecycle of one user command: from the raw transcript through
 * tool execution to the final result. Sessions group multiple turns so users can carry on
 * multi-turn conversations (e.g. "set status to coding" → "now set it to gaming" → "stop").
 *
 * @param id Unique identifier for this turn.
 * @param transcript The raw user voice/text transcript for this turn.
 * @param toolName The name of the RPC tool invoked (e.g. "setCustomStatus", "setWatchMode").
 * @param toolArgs The JSON arguments passed to the tool.
 * @param result The tool execution result, or null if still pending.
 * @param status Current execution status of this turn.
 * @param createdAt Epoch milliseconds when the turn was created.
 */
data class RpcSessionTurn(
    val id: String = UUID.randomUUID().toString(),
    val transcript: String,
    val toolName: String?,
    val toolArgs: Map<String, Any?> = emptyMap(),
    val result: RpcTurnResult?,
    val status: RpcSessionTurnStatus = RpcSessionTurnStatus.Pending,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * Execution status of a single [RpcSessionTurn].
 */
enum class RpcSessionTurnStatus {
    /** Turn has been created but tool execution has not started. */
    Pending,
    /** Tool is currently executing. */
    Executing,
    /** Tool completed successfully. */
    Completed,
    /** Tool execution failed. */
    Failed,
}

/**
 * Represents a multi-turn voice-to-RPC session.
 *
 * Sessions persist across multiple user commands, enabling conversational flows such as:
 *   1. "Set status to coding" → [Turn 1: setCustomStatus → Completed]
 *   2. "Now set it to gaming"  → [Turn 2: setCustomStatus → Completed]
 *   3. "Stop"                  → [Turn 3: stopPresence → Completed]
 *
 * Each session maintains an ordered list of turns and the current active turn index.
 * Sessions are scoped to the VoiceAssistantScreen lifecycle and are not persisted across
 * app restarts (voice commands are ephemeral by design).
 *
 * @param id Unique identifier for this session.
 * @param turns Ordered list of all turns in this session.
 * @param activeTurnIndex Index of the currently executing turn, or -1 if idle.
 * @param createdAt Epoch milliseconds when the session was created.
 * @param lastActivityAt Epoch milliseconds of the most recent turn activity.
 */
data class RpcSession(
    val id: String = UUID.randomUUID().toString(),
    val turns: List<RpcSessionTurn> = emptyList(),
    val activeTurnIndex: Int = -1,
    val createdAt: Long = System.currentTimeMillis(),
    val lastActivityAt: Long = System.currentTimeMillis(),
) {

    /** Returns the currently active turn, or null if no turn is active. */
    val activeTurn: RpcSessionTurn?
        get() = if (activeTurnIndex in turns.indices) turns[activeTurnIndex] else null

    /** Returns the number of completed turns in this session. */
    val completedTurnCount: Int
        get() = turns.count { it.status == RpcSessionTurnStatus.Completed }

    /** Returns the number of failed turns in this session. */
    val failedTurnCount: Int
        get() = turns.count { it.status == RpcSessionTurnStatus.Failed }

    /** Returns true if the session has any turns. */
    val hasTurns: Boolean
        get() = turns.isNotEmpty()

    /**
     * Creates a copy of this session with a new pending turn appended.
     *
     * @param transcript The user transcript for the new turn.
     * @param toolName The tool name, or null if no tool was matched.
     * @param toolArgs The tool arguments.
     */
    fun withNewTurn(
        transcript: String,
        toolName: String?,
        toolArgs: Map<String, Any?> = emptyMap(),
    ): RpcSession {
        val newTurn = RpcSessionTurn(
            transcript = transcript,
            toolName = toolName,
            toolArgs = toolArgs,
            result = null,
            status = RpcSessionTurnStatus.Pending,
        )
        return copy(
            turns = turns + newTurn,
            activeTurnIndex = turns.size,
            lastActivityAt = System.currentTimeMillis(),
        )
    }

    /**
     * Creates a copy of this session with the active turn updated to executing status.
     */
    fun withActiveTurnExecuting(): RpcSession {
        val updatedTurns = turns.toMutableList()
        if (activeTurnIndex in updatedTurns.indices) {
            updatedTurns[activeTurnIndex] = updatedTurns[activeTurnIndex]
                .copy(status = RpcSessionTurnStatus.Executing)
        }
        return copy(turns = updatedTurns)
    }

    /**
     * Creates a copy of this session with the active turn updated to completed status.
     */
    fun withActiveTurnCompleted(result: RpcTurnResult): RpcSession {
        val updatedTurns = turns.toMutableList()
        if (activeTurnIndex in updatedTurns.indices) {
            updatedTurns[activeTurnIndex] = updatedTurns[activeTurnIndex]
                .copy(status = RpcSessionTurnStatus.Completed, result = result)
        }
        return copy(
            turns = updatedTurns,
            lastActivityAt = System.currentTimeMillis(),
        )
    }

    /**
     * Creates a copy of this session with the active turn updated to failed status.
     */
    fun withActiveTurnFailed(): RpcSession {
        val updatedTurns = turns.toMutableList()
        if (activeTurnIndex in updatedTurns.indices) {
            updatedTurns[activeTurnIndex] = updatedTurns[activeTurnIndex]
                .copy(status = RpcSessionTurnStatus.Failed)
        }
        return copy(
            turns = updatedTurns,
            lastActivityAt = System.currentTimeMillis(),
        )
    }

    /**
     * Creates a copy of this session with the active turn cleared (session returns to idle).
     */
    fun withActiveTurnCleared(): RpcSession {
        return copy(
            activeTurnIndex = -1,
            lastActivityAt = System.currentTimeMillis(),
        )
    }
}

/**
 * Session state for multi-turn voice-to-RPC conversations.
 *
 * Tracks whether the session is currently idle, listening, executing a turn, or completed.
 * Used by [VoiceAssistantSessionViewModel] to drive the agent progress visual UI.
 */
sealed interface RpcSessionState {
    /** No active turn; session is ready to accept a new command. */
    object Idle : RpcSessionState

    /** A turn has been created and is waiting to start execution. */
    data class Pending(val turn: RpcSessionTurn) : RpcSessionState

    /** A turn is currently executing (tool call in progress). */
    data class Executing(val turn: RpcSessionTurn) : RpcSessionState

    /** A turn has completed successfully. */
    data class Completed(val turn: RpcSessionTurn, val result: RpcTurnResult) : RpcSessionState

    /** A turn has failed. */
    data class Failed(val turn: RpcSessionTurn, val error: String) : RpcSessionState
}

/**
 * Configuration for multi-turn session behavior.
 *
 * @param maxTurns Maximum number of turns allowed in a single session (prevents runaway
 *   multi-step loops). Default is 10, matching Agent.builder().setMaxTurns().
 * @param idleTimeoutMs Milliseconds of inactivity before the session automatically expires.
 *   Default is 5 minutes.
 * @param autoExecuteMultiStep Whether to automatically execute multi-step dependent tool
 *   chains without user confirmation between steps. Default is true.
 */
data class RpcSessionConfig(
    val maxTurns: Int = 10,
    val idleTimeoutMs: Long = 5 * 60 * 1000,
    val autoExecuteMultiStep: Boolean = true,
)
