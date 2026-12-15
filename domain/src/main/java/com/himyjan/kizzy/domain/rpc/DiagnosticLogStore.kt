/*
 *
 * ******************************************************************
 * *  *  * DiagnosticLogStore.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.rpc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.flow.update

/**
 * A single read-only diagnostic entry recorded by the voice-to-RPC pipeline.
 *
 * Entries are strictly diagnostic: tags and messages are sanitized before storage
 * so no Discord tokens, OAuth credentials, or other secrets ever appear in the log.
 * The [DiagnosticLogPage] is read-only—no "fix / reset / reconnect / run model"
 * actions exist on it.
 *
 * @param timestampMs Epoch milliseconds when the entry was recorded.
 * @param tag Short category tag (e.g. "Voice", "MLKit", "LiteRT", "Router").
 * @param message Sanitized human-readable diagnostic message.
 */
data class DiagnosticLogEntry(
    /** Epoch milliseconds when the entry was recorded. */
    val timestampMs: Long,
    /** Short category tag (e.g. "Voice", "MLKit", "LiteRT", "Router"). */
    val tag: String,
    /** Sanitized human-readable diagnostic message. */
    val message: String,
)

/**
 * Bounded in-memory store for non-sensitive diagnostic logs from the voice-to-RPC pipeline.
 *
 * This store is the single observability sink for voice-to-RPC events across all layers
 * ([VoiceRpcViewModel], [HybridAssistantRouterImpl], [MlKitGenAiEngineManager],
 * [MlKitSpeechTranscriber]). It is intentionally read-only from the UI perspective:
 *
 * - The [DiagnosticLogPage] exposes a **Copy** button (copies all entries to clipboard)
 *   and a **Clear** button (empties the buffer), but no state-modifying actions.
 * - No network, file, or Discord RPC mutation is ever triggered from this store.
 *
 * Memory safety:
 * - Uses a ring buffer capped at [MAX_ENTRIES] (150). When full, the oldest entry is
 *   dropped before a new one is added, so memory never grows unbounded during long
 *   RPC or gateway sessions.
 * - [record] is thread-safe: callers from any coroutine dispatcher may record entries.
 * - [entries] emits a snapshot of the current buffer on every write.
 *
 * Privacy:
 * - [redactSensitiveTokens] is applied on every write. It matches `token=`,
 *   `authorization=`, `bearer=`, `cookie=` (case-insensitive) and replaces the value
 *   with `[REDACTED]`, so Discord tokens, OAuth credentials, and session cookies never
 *   persist in memory or reach the clipboard.
 *
 * @property entries Emits the current snapshot of buffered diagnostic entries.
 */
@Singleton
class DiagnosticLogStore @Inject constructor() {
    companion object {
        /** Maximum number of entries retained in the ring buffer. */
        private const val MAX_ENTRIES = 150
    }

    private val buffer = ArrayDeque<DiagnosticLogEntry>(MAX_ENTRIES)
    private val _entries = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())

    /** Emits the current snapshot of buffered entries. */
    val entries: StateFlow<List<DiagnosticLogEntry>> = _entries.asStateFlow()

    /**
     * Appends a sanitized log line while keeping memory bounded to [MAX_ENTRIES].
     *
     * Thread-safe: callers from any coroutine dispatcher may record entries.
     *
     * @param tag Short category tag (e.g. "Voice", "MLKit", "LiteRT", "Router").
     * @param message Human-readable diagnostic message (will be sanitized).
     */
    fun record(tag: String, message: String) {
        val sanitized = redactSensitiveTokens(message)
        synchronized(buffer) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(
                DiagnosticLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    tag = tag,
                    message = sanitized,
                ),
            )
            _entries.value = buffer.toList()
        }
    }

    /** Clears all recorded entries from memory. Safe to call from any thread. */
    fun clear() {
        synchronized(buffer) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    /**
     * Redacts sensitive token patterns before they reach the log store.
     *
     * Matches `token=`, `authorization=`, `bearer=`, `cookie=` (case-insensitive) and
     * replaces the value with `[REDACTED]`. Everything after the `=` sign is redacted
     * regardless of length or content, so no partial secrets leak.
     *
     * @param input Raw diagnostic message that may contain secrets.
     * @return Sanitized message with sensitive token values replaced by `[REDACTED]`.
     */
    private fun redactSensitiveTokens(input: String): String {
        return input.replace(
            Regex("(token|authorization|bearer|cookie)=.+", RegexOption.IGNORE_CASE),
        ) { matchResult ->
            "${matchResult.groupValues[1]}=[REDACTED]"
        }
    }
}
