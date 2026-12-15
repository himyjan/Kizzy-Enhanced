/*
 *
 * ******************************************************************
 * *  *  * DiagnosticLogPage.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature_home

import android.content.ClipData
import android.content.Context
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.domain.rpc.DiagnosticLogEntry
import com.himyjan.kizzy.domain.rpc.DiagnosticLogStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Read-only diagnostic Log Page showing recent voice, AI routing, and RPC events.
 *
 * This page is strictly **read-only**: no "fix / reset / reconnect / run model" actions
 * exist here. It exists solely for observability during hands-free voice-to-RPC
 * development and troubleshooting. All entries shown are already sanitized by
 * [DiagnosticLogStore.redactSensitiveTokens] on write, so no Discord tokens, OAuth
 * credentials, or session cookies are ever displayed or copied.
 *
 * The page is intended to be embedded inside [VoiceRpcHomeCardHost] and toggled via
 * the "View Diagnostic Logs" button on the voice card. It can also be reached
 * independently via the [AppRoute.LogsScreen] navigation entry (which uses the fuller
 * [com.himyjan.kizzy.feature_logs.LogScreen] in the :feature_logs module); this
 * [DiagnosticLogPage] is the lightweight, voice-specific variant.
 *
 * @param logStore Hilt-injected bounded diagnostic log store.
 * @param modifier Optional [Modifier] applied to the root column.
 */
@Composable
fun DiagnosticLogPage(
    logStore: DiagnosticLogStore,
    modifier: Modifier = Modifier,
) {
    val logs by logStore.entries.collectAsState()
    val context = LocalContext.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Diagnostic Logs (${logs.size})",
                style = MaterialTheme.typography.titleMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val text = logs.joinToString("\n") { entry ->
                            "${entry.timestampMs} [${entry.tag}] ${entry.message}"
                        }
                        val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboardManager.setPrimaryClip(android.content.ClipData.newPlainText("Diagnostic Logs", text))
                    },
                    enabled = logs.isNotEmpty(),
                ) {
                    Text("Copy")
                }
                Button(
                    onClick = { logStore.clear() },
                    enabled = logs.isNotEmpty(),
                ) {
                    Text("Clear")
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Newest entries first so the most recent diagnostic event is visible at top.
            items(logs.asReversed()) { entry ->
                Text(
                    text = "[${entry.tag}] ${entry.message}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/**
 * Hilt-injected ViewModel for the diagnostic log page.
 *
 * Exposes the [DiagnosticLogStore] entries as a [StateFlow] and a convenience
 * [record] function so callers can append diagnostic entries from any layer.
 *
 * @param logStore Hilt-injected bounded diagnostic log store.
 */
@Singleton
class DiagnosticLogViewModel @Inject constructor(
    val logStore: DiagnosticLogStore,
) {
    /** Emits the current snapshot of buffered diagnostic entries. */
    val entries: StateFlow<List<DiagnosticLogEntry>> = logStore.entries

    /** Records a diagnostic entry. Delegates to [DiagnosticLogStore.record]. */
    fun record(tag: String, message: String) {
        logStore.record(tag, message)
    }

    /** Clears all recorded entries from memory. Delegates to [DiagnosticLogStore.clear]. */
    fun clear() {
        logStore.clear()
    }
}
