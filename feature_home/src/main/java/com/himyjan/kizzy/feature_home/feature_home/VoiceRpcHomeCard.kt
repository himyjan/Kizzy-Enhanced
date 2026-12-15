/*
 *
 * ******************************************************************
 * *  *  * VoiceRpcHomeCard.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R

/**
 * Lightweight, toggleable Home entry card for local-AI voice-to-RPC.
 *
 * Deliberately contains no audio recording, model download, or permission logic: those live in
 * `AssistantScreen` / `VoiceRpcControlCard`. This card only shows the persisted
 * `voice_rpc_enabled` switch and offers a launch action into the Assistant flow.
 *
 * Theme colors are taken explicitly from [MaterialTheme.colorScheme] so the card adapts to
 * light/dark and dynamic color (matching Home's other feature cards), rather than relying on
 * the default `ElevatedCard` tint which can look unthemed on custom wallpapers.
 *
 * @param eligible Whether the device meets local-AI RAM/ABI/storage requirements.
 * @param onOpenAssistant Navigates to `AppRoute.Assistant`.
 * @param modifier Optional [Modifier].
 */
@Composable
fun VoiceRpcHomeCard(
    eligible: Boolean,
    onOpenAssistant: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!eligible) return

    val voiceRpcEnabled by Prefs.voiceRpcEnabledFlow.collectAsStateWithLifecycle(initialValue = false)

    // Explicit theme colors so the card follows the app's color scheme (incl. dynamic color).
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
        colors = androidx.compose.material3.CardDefaults.elevatedCardColors(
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
                            text = "Update Discord RPC config via voice",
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
            }
        }
    }
}
