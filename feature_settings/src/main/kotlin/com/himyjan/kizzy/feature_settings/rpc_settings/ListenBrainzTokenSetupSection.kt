package com.himyjan.kizzy.feature_settings.rpc_settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.browser.customtabs.CustomTabsIntent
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.resources.R
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * ListenBrainz token setup section with browser profile launch, clipboard paste,
 * token validation, and verified username display.
 */
@Composable
fun ListenBrainzTokenSetupSection(
    viewModel: ListenBrainzViewModel,
    // Keep modifier as the first optional parameter for Compose conventions.
    modifier: Modifier = Modifier,
    authTabLauncher: ActivityResultLauncher<Intent>? = null,
    onTokenSaved: (token: String, username: String) -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    val authorizationFailedText = stringResource(R.string.authorization_failed)

    val tokenState = rememberTextFieldState(initialText = uiState.tokenInput)

    LaunchedEffect(uiState.tokenInput) {
        if (tokenState.text.toString() != uiState.tokenInput) {
            tokenState.setTextAndPlaceCursorAtEnd(uiState.tokenInput)
        }
    }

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
                val opened = authTabLauncher?.let { launcher ->
                    openListenBrainzProfile(launcher = launcher, context = context)
                } ?: run {
                    try {
                        val customTabsIntent = CustomTabsIntent.Builder()
                            .setShowTitle(true)
                            .setUrlBarHidingEnabled(true)
                            .build()
                        customTabsIntent.launchUrl(context, LISTENBRAINZ_PROFILE_URL.toUri())
                        true
                    } catch (e: ActivityNotFoundException) {
                        Log.w(LogTags.SETTINGS, "No browser available for ListenBrainz fallback", e)
                        false
                    } catch (e: SecurityException) {
                        Log.w(LogTags.SETTINGS, "Security error opening ListenBrainz fallback", e)
                        false
                    }
                }
                if (!opened) {
                    Toast.makeText(
                        context,
                        authorizationFailedText,
                        Toast.LENGTH_SHORT,
                    ).show()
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

        uiState.errorMessage?.let { error ->
            // The ViewModel has no Context, so it reports an English fallback
            // sentinel; map it to the localized string at the display layer.
            val errorText = if (error == "Token validation failed") {
                stringResource(id = R.string.token_validation_failed)
            } else {
                error
            }
            Text(
                text = errorText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        uiState.verifiedUsername?.let { username ->
            Text(
                text = stringResource(R.string.connected_as, username),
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