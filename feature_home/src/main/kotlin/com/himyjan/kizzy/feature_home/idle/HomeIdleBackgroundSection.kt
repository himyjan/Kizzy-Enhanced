package com.himyjan.kizzy.feature_home.idle

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.domain.idle.FullIdleUiState
import com.himyjan.kizzy.resources.R

/**
 * Home card for Full Idle. Kept stateless: all flags come from [FullIdleUiState] and all
 * transitions are reported through callbacks to the ViewModel.
 */
@Composable
fun HomeIdleBackgroundSection(
    state: FullIdleUiState,
    onRequestToggle: (Boolean) -> Unit,
    onConfirmHardIdle: () -> Unit,
    onDismissDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor by animateColorAsState(
        targetValue = if (state.isFullIdle) {
            MaterialTheme.colorScheme.surfaceContainerHighest
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
        label = "home_full_idle_color",
    )

    val toggleDescription = stringResource(R.string.home_full_idle_toggle_desc)
    val title = stringResource(
        if (state.isFullIdle) R.string.home_full_idle_paused else R.string.home_full_idle_active,
    )
    val description = if (state.isFullIdle) {
        stringResource(R.string.home_full_idle_paused_desc)
    } else {
        stringResource(
            R.string.home_full_idle_active_desc,
            state.activeServiceCount,
            state.queuedWorkCount,
        )
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        tonalElevation = if (state.isFullIdle) 0.dp else 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = !state.isFullIdle,
                onCheckedChange = { active -> onRequestToggle(!active) },
                modifier = Modifier.semantics { contentDescription = toggleDescription },
            )
        }
    }

    if (state.showConfirmDialog) {
        AlertDialog(
            onDismissRequest = onDismissDialog,
            title = { Text(stringResource(R.string.home_full_idle_confirm_title)) },
            text = { Text(stringResource(R.string.home_full_idle_confirm_text)) },
            confirmButton = {
                TextButton(onClick = onConfirmHardIdle) {
                    Text(stringResource(R.string.home_full_idle_confirm_accept))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDialog) {
                    Text(stringResource(R.string.home_full_idle_confirm_dismiss))
                }
            },
        )
    }
}
