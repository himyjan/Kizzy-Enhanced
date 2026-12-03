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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularWavyProgressIndicator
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.TokenValidationResult
import com.himyjan.kizzy.resources.R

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
    val clipboardManager = LocalClipboardManager.current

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
            value = uiState.tokenInput,
            onValueChange = viewModel::onTokenChanged,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text(stringResource(R.string.listenbrainz_user_token)) },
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
                enabled = uiState.tokenInput.isNotBlank() && !uiState.isValidating,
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
