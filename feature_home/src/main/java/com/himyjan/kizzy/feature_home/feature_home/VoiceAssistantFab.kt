/*
 *
 * ******************************************************************
 * *  *  * VoiceAssistantFab.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature_home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.domain.rpc.VoiceRpcTurnState
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R
import kotlinx.coroutines.launch

/**
 * A floating action button (FAB) for hands-free voice-to-RPC control on the Home screen.
 *
 * Modeled after Jetpacker's ambient assistant pattern: a persistent, tappable entry point
 * that lives at the bottom-right of the screen and opens the voice assistant flow on tap.
 *
 * Design decisions:
 * - **Frosted glass container**: The FAB card uses [FrostedSurface] so it blends into the
 *   background while remaining legible. The backdrop blur and translucent tint make it look
 *   like glass floating over the Home screen content.
 * - **Text area NOT frosted**: The icon and label inside the button use solid colors with
 *   full opacity so they are always crisp and readable, regardless of what is behind the FAB.
 * - **Always visible**: Unlike a sheet that slides in/out, the FAB is always present so users
 *   can start a voice turn with a single tap from anywhere on the Home screen.
 * - **State-aware tint**: When [VoiceRpcUiState.voiceRpcEnabled] is true, the FAB uses the
 *   primary container color; otherwise it uses secondary container. This gives instant visual
 *   feedback about whether voice RPC is active.
 *
 * @param onVoiceTriggered Invoked when the user taps the FAB. Typically starts a voice turn
 *   via [VoiceRpcViewModel.onVoiceRpcTriggered].
 * @param modifier Optional [Modifier] applied to the FAB container.
 */
@Composable
fun VoiceAssistantFab(
    onVoiceTriggered: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val voiceRpcEnabled by Prefs.voiceRpcEnabledFlow.collectAsStateWithLifecycle(
        initialValue = false,
    )

    // Explicit theme colors so the FAB follows light/dark and dynamic color schemes.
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
        modifier = modifier
            .size(56.dp)
            .pointerInput(Unit) {
                // Detect tap gestures on the FAB to trigger voice.
                detectTapGestures(
                    onPress = {
                        onVoiceTriggered()
                    },
                )
            }
            .shadow(elevation = 8.dp, shape = CircleShape),
        shape = CircleShape,
        colors = CardDefaults.elevatedCardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(8.dp)
                .wrapContentSize(Alignment.Center),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_auto_awesome),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = contentColor,
            )
            Spacer(modifier = Modifier.size(4.dp))
            Text(
                text = "Voice",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
            )
        }
    }
}

/**
 * A spacer composable used inside [VoiceAssistantFab] to separate the icon from the label.
 */
@Composable
private fun Spacer(modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Spacer(modifier = modifier)
}
