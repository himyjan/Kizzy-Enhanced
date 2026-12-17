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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R

/**
 * Floating action button on the Home screen that opens the voice-to-RPC popup sheet.
 *
 * Uses [clickable] so taps trigger cleanly on release and adapts container tint to [Prefs.voiceRpcEnabledFlow].
 *
 * @param onVoiceTriggered Invoked when tapped to expand the popup sheet and start a voice turn.
 * @param modifier Optional [Modifier] applied to the floating action button.
 */
@Composable
fun VoiceAssistantFab(
    onVoiceTriggered: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Observe persisted Voice-to-RPC toggle so container/content colors reflect active state.
    val voiceRpcEnabled by Prefs.voiceRpcEnabledFlow.collectAsStateWithLifecycle(initialValue = false)
    val containerColor = if (voiceRpcEnabled) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer
    val contentColor = if (voiceRpcEnabled) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer

    ElevatedCard(
        modifier = modifier
            .size(56.dp)
            .shadow(elevation = 8.dp, shape = CircleShape)
            .clip(CircleShape)
            .clickable(onClick = onVoiceTriggered),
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
                contentDescription = "Open Voice Assistant Sheet",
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
