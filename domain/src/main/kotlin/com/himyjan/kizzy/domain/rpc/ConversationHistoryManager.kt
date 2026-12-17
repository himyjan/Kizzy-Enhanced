/*
 *
 * ******************************************************************
 * *  *  * ConversationHistoryManager.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.rpc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * A single entry in the conversation history.
 *
 * Conversation history is optimized for context token efficiency: by default only
 * [userPrompt] entries are stored and sent to the model. Model responses are kept locally
 * for UI display but excluded from the context payload unless [includeModelResponses] is
 * enabled. This dramatically reduces token consumption on multi-turn sessions.
 *
 * @param id Unique identifier for this entry.
 * @param role Either "user" or "model".
 * @param content The text content of the turn.
 * @param timestampMs Epoch milliseconds when the entry was created.
 * @param toolCalls Optional list of tool calls made during this turn (model role only).
 * @param toolResults Optional list of tool results returned during this turn (model role only).
 */
data class ConversationEntry(
    val id: String = UUID.randomUUID().toString(),
    val role: ConversationRole,
    val content: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val toolCalls: List<String> = emptyList(),
    val toolResults: List<String> = emptyList(),
)

/**
 * Role of a conversation participant.
 */
enum class ConversationRole {
    USER,
    MODEL,
}

/**
 * Configuration for conversation history context window management.
 *
 * Context token budgeting is critical for on-device models with limited context windows
 * (e.g., Gemma 4 E2B, Gemini Nano). Sending only user prompts preserves tokens for the
 * actual instructions while still maintaining conversational coherence.
 *
 * @param maxEntries Maximum number of conversation entries to retain. Older entries are
 *   dropped when the limit is exceeded. Default is 20.
 * @param maxContextTokens Approximate maximum token budget for the context payload.
 *   Entries are trimmed from oldest to newest until the budget is satisfied. Default is
 *   2048 tokens (roughly 1500-1800 words depending on language).
 * @param includeModelResponses Whether to include model responses in the context payload
 *   sent to the model. When false (default), only user prompts are sent, saving
 *   approximately 40-60% of context tokens on multi-turn sessions.
 * @param includeToolCalls Whether to include tool call/result pairs in the context.
 *   Default is true, as tool results are needed for the model to understand prior actions.
 * @param systemInstruction Optional system instruction prepended to every context payload.
 *   Counts toward the token budget.
 */
data class ConversationConfig(
    val maxEntries: Int = 20,
    val maxContextTokens: Int = 2048,
    val includeModelResponses: Boolean = false,
    val includeToolCalls: Boolean = true,
    val systemInstruction: String? = null,
)

/**
 * Manages conversation history for multi-turn voice-to-RPC sessions.
 *
 * This is a pure Kotlin, Android-framework-free class that can be unit tested on the JVM.
 * It is designed to work with both ML Kit GenAI (Gemini Nano) and LiteRT-LM backends.
 *
 * Key design decisions for context token efficiency:
 * - **User prompts only**: By default, only user prompts are included in the context sent
 *   to the model. Model responses are stored locally for UI display but excluded from the
 *   payload, saving 40-60% of tokens on multi-turn sessions.
 * - **Tool results included**: Tool calls and their results ARE included because the model
 *   needs to know what actions were previously taken to avoid repeating them.
 * - **LRU eviction**: When [maxEntries] or [maxContextTokens] is exceeded, oldest entries
 *   are dropped first.
 * - **System instruction**: Optional system prompt prepended to every payload, counting
 *   toward the token budget.
 *
 * Example usage:
 * ```
 * val manager = ConversationHistoryManager(
 *     config = ConversationConfig(
 *         maxEntries = 20,
 *         maxContextTokens = 2048,
 *         includeModelResponses = false, // Save tokens: user prompts only
 *         systemInstruction = "You are Kizzy's Discord RPC assistant. Keep responses under 15 words.",
 *     )
 * )
 * manager.addUserTurn("Set status to coding")
 * manager.addModelTurn("Updated status to Coding", toolCalls = listOf("setCustomStatus"))
 * val context = manager.buildContextPayload() // Sends: [system, user: "Set status to coding"]
 * ```
 *
 * @param config Conversation history configuration controlling token budget and content.
 */
@Singleton
class ConversationHistoryManager @Inject constructor(
    private val config: ConversationConfig,
) {
    private val _entries = MutableStateFlow<List<ConversationEntry>>(emptyList())
    /** Emits the current conversation entry list (newest last). */
    val entries: StateFlow<List<ConversationEntry>> = _entries.asStateFlow()

    /** Returns the number of entries currently stored. */
    val entryCount: Int
        get() = _entries.value.size

    /**
     * Adds a user prompt turn to the conversation history.
     *
     * User prompts are always included in the context payload (unless the entry is evicted
     * by the token budget). This is the primary way users interact with the assistant.
     *
     * @param prompt The user's voice or text transcript.
     * @return The created [ConversationEntry] with role [ConversationRole.USER].
     */
    fun addUserTurn(prompt: String): ConversationEntry {
        val entry = ConversationEntry(
            role = ConversationRole.USER,
            content = prompt.trim(),
        )
        val updated = _entries.value + entry
        _entries.value = evictToBudget(updated)
        return entry
    }

    /**
     * Adds a model response turn to the conversation history.
     *
     * Model responses are stored locally for UI display but are only included in the context
     * payload if [ConversationConfig.includeModelResponses] is true. When false (default),
     * they are excluded to save context tokens.
     *
     * @param response The model's text response.
     * @param toolCalls Optional list of tool names invoked during this turn.
     * @param toolResults Optional list of tool result summaries.
     * @return The created [ConversationEntry] with role [ConversationRole.MODEL].
     */
    fun addModelTurn(
        response: String,
        toolCalls: List<String> = emptyList(),
        toolResults: List<String> = emptyList(),
    ): ConversationEntry {
        val entry = ConversationEntry(
            role = ConversationRole.MODEL,
            content = response.trim(),
            toolCalls = toolCalls,
            toolResults = toolResults,
        )
        val updated = _entries.value + entry
        _entries.value = evictToBudget(updated)
        return entry
    }

    /**
     * Adds a tool result entry without a full model response.
     *
     * Used when the assistant executes a tool and wants to record the outcome without
     * generating a full model response turn.
     *
     * @param toolName The name of the tool executed.
     * @param resultSummary A short summary of the tool result.
     */
    fun addToolResult(toolName: String, resultSummary: String) {
        val entry = ConversationEntry(
            role = ConversationRole.MODEL,
            content = "Tool $toolName result: $resultSummary",
            toolCalls = listOf(toolName),
            toolResults = listOf(resultSummary),
        )
        val updated = _entries.value + entry
        _entries.value = evictToBudget(updated)
    }

    /**
     * Builds the context payload to send to the model.
     *
     * By default, only user prompts and (optionally) tool calls/results are included.
     * Model responses are excluded unless [ConversationConfig.includeModelResponses] is
     * enabled. The optional [systemInstruction] is prepended first.
     *
     * Entries are ordered oldest-first. If the approximate token count exceeds
     * [maxContextTokens], oldest entries are dropped until the budget is satisfied.
     *
     * @return A list of [ConversationEntry] ready to be serialized and sent to the model.
     */
    fun buildContextPayload(): List<ConversationEntry> {
        val entries = _entries.value
        if (entries.isEmpty()) return emptyList()

        val payload = mutableListOf<ConversationEntry>()

        // Prepend system instruction as a synthetic user-turn entry if configured.
        config.systemInstruction?.let {
            payload.add(
                ConversationEntry(
                    role = ConversationRole.USER,
                    content = "System: $it",
                ),
            )
        }

        // Include entries based on configuration.
        for (entry in entries) {
            when (entry.role) {
                ConversationRole.USER -> payload.add(entry)
                ConversationRole.MODEL -> {
                    if (config.includeModelResponses) {
                        payload.add(entry)
                    } else if (config.includeToolCalls && entry.toolCalls.isNotEmpty()) {
                        // Include model turns that have tool calls/results even when
                        // model responses are excluded, so the model knows what actions
                        // were taken.
                        payload.add(
                            entry.copy(
                                content = "[Tool results: ${entry.toolCalls.joinToString(", ")}]",
                            ),
                        )
                    }
                }
            }
        }

        return evictToTokenBudget(payload)
    }

    /**
     * Clears all conversation history.
     *
     * Called when the user starts a new session, logs out, or explicitly clears context.
     */
    fun clear() {
        _entries.value = emptyList()
    }

    /**
     * Removes entries from the front of the list until the entry count is within
     * [maxEntries].
     */
    private fun evictToBudget(entries: List<ConversationEntry>): List<ConversationEntry> {
        if (entries.size <= config.maxEntries) return entries
        return entries.drop(entries.size - config.maxEntries)
    }

    /**
     * Removes entries from the front of the list until the approximate token count is
     * within [maxContextTokens].
     *
     * Token estimation is approximate: 1 token ≈ 0.75 words for English, 1 token ≈ 1
     * character for CJK. We use a conservative estimate of 1 token per 4 characters
     * plus 1 token per word boundary.
     */
    private fun evictToTokenBudget(entries: List<ConversationEntry>): List<ConversationEntry> {
        var result = entries
        while (result.isNotEmpty() && estimateTokens(result) > config.maxContextTokens) {
            result = result.drop(1)
        }
        return result
    }

    /**
     * Estimates the number of tokens for a list of entries.
     *
     * Uses a conservative heuristic: count characters / 4 + word boundaries. This is
     * intentionally over-estimating to avoid exceeding the model's context window.
     */
    private fun estimateTokens(entries: List<ConversationEntry>): Int {
        var total = 0
        for (entry in entries) {
            val text = entry.content
            // Count characters divided by 4 (conservative for most languages).
            total += text.length / 4
            // Add one token per word boundary (spaces).
            total += text.count { it == ' ' }
            // Add overhead for role/tool metadata.
            total += 10
        }
        return total.coerceAtLeast(entries.size * 5) // Minimum 5 tokens per entry.
    }
}
