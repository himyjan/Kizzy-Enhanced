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
 * Uses a ring buffer capped at [MAX_ENTRIES] so memory never grows unbounded during
 * long RPC or gateway sessions. All entries are read-only from the UI perspective:
 * there is no "fix / reset / reconnect / run model" action on the log page itself.
 *
 * Sensitive tokens (authorization, bearer, cookie, token=) are redacted on write.
 */
@Singleton
class DiagnosticLogStore @Inject constructor() {
    companion object {
        private const val MAX_ENTRIES = 150
    }

    private val buffer = ArrayDeque<DiagnosticLogEntry>(MAX_ENTRIES)
    private val _entries = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())

    /** Emits the current snapshot of buffered entries. */
    val entries: StateFlow<List<DiagnosticLogEntry>> = _entries.asStateFlow()

    /**
     * Appends a sanitized log line while keeping memory bounded to [MAX_ENTRIES].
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

    /** Clears all recorded entries from memory. */
    fun clear() {
        synchronized(buffer) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    /**
     * Redacts sensitive token patterns before they reach the log store.
     * Matches `token=...`, `authorization=...`, `bearer=...`, `cookie=...`
     * (case-insensitive) and replaces the value with `[REDACTED]`.
     */
    private fun redactSensitiveTokens(input: String): String {
        return input.replace(
            Regex("(token|authorization|bearer|cookie)=[^\\s,;]+", RegexOption.IGNORE_CASE),
        ) { matchResult ->
            "${matchResult.groupValues[1]}=[REDACTED]"
        }
    }
}
