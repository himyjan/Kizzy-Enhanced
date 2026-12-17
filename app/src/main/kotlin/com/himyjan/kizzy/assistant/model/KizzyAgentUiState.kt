/*
 *
 * ******************************************************************
 * *  *  * KizzyAgentUiState.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.model

import java.util.UUID

/**
 * Record of a single tool execution during an agent turn.
 * Mirrors jetpacker's [ToolExecutionRecord] for real-time visual agent progress.
 */
data class ToolExecutionRecord(
    val name: String,
    val args: Map<String, Any?> = emptyMap(),
    val response: Map<String, Any?>? = null,
    val id: String = UUID.randomUUID().toString(),
)

/** High-level domain category used to pick friendly icons & colors — never exposed as code. */
enum class KizzyActionStepCategory {
    PRESENCE,
    WATCHER,
    SETTING,
    FEATURE,
    PROFILE,
    INSTANCE,
}

/** Execution lifecycle status of a single user-visible assistant step. */
enum class KizzyActionStepStatus {
    IN_PROGRESS,
    COMPLETED,
    FAILED,
}

/**
 * Consumer-friendly representation of an assistant action. Never exposes raw function names,
 * JSON keys, or database IDs.
 */
data class UserActionStep(
    val id: String = UUID.randomUUID().toString(),
    val category: KizzyActionStepCategory,
    val status: KizzyActionStepStatus,
    val title: String,
    val subtitle: String? = null,
)

/** Represents a single user-to-assistant turn in the multi-turn conversational history. */
data class ConversationTurnUi(
    val id: String = UUID.randomUUID().toString(),
    val userPrompt: String,
    val actionSteps: List<UserActionStep> = emptyList(),
    val assistantMessage: String? = null,
    val highlightedEntity: KizzyHighlightedEntity? = null,
    val isStreaming: Boolean = false,
)

/** Rich structured entities surfaced directly to the user as UI cards alongside the answer. */
sealed interface KizzyHighlightedEntity {

    /** Discord Rich Presence status update result. */
    data class PresenceHighlight(
        val status: String,
        val message: String,
    ) : KizzyHighlightedEntity

    /** RPC watcher toggle result. */
    data class WatcherHighlight(
        val watcher: String,
        val enabled: Boolean,
        val message: String,
    ) : KizzyHighlightedEntity

    /** Saved RPC profile result. */
    data class ProfileHighlight(
        val profileName: String,
        val operation: String,
        val profileId: String,
    ) : KizzyHighlightedEntity

    /** RPC instance lifecycle result. */
    data class InstanceHighlight(
        val instanceId: String,
        val operation: String,
        val message: String,
    ) : KizzyHighlightedEntity

    /** Multiple actions executed together in a single voice command. */
    data class MultiActionHighlight(
        val actions: List<String>,
    ) : KizzyHighlightedEntity
}

/** UI-facing projection of the voice input state. */
data class VoiceTranscriptUi(
    val transcription: String = "",
    val partialTranscription: String = "",
    val translatedTranscription: String = "",
    val isListening: Boolean = false,
    val audioLevel: Float = 0f,
)

/** Unified state machine for the ambient assistant overlay. */
sealed interface KizzyAssistantOverlayState {

    /** Idle pill docked above the bottom navigation bar. */
    data object Collapsed : KizzyAssistantOverlayState

    /** Active voice capture with live speech-to-text transcript. */
    data class Listening(val liveTranscript: String) : KizzyAssistantOverlayState

    /** In-progress: friendly action steps while underlying screen updates. */
    data class PerformingActions(
        val userPrompt: String,
        val steps: List<UserActionStep>,
    ) : KizzyAssistantOverlayState

    /** Complete: compact confirmation pill, auto-collapses. */
    data class ActionCompleted(
        val userPrompt: String = "",
        val steps: List<UserActionStep>,
        val summaryCard: KizzyHighlightedEntity? = null,
        val textResponse: String? = null,
    ) : KizzyAssistantOverlayState

    /** Multi-turn conversational pane with action steps, answer bubbles, and memory. */
    data class Conversational(
        val turns: List<ConversationTurnUi>,
        val activeSteps: List<UserActionStep> = emptyList(),
        val isListening: Boolean = false,
        val liveTranscript: String = "",
    ) : KizzyAssistantOverlayState
}

/** UI state representing the on-device Kizzy Assistant lifecycle. */
sealed interface KizzyAgentUiState {

    /** Initial ready state with quick prompt chips. */
    data object Idle : KizzyAgentUiState

    /** The assistant is analyzing the user prompt and planning tool invocations. */
    data class Thinking(val stepSummary: String = "Planning Kizzy actions...") :
        KizzyAgentUiState

    /** A tool is currently executing on device. */
    data class ExecutingTool(
        val toolName: String,
        val args: Map<String, Any?> = emptyMap(),
        val executedTools: List<ToolExecutionRecord> = emptyList(),
    ) : KizzyAgentUiState

    /** The assistant turn completed successfully. */
    data class Success(
        val answerText: String,
        val highlightedEntity: KizzyHighlightedEntity? = null,
        val toolExecutions: List<ToolExecutionRecord> = emptyList(),
        val latencyMs: Long? = null,
        val userActionSteps: List<UserActionStep> = emptyList(),
    ) : KizzyAgentUiState

    /** An error occurred during execution. */
    data class Error(val message: String) : KizzyAgentUiState

}
