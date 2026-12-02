package com.himyjan.kizzy.ui.components

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop

/**
 * Masks every character as an asterisk for display only. The actual [TextFieldState]
 * is never modified, so onValueChange always receives the real password text.
 */
private val PasswordOutputTransformation = OutputTransformation {
    if (length > 0) {
        replace(0, length, "*".repeat(length))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RpcField(
    value: String,
    enabled: Boolean = true,
    trailingIcon: @Composable (() -> Unit)? = null,
    @StringRes label: Int,
    isError: Boolean = false,
    errorMessage: String = "",
    keyboardOptions: KeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
    // When true, mask the input for display only. The real value is never altered,
    // so onValueChange always receives the actual text (critical for passwords).
    password: Boolean = false,
    content: @Composable (() -> Unit) = {},
    onValueChange: (String) -> Unit = {}
) {
    val textFieldState: TextFieldState = rememberTextFieldState(initialText = value)

    // The collector below is keyed on textFieldState only, so it would otherwise keep
    // using the onValueChange lambda from the first composition. That stale lambda
    // captures an old `value`/config and wipes every other field when this field is
    // edited. rememberUpdatedState keeps the callback current without restarting the
    // snapshotFlow (which would re-emit and cause a sync loop).
    val onValueChangeState = rememberUpdatedState(onValueChange)

    // Sync external value changes without re-triggering onValueChange
    LaunchedEffect(value) {
        if (value != textFieldState.text.toString()) {
            textFieldState.setTextAndPlaceCursorAtEnd(value)
        }
    }

    // Emit user/state edits to onValueChange
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }
            .drop(1)
            .distinctUntilChanged()
            .collect { updated ->
                onValueChangeState.value(updated)
            }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(10.dp)
    ) {
        TextField(
            state = textFieldState,
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            keyboardOptions = keyboardOptions,
            outputTransformation = if (password) PasswordOutputTransformation else null,
            label = { Text(stringResource(id = label)) },
            trailingIcon = trailingIcon,
            isError = isError
        )
        AnimatedVisibility(visible = isError) {
            Text(
                text = errorMessage,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.End,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium
            )
        }
        content()
    }
}