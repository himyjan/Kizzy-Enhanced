/*
 *
 * ******************************************************************
 * *  *  * VoiceRpcHomeCard.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature_home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.domain.rpc.VoiceRpcTurnState
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R

/**
 * Home card for voice-to-RPC showing persisted toggle state, live [VoiceRpcTurnState]
 * status text, and a button to launch the assistant flow.
 *
 * @param eligible Whether the device meets local-AI hardware/runtime requirements.
 * @param turnState Active voice-to-RPC turn state emitted by the router, or null when idle.
 * @param onOpenAssistant Invoked when the user taps to open the voice assistant.
 * @param onViewDiagnosticLogs Invoked when the user taps to view diagnostic logs.
 * @param modifier Optional [Modifier] applied to the card.
 */
@Composable
fun VoiceRpcHomeCard(
    eligible: Boolean,
    turnState: VoiceRpcTurnState? = null,
    onOpenAssistant: () -> Unit = {},
    onViewDiagnosticLogs: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (!eligible) return

    val voiceRpcEnabled by Prefs.voiceRpcEnabledFlow.collectAsStateWithLifecycle(initialValue = false)

    // Map active turn states to concise status text and fall back to idle copy.
    val subtitleText: String = when (turnState) {
        VoiceRpcTurnState.Listening -> "Listening for voice command..."
        is VoiceRpcTurnState.DownloadingModel -> "Downloading model (${turnState.bytesDownloaded / (1024 * 1024)} MB)..."
        is VoiceRpcTurnState.Transcribing -> "Heard: ${turnState.partialText}"
        is VoiceRpcTurnState.ExecutingTool -> "Running ${turnState.toolName}..."
        is VoiceRpcTurnState.StreamingResponse -> turnState.partialReply
        is VoiceRpcTurnState.Completed -> turnState.reply.ifBlank {
            "Updated from: ${turnState.transcript}"
        }
        is VoiceRpcTurnState.Failed -> turnState.reason
        null -> "Update Discord RPC config via voice"
    }

    // Explicit theme colors so the card follows light/dark and dynamic color schemes.
    val containerColor = if (voiceRpcEnabled) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (voiceRpcEnabled) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    ElevatedCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(containerColor)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_auto_awesome),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column {
                        Text(
                            text = "Voice to RPC",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                        )
                        Text(
                            text = subtitleText,
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor.copy(alpha = 0.8f),
                        )
                    }
                }
                Switch(
                    checked = voiceRpcEnabled,
                    onCheckedChange = { enabled ->
                        Prefs[Prefs.VOICE_RPC_ENABLED] = enabled
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.primary,
                        checkedTrackColor = MaterialTheme.colorScheme.primaryContainer,
                    ),
                )
            }

            if (voiceRpcEnabled) {
                TextButton(onClick = onOpenAssistant) {
                    Text(
                        "Open Voice Assistant",
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                TextButton(onClick = onViewDiagnosticLogs) {
                    Text(
                        "View Diagnostic Logs",
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}
