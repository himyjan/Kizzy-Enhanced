package com.himyjan.kizzy.feature_settings.rpc_settings

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction

/**
 * State-based single-line text field for scrobbler settings dialogs.
 *
 * Uses the modern [OutlinedTextField(state = ...)] overload to avoid the deprecated
 * value/onValueChange API. Parent state stays a plain [String] so existing dialog
 * save/cancel logic is unchanged.
 */
@Composable
fun ScrobblerTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    modifier: Modifier = Modifier,
    isPassword: Boolean = false,
) {
    val state: TextFieldState = rememberTextFieldState(initialText = value)

    LaunchedEffect(value) {
        if (state.text.toString() != value) {
            state.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }
            .collect { latest ->
                if (latest != value) onValueChange(latest)
            }
    }

    OutlinedTextField(
        state = state,
        label = { androidx.compose.material3.Text(label) },
        placeholder = { androidx.compose.material3.Text(placeholder) },
        modifier = modifier,
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
    )
}
