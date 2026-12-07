package com.himyjan.kizzy.feature_settings.rpc_settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.resources.R

private class TrimmedSingleLineTokenTransformation : InputTransformation {
    override fun TextFieldBuffer.transformInput() {
        val raw = asCharSequence().toString()
        val cleaned = raw.replace("\n", "").replace("\r", "")
        if (cleaned != raw) {
            replace(0, length, cleaned)
        }
    }
}

/**
 * LEGACY / ADVANCED credential entry (kept intentionally per product requirement).
 *
 * Best practice: this is NOT OAuth2 — it accepts a raw Discord account token, which grants
 * full account access and is prohibited for automation by Discord's Terms of Service. The
 * UI states this explicitly; the standard least-privilege path is DiscordOAuth2Auth.authorize().
 */
@Composable
fun DiscordUserLoginDialog(
    token: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val tokenState = rememberTextFieldState(initialText = token)

    LaunchedEffect(token) {
        if (token != tokenState.text.toString()) {
            tokenState.setTextAndPlaceCursorAtEnd(token)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.advanced_account_token_login)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    state = tokenState,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(text = stringResource(R.string.paste_account_token)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    inputTransformation = TrimmedSingleLineTokenTransformation(),
                )
                Text(text = stringResource(R.string.account_token_warning))
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(tokenState.text.toString().trim()) }) {
                Text(text = stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
    )
}