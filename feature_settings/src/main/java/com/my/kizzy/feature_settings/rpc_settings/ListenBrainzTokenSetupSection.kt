package com.my.kizzy.feature_settings.rpc_settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.my.kizzy.feature_rpc_base.services.listenbrainz.TokenValidationResult
import com.my.kizzy.feature_settings.rpc_settings.LISTENBRAINZ_PROFILE_URL

/**
 * ListenBrainz token setup card with Custom Tabs launch, clipboard paste, token
 * validation, and verified username display.
 *
 * Uses `collectAsStateWithLifecycle()` so collection pauses when the composable stops,
 * while the ViewModel's background validation keeps running.
 *
 * @param viewModel The [ListenBrainzViewModel] exposing [uiState].
 * @param onTokenSaved Callback invoked when a token is successfully validated.
 * @param modifier Optional modifier.
 */
@Composable
fun ListenBrainzTokenSetupSection(
    viewModel: ListenBrainzViewModel,
    onTokenSaved: (token: String, username: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "ListenBrainz User Token",
            style = MaterialTheme.typography.titleMedium,
        )

        Text(
            text = "Open your ListenBrainz profile in Custom Tabs, copy your User Token, then paste it below.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedButton(
            onClick = { openListenBrainzProfileInCustomTab(context, LISTENBRAINZ_PROFILE_URL) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Open ListenBrainz Profile")
        }

        OutlinedTextField(
            value = uiState.tokenInput,
            onValueChange = viewModel::onTokenChanged,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("User Token") },
            visualTransformation = PasswordVisualTransformation(),
            trailingIcon = {
                TextButton(
                    onClick = {
                        val pasted = clipboardManager.getText()?.text?.trim().orEmpty()
                        if (pasted.isNotEmpty()) {
                            viewModel.onTokenChanged(pasted)
                        }
                    },
                ) {
                    Text("Paste")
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
                text = "Connected as ${uiState.verifiedUsername}",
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
                enabled = uiState.tokenInput.isNotBlank() && !uiState.isValidating,
            ) {
                if (uiState.isValidating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("Verify & Save")
                }
            }
        }
    }
}
