/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ProfileWidgetBoardScreen.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_settings.rpc_settings

import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.data.rpc.CustomRpcBoardItem
import com.himyjan.kizzy.data.rpc.widget.WidgetOAuthHelper
import com.himyjan.kizzy.data.rpc.widget.WidgetUpdateResult
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.preference.WidgetConfig
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.BackButton
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import com.himyjan.kizzy.ui.theme.screenTopAppBarColors
import kotlinx.coroutines.CancellationException

/**
 * Screen for managing Discord Custom Profile Widgets.
 *
 * No user-token RPC service is started or stopped here: every update is a Bot-token
 * PATCH issued by [com.himyjan.kizzy.data.rpc.widget.WidgetUpdater].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileWidgetBoardScreen(
    onBackPressed: () -> Unit,
    viewModel: ProfileWidgetBoardViewModel = hiltViewModel(),
    onLaunchOAuth: ((WidgetConfig, (WidgetOAuthHelper.WidgetOAuthResult) -> Unit) -> Unit)? = null,
    onUploadArtwork: ((WidgetConfig, String, Uri) -> Unit)? = null,
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    var showEditor by remember { mutableStateOf(false) }
    var editingConfig by remember { mutableStateOf<WidgetConfig?>(null) }
    var pendingDelete by remember { mutableStateOf<WidgetConfig?>(null) }
    var pendingUpload by remember { mutableStateOf<Pair<WidgetConfig, String>?>(null) }
    val pickArtwork = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        val target = pendingUpload
        if (uri != null && target != null) {
            onUploadArtwork?.invoke(target.first, target.second, uri)
        }
        pendingUpload = null
    }

    // Home-parity drag state. Only the handle starts a drag; switches/buttons stay outside.
    var isDragging by remember { mutableStateOf(false) }
    var draggedId by remember { mutableStateOf<String?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    val rowHeightPx = remember(density) { with(density) { 104.dp.toPx() } }
    val spacingPx = remember(density) { with(density) { 8.dp.toPx() } }
    val itemPitchPx = rowHeightPx + spacingPx
    val swapThresholdPx = itemPitchPx * 0.5f

    LaunchedEffect(viewModel) {
        while (true) {
            kotlinx.coroutines.delay(1_000L)
            viewModel.refreshCooldowns()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            colors = screenTopAppBarColors(),
            title = { Text(text = stringResource(R.string.profile_widget_board)) },
            navigationIcon = { BackButton(onClick = onBackPressed) },
            actions = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.profile_widget_board_master),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Spacer(Modifier.width(6.dp))
                    Switch(
                        checked = state.masterEnabled,
                        onCheckedChange = { enabled -> viewModel.setMasterEnabled(enabled) },
                    )
                }
            },
        )

        if (state.boards.isEmpty()) {
            Text(
                text = stringResource(R.string.profile_widget_board_no_boards),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        } else {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.boards, key = { it.id }) { board ->
                    val selected = board.id == state.selectedBoardId
                    Card(
                        modifier = Modifier
                            .width(168.dp)
                            .clickable { viewModel.selectBoard(board.id) },
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                text = board.label.ifBlank { board.name },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            Text(
                                text = listOfNotNull(
                                    board.details.takeIf { it.isNotBlank() },
                                    board.state.takeIf { it.isNotBlank() },
                                ).joinToString(" • "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (board.isPinned) {
                                Text(
                                    text = stringResource(R.string.profile_widget_board_pinned),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(state.configs, key = { "${it.widgetId}:${it.appId}:${it.userId}" }) { config ->
                val isItemDragging = isDragging && draggedId == config.widgetId
                val index = state.configs.indexOfFirst { it.widgetId == config.widgetId }

                val handleDragDelta: (Float) -> Unit = { deltaY ->
                    if (isDragging && draggedId == config.widgetId) {
                        dragOffsetY += deltaY
                        val currentIndex = index
                        if (currentIndex >= 0) {
                            when {
                                dragOffsetY > swapThresholdPx &&
                                    currentIndex < state.configs.lastIndex -> {
                                    viewModel.reorderWidgets(currentIndex, currentIndex + 1, persist = false)
                                    dragOffsetY -= itemPitchPx
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                dragOffsetY < -swapThresholdPx && currentIndex > 0 -> {
                                    viewModel.reorderWidgets(currentIndex, currentIndex - 1, persist = false)
                                    dragOffsetY += itemPitchPx
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                            }
                        }
                    }
                }

                val finishDrag: () -> Unit = {
                    if (draggedId == config.widgetId || isDragging) {
                        draggedId = null
                        dragOffsetY = 0f
                        isDragging = false
                        viewModel.endReorder()
                    }
                }

                WidgetCard(
                    config = config,
                    isDragging = isItemDragging,
                    dragOffsetY = if (isItemDragging) dragOffsetY else 0f,
                    status = state.statuses[config.widgetId],
                    boards = state.boards,
                    onDragStart = {
                        isDragging = true
                        draggedId = config.widgetId
                        dragOffsetY = 0f
                        viewModel.beginReorder()
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    },
                    onDragDelta = handleDragDelta,
                    onDragEnd = finishDrag,
                    onToggle = { enabled -> viewModel.setWidgetEnabled(config.widgetId, enabled) },
                    onLinkIdentity = { onLaunchOAuth?.invoke(config) { result ->
                        if (result is WidgetOAuthHelper.WidgetOAuthResult.Success) {
                            viewModel.updateIdentity(
                                config.widgetId,
                                result.providerIssuedUserId,
                            )
                        }
                    } },
                    onPushNow = { viewModel.pushNow(config) },
                    onUploadArtwork = if (onUploadArtwork != null) {
                        { slot ->
                            pendingUpload = config to slot
                            pickArtwork.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        }
                    } else {
                        null
                    },
                    onEdit = {
                        editingConfig = config
                        showEditor = true
                    },
                    onDelete = { pendingDelete = config },
                )
            }
        }

        FilledTonalButton(
            onClick = {
                editingConfig = null
                showEditor = true
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(text = stringResource(R.string.profile_widget_board_add))
        }
    }

    if (showEditor) {
        WidgetConfigEditorDialog(
            config = editingConfig ?: viewModel.newDraftConfig(),
            isNew = editingConfig == null,
            boards = state.boards,
            onDismiss = {
                showEditor = false
                editingConfig = null
            },
            onSave = { updated, plainToken, isNewWidget ->
                showEditor = false
                editingConfig = null
                try {
                    if (isNewWidget) {
                        viewModel.saveWidget(updated, plainToken)
                    } else {
                        viewModel.updateConfig(updated)
                        if (plainToken.isNotBlank()) viewModel.rotateToken(updated.widgetId, plainToken)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(LogTags.SETTINGS, "Failed to save widget config: ${e.message}")
                }
            },
        )
    }

    pendingDelete?.let { config ->
        DeleteWidgetDialog(
            config = config,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                viewModel.deleteWidget(config)
                pendingDelete = null
            },
        )
    }
}

@Composable
private fun WidgetCard(
    config: WidgetConfig,
    isDragging: Boolean,
    dragOffsetY: Float,
    status: WidgetStatusUi?,
    boards: List<CustomRpcBoardItem>,
    onDragStart: () -> Unit,
    onDragDelta: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onLinkIdentity: () -> Unit,
    onPushNow: () -> Unit,
    onUploadArtwork: ((String) -> Unit)?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .zIndex(if (isDragging) 2f else 0f)
            .graphicsLayer {
                translationY = if (isDragging) dragOffsetY else 0f
                shadowElevation = if (isDragging) 12f else 0f
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 104.dp)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(40.dp)
                    .pointerInput(config.widgetId) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { onDragStart() },
                            onDragEnd = { onDragEnd() },
                            onDragCancel = { onDragEnd() },
                            onDrag = { change, amount ->
                                change.consume()
                                onDragDelta(amount.y)
                            },
                        )
                    },
            ) {
                Text(
                    text = "☰",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = config.name.ifBlank { config.appId },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(stringResource(R.string.board_field_app_id))
                        append(": ")
                        append(config.appId)
                        append("  •  ")
                        append(stringResource(R.string.board_field_name))
                        append(": ")
                        append(config.userId)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (config.providerIssuedUserId.isNotBlank()) {
                        stringResource(R.string.profile_widget_board_identity_linked)
                    } else {
                        stringResource(R.string.profile_widget_board_identity_missing)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (config.providerIssuedUserId.isNotBlank()) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
                val presetLabel = boards.firstOrNull { it.id == config.boardId }?.label
                if (!presetLabel.isNullOrBlank()) {
                    Text(
                        text = presetLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                StatusBadge(status = status)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Switch(
                    checked = config.enabled,
                    onCheckedChange = onToggle,
                )
                TextButton(onClick = onLinkIdentity) {
                    Text(
                        text = stringResource(R.string.profile_widget_board_link_identity),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                TextButton(onClick = onPushNow) {
                    Text(
                        text = stringResource(R.string.profile_widget_board_push_now),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (onUploadArtwork != null) {
                    TextButton(onClick = { onUploadArtwork("largeImage") }) {
                        Text(
                            text = stringResource(R.string.profile_widget_board_upload_image),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                Row {
                    TextButton(onClick = onEdit) {
                        Text(text = stringResource(R.string.profile_widget_board_edit))
                    }
                    TextButton(onClick = onDelete) {
                        Text(text = stringResource(R.string.profile_widget_board_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: WidgetStatusUi?) {
    if (status == null) return
    val text = when (val result = status.result) {
        is WidgetUpdateResult.Success -> stringResource(R.string.profile_widget_board_status_success)
        is WidgetUpdateResult.RateLimited -> stringResource(R.string.profile_widget_board_status_rate_limited)
        WidgetUpdateResult.Forbidden -> stringResource(R.string.profile_widget_board_status_forbidden)
        WidgetUpdateResult.BadRequest -> stringResource(R.string.profile_widget_board_status_bad_request)
        WidgetUpdateResult.Skipped -> stringResource(R.string.profile_widget_board_status_skipped)
        WidgetUpdateResult.Error -> stringResource(R.string.profile_widget_board_status_error)
        null -> return
    }
    val cooldown = if (status.cooldownMs > 0L) {
        " • " + stringResource(
            R.string.profile_widget_board_status_cooldown,
            (status.cooldownMs / 1000L).coerceAtLeast(0L),
        )
    } else {
        ""
    }
    val color = when (status.result) {
        is WidgetUpdateResult.Success -> MaterialTheme.colorScheme.primary
        WidgetUpdateResult.Skipped -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    Text(
        text = text + cooldown,
        style = MaterialTheme.typography.labelSmall,
        color = color,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("DEPRECATION")
private fun WidgetConfigEditorDialog(
    config: WidgetConfig,
    isNew: Boolean,
    boards: List<CustomRpcBoardItem>,
    onDismiss: () -> Unit,
    onSave: (WidgetConfig, String, Boolean) -> Unit,
) {
    var appId by remember { mutableStateOf(config.appId) }
    var userId by remember { mutableStateOf(config.userId) }
    var identityId by remember { mutableStateOf(config.providerIssuedUserId) }
    var name by remember { mutableStateOf(config.name) }
    var token by remember { mutableStateOf("") }
    var trigger by remember { mutableStateOf(config.trigger) }
    var boardId by remember { mutableStateOf(config.boardId) }
    var isPinned by remember { mutableStateOf(config.isPinned) }
    var enabled by remember { mutableStateOf(config.enabled) }
    var error by remember { mutableStateOf("") }
    val requiresTokenMessage = stringResource(R.string.profile_widget_board_requires_token)

    BackHandler(onBack = onDismiss)
    FrostedAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(
                    if (isNew) R.string.profile_widget_board_add
                    else R.string.profile_widget_board_edit,
                ),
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
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.profile_widget_board_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = appId,
                    onValueChange = { appId = it.trim() },
                    label = { Text(stringResource(R.string.application_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = userId,
                    onValueChange = { userId = it.trim() },
                    label = { Text(stringResource(R.string.profile_widget_board_user_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = identityId,
                    onValueChange = { identityId = it.trim() },
                    label = { Text(stringResource(R.string.profile_widget_board_identity_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text(stringResource(R.string.profile_widget_board_bot_token)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = trigger,
                    onValueChange = { trigger = it.trim() },
                    label = { Text(stringResource(R.string.profile_widget_board_trigger)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = boardId,
                    onValueChange = { boardId = it.trim() },
                    label = { Text(stringResource(R.string.profile_widget_board_linked_preset)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (boards.isNotEmpty()) {
                    Text(
                        text = boards.joinToString { it.label.ifBlank { it.name } },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.profile_widget_board_pinned),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(checked = isPinned, onCheckedChange = { isPinned = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.profile_widget_board_master),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                if (error.isNotBlank()) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (appId.isBlank() || userId.isBlank() || (isNew && token.isBlank())) {
                    error = requiresTokenMessage
                    return@TextButton
                }
                onSave(
                    config.copy(
                        name = name,
                        appId = appId,
                        userId = userId,
                        providerIssuedUserId = identityId,
                        trigger = trigger.ifBlank { "custom" },
                        boardId = boardId,
                        isPinned = isPinned,
                        enabled = enabled,
                    ),
                    token,
                    isNew,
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeleteWidgetDialog(
    config: WidgetConfig,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    FrostedAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.profile_widget_board_delete)) },
        text = {
            Text(
                text = stringResource(
                    R.string.profile_widget_board_delete_confirm,
                    config.appId,
                    config.userId,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(R.string.profile_widget_board_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.cancel))
            }
        },
    )
}
