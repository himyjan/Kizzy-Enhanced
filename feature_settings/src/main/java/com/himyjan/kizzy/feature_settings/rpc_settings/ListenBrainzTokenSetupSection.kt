package com.himyjan.kizzy.feature_settings.rpc_settings

import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Button
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.TokenValidationResult
import com.himyjan.kizzy.resources.R
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * ListenBrainz token setup card with AuthTabIntent launch, clipboard paste, token
 * validation, and verified username display.
 *
 * Uses `collectAsStateWithLifecycle()` so collection pauses when the composable
 * stops, while the ViewModel's background validation keeps running.
 *
 * @param viewModel The [ListenBrainzViewModel] exposing [uiState].
 * @param authTabLauncher Optional ActivityResultLauncher for AuthTabIntent browser
 *   sessions. When null, falls back to a direct CustomTabsIntent launch.
 * @param onTokenSaved Callback invoked when a token is successfully validated.
 * @param modifier Optional modifier.
 */
@Composable
fun ListenBrainzTokenSetupSection(
    viewModel: ListenBrainzViewModel,
    authTabLauncher: ActivityResultLauncher<Intent>? = null,
    onTokenSaved: (token: String, username: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()

    val tokenState = rememberTextFieldState(initialText = uiState.tokenInput)

    // Keep state synced when ViewModel resets or updates tokenInput externally
    LaunchedEffect(uiState.tokenInput) {
        if (tokenState.text.toString() != uiState.tokenInput) {
            tokenState.setTextAndPlaceCursorAtEnd(uiState.tokenInput)
        }
    }

    // Push user edits from TextFieldState back to ViewModel
    LaunchedEffect(tokenState) {
        snapshotFlow { tokenState.text.toString() }
            .distinctUntilChanged()
            .collect { latest ->
                if (latest != uiState.tokenInput) {
                    viewModel.onTokenChanged(latest)
                }
            }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.listenbrainz_setup_title),
            style = MaterialTheme.typography.titleMedium,
        )

        Text(
            text = stringResource(R.string.listenbrainz_setup_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedButton(
            onClick = {
                authTabLauncher?.let { launcher ->
                    openListenBrainzProfile(launcher = launcher, context = context)
                } ?: run {
                    // Fallback when no launcher was provided: launch CustomTabsIntent directly.
                    val customTabsIntent = androidx.browser.customtabs.CustomTabsIntent.Builder()
                        .setShowTitle(true)
                        .setUrlBarHidingEnabled(true)
                        .build()
                    customTabsIntent.launchUrl(context, Uri.parse(LISTENBRAINZ_PROFILE_URL))
                }
            },
        ) {
            Text(stringResource(R.string.open_listenbrainz_profile))
        }

        OutlinedTextField(
            state = tokenState,
            modifier = Modifier.fillMaxWidth(),
            lineLimits = TextFieldLineLimits.SingleLine,
            label = { Text(stringResource(R.string.listenbrainz_user_token)) },
            trailingIcon = {
                TextButton(
                    onClick = {
                        coroutineScope.launch {
                            val clipText = clipboard.getClipEntry()
                                ?.clipData
                                ?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)
                                ?.coerceToText(context)
                                ?.toString()
                                ?.trim()
                                .orEmpty()
                            if (clipText.isNotEmpty()) {
                                tokenState.setTextAndPlaceCursorAtEnd(clipText)
                                viewModel.onTokenChanged(clipText)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.paste))
                }
            },
            isError = uiState.errorMessage != null,
        )

        if (uiState.errorMessage != null) {
            Text(
                text = uiState.errorMessage.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (uiState.verifiedUsername != null) {
            Text(
                text = stringResource(R.string.connected_as, uiState.verifiedUsername ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = { viewModel.submitAndValidateToken(onTokenSaved) },
                enabled = tokenState.text.isNotBlank() && !uiState.isValidating,
            ) {
                if (uiState.isValidating) {
                    CircularWavyProgressIndicator(
                        progress = { Float.NaN },
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Text(stringResource(R.string.verify_and_save))
                }
            }
        }
    }
}
