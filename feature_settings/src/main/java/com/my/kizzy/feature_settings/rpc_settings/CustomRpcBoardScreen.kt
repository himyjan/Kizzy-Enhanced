/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * CustomRpcBoardScreen.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.feature_settings.rpc_settings

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.my.kizzy.data.rpc.CustomRpcBoardItem
import com.my.kizzy.feature_rpc_base.CustomRpcBoardManager
import com.my.kizzy.feature_rpc_base.services.CustomRpcService
import com.my.kizzy.resources.R
import com.my.kizzy.ui.components.BackButton
import kotlinx.coroutines.launch
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomRpcBoardScreen(
    onBackPressed: () -> Unit,
    boardManager: CustomRpcBoardManager = CustomRpcBoardManager.getInstance(LocalContext.current.applicationContext)
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showEditorDialog by remember { mutableStateOf(false) }
    var editingBoard by remember { mutableStateOf<CustomRpcBoardItem?>(null) }

    var boards by remember { mutableStateOf(boardManager.loadBoards()) }
    var activeBoardId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(boardManager) {
        activeBoardId = boardManager.getActiveBoardId()
    }

    fun refreshBoards() {
        boards = boardManager.loadBoards()
    }

    fun startCustomRpcService() {
        val intent = Intent(context, CustomRpcService::class.java).apply {
            putExtra("RPC", "")
        }
        context.startForegroundService(intent)
    }

    fun stopCustomRpcService() {
        context.stopService(Intent(context, CustomRpcService::class.java))
    }

    Column(
        modifier = Modifier.fillMaxSize(),
    ) {
        TopAppBar(
            title = {
                Text(text = stringResource(R.string.custom_rpc_board_open))
            },
            navigationIcon = {
                BackButton(onClick = onBackPressed)
            },
        )

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .padding(
                    start = 8.dp,
                    top = 8.dp,
                    end = 8.dp,
                    bottom = 16.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(boards, key = { it.id }) { board ->
                val isActive = board.id == activeBoardId
                BoardCard(
                    board = board,
                    isActive = isActive,
                    onToggle = {
                        scope.launch {
                            if (isActive) {
                                boardManager.deactivateBoard()
                                activeBoardId = null
                                refreshBoards()
                                stopCustomRpcService()
                            } else {
                                boardManager.activateBoard(board)
                                activeBoardId = board.id
                                refreshBoards()
                                startCustomRpcService()
                            }
                        }
                    },
                    onEdit = {
                        editingBoard = board
                        showEditorDialog = true
                    },
                    onDelete = {
                        scope.launch {
                            boardManager.deleteBoard(board.id)
                            if (board.id == activeBoardId) {
                                activeBoardId = null
                                stopCustomRpcService()
                            }
                            refreshBoards()
                        }
                    },
                    onMoveUp = {
                        scope.launch {
                            boardManager.moveBoard(board.id, -1)
                            refreshBoards()
                        }
                    },
                    onMoveDown = {
                        scope.launch {
                            boardManager.moveBoard(board.id, +1)
                            refreshBoards()
                        }
                    },
                )
            }
        }

        FilledTonalButton(
            onClick = {
                editingBoard = null
                showEditorDialog = true
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 16.dp,
                    top = 8.dp,
                    end = 16.dp,
                    bottom = 16.dp,
                ),
        ) {
            Text(text = stringResource(R.string.custom_rpc_board_add))
        }

        if (showEditorDialog) {
            CustomRpcBoardEditorDialog(
                board = editingBoard,
                onDismiss = {
                    showEditorDialog = false
                    editingBoard = null
                },
                onSave = { board ->
                    scope.launch {
                        if (editingBoard == null) {
                            boardManager.addBoard(board)
                        } else {
                            boardManager.updateBoard(board)
                        }
                        refreshBoards()
                    }
                    showEditorDialog = false
                    editingBoard = null
                },
            )
        }
    }
}

@Composable
private fun BoardCard(
    board: CustomRpcBoardItem,
    isActive: Boolean,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .clickable { onToggle() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = board.label.ifBlank {
                        board.name.ifBlank { stringResource(R.string.custom_rpc_board_label) }
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val desc = buildString {
                    if (board.applicationId.isNotBlank()) append("App ID: ${board.applicationId}  ")
                    if (board.name.isNotBlank()) append("• Name: ${board.name}  ")
                    if (board.songTitle.isNotBlank()) append("• Details: ${board.songTitle}")
                }
                if (desc.isNotBlank()) {
                    Text(
                        text = desc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(modifier = Modifier.size(12.dp))
            Column(
                modifier = Modifier.width(116.dp),
            ) {
                Switch(
                    checked = isActive,
                    onCheckedChange = { onToggle() },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onEdit) {
                        Text(text = stringResource(R.string.custom_rpc_board_edit))
                    }
                    TextButton(onClick = onDelete) {
                        Text(text = stringResource(R.string.custom_rpc_board_delete))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onMoveUp) {
                        Text(text = "▲")
                    }
                    TextButton(onClick = onMoveDown) {
                        Text(text = "▼")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomRpcBoardEditorDialog(
    board: CustomRpcBoardItem?,
    onDismiss: () -> Unit,
    onSave: (CustomRpcBoardItem) -> Unit,
) {
    var activityTypeError by remember { mutableStateOf("") }
    val invalidTypeError = stringResource(R.string.custom_rpc_board_activity_type_invalid)
    val notRichPresenceError = stringResource(R.string.custom_rpc_board_activity_type_not_rich_presence)

    val id by remember(board) { mutableStateOf(board?.id ?: UUID.randomUUID().toString()) }
    val labelState = rememberTextFieldState(initialText = board?.label ?: "")
    val applicationIdState = rememberTextFieldState(initialText = board?.applicationId ?: "")
    val activityTypeState = rememberTextFieldState(initialText = board?.activityType?.toString() ?: "0")
    val nameState = rememberTextFieldState(initialText = board?.name ?: "")
    val detailsState = rememberTextFieldState(initialText = board?.songTitle ?: "")
    val stateFieldState = rememberTextFieldState(initialText = board?.artistName ?: "")
    val largeImageState = rememberTextFieldState(initialText = board?.largeImage ?: "")
    val smallImageState = rememberTextFieldState(initialText = board?.smallImage ?: "")
    val largeTextState = rememberTextFieldState(initialText = board?.albumName ?: "")
    val smallTextState = rememberTextFieldState(initialText = board?.playbackStatusText ?: "")
    val button1LabelState = rememberTextFieldState(initialText = board?.button1Label ?: "")
    val button1UrlState = rememberTextFieldState(initialText = board?.button1Url ?: "")
    val button2LabelState = rememberTextFieldState(initialText = board?.button2Label ?: "")
    val button2UrlState = rememberTextFieldState(initialText = board?.button2Url ?: "")
    val timestampModeState = rememberTextFieldState(initialText = board?.timestampMode ?: "NONE")
    val customStartMsState = rememberTextFieldState(initialText = board?.customStartMs?.toString() ?: "")

    LaunchedEffect(activityTypeState) {
        var previousText = activityTypeState.text.toString()
        androidx.compose.runtime.snapshotFlow { activityTypeState.text.toString() }
            .collect { currentText ->
                if (currentText != previousText) {
                    previousText = currentText
                    activityTypeError = ""
                }
            }
    }

    BackHandler(onBack = onDismiss)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (board == null) {
                    stringResource(R.string.custom_rpc_board_add)
                } else {
                    stringResource(R.string.custom_rpc_board_edit)
                }
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Spacer(modifier = Modifier.height(4.dp))
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_label), state = labelState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_application_id), state = applicationIdState)
                TextFieldRow(
                    label = stringResource(R.string.custom_rpc_board_activity_type),
                    state = activityTypeState,
                )
                if (activityTypeError.isNotEmpty()) {
                    Text(
                        text = activityTypeError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_name), state = nameState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_details), state = detailsState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_state), state = stateFieldState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_large_image), state = largeImageState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_small_image), state = smallImageState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_large_text), state = largeTextState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_small_text), state = smallTextState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_button1_label), state = button1LabelState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_button1_url), state = button1UrlState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_button2_label), state = button2LabelState)
                TextFieldRow(label = stringResource(R.string.custom_rpc_board_button2_url), state = button2UrlState)
                TextFieldRow(label = "Timestamp Mode", state = timestampModeState)
                TextFieldRow(label = "Custom Start (ms)", state = customStartMsState)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val activityTypeText = activityTypeState.text.toString()
                val parsed = activityTypeText.toIntOrNull()
                val valid = when (parsed) {
                    null -> {
                        activityTypeError = invalidTypeError
                        false
                    }
                    0, 1, 2, 3, 5 -> true
                    4, 6 -> {
                        activityTypeError = notRichPresenceError
                        false
                    }
                    else -> {
                        activityTypeError = invalidTypeError
                        false
                    }
                }
                if (!valid) return@TextButton
                activityTypeError = ""
                onSave(
                    CustomRpcBoardItem(
                        id = id,
                        label = labelState.text.toString(),
                        applicationId = applicationIdState.text.toString(),
                        activityType = parsed ?: 0,
                        name = nameState.text.toString(),
                        songTitle = detailsState.text.toString(),
                        artistName = stateFieldState.text.toString(),
                        largeImage = largeImageState.text.toString(),
                        smallImage = smallImageState.text.toString(),
                        albumName = largeTextState.text.toString(),
                        playbackStatusText = smallTextState.text.toString(),
                        button1Label = button1LabelState.text.toString(),
                        button1Url = button1UrlState.text.toString(),
                        button2Label = button2LabelState.text.toString(),
                        button2Url = button2UrlState.text.toString(),
                        timestampMode = timestampModeState.text.toString(),
                        customStartMs = customStartMsState.text.toString().toLongOrNull(),
                    )
                )
            }) {
                Text(text = stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun TextFieldRow(
    label: String,
    state: androidx.compose.foundation.text.input.TextFieldState,
) {
    OutlinedTextField(
        state = state,
        label = { Text(text = label) },
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = Modifier.fillMaxWidth(),
    )
}