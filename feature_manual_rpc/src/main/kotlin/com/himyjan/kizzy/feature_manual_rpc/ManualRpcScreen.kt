package com.himyjan.kizzy.feature_manual_rpc

import com.himyjan.kizzy.ui.theme.screenTopAppBarColors

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.ui.components.RpcField
import com.himyjan.kizzy.ui.components.RpcFieldWithCompletions
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.data.rpc.TemplateKeys
import com.himyjan.kizzy.data.utils.uriToFile
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.handleGamesImportResult
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.toGamesJson
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_MANUAL
import com.himyjan.kizzy.preference.displayLabel
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.BackButton
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import com.himyjan.kizzy.ui.components.SettingItem
import com.himyjan.kizzy.ui.components.Subtitle
import com.himyjan.kizzy.ui.components.SwitchBar
import com.himyjan.kizzy.ui.components.preference.PreferenceSwitch
import com.himyjan.kizzy.ui.components.preference.PreferencesHint
import com.himyjan.kizzy.ui.theme.KizzyTheme
import java.io.File
import kotlinx.coroutines.launch
import com.himyjan.kizzy.feature_manual_rpc.components.ImagePicker
import com.himyjan.kizzy.feature_custom_rpc.components.DateTimePickerDialog


/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ManualRpcScreen.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ManualRpcScreen.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ManualRpcScreen.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */



private val completions = listOf(
    TemplateKeys.MEDIA_TITLE to R.string.completion_media_title,
    TemplateKeys.MEDIA_ARTIST to R.string.completion_media_artist,
    TemplateKeys.MEDIA_AUTHOR to R.string.completion_media_author,
    TemplateKeys.MEDIA_ALBUM to R.string.completion_media_album,
    TemplateKeys.MEDIA_ALBUM_ARTIST to R.string.completion_media_album_artist,
    TemplateKeys.MEDIA_DURATION to R.string.completion_media_duration,
    TemplateKeys.MEDIA_WRITER to R.string.completion_media_writer,
    TemplateKeys.MEDIA_COMPOSER to R.string.completion_media_composer,
    TemplateKeys.BATTERY to R.string.completion_battery,
    TemplateKeys.PLAYBACK to R.string.completion_playback,
    TemplateKeys.APP_NAME to R.string.completion_app_name_short,
)

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("DEPRECATION")
@Composable
fun ManualRpcScreen(
    onBackPressed: () -> Unit,
    state: UiState,
    hasUsageAccess: Boolean,
    hasNotificationAccess: Boolean,
    enableUsageAccess: Boolean = false,
    navigateToAppSelection: () -> Unit,
    onEvent: (UiEvent) -> Unit,
) {
    val context = LocalContext.current
    val targetInstanceId = state.instanceId ?: RPC_INSTANCE_MANUAL
    val rpcManager = remember(context) { RpcManager.getInstance(context) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(rpcManager) {
        rpcManager.refreshFromServices()
    }

    val activeInstances by rpcManager.activeInstances.collectAsState()
    // Per-instance config map: never use currentPresenceConfig here — it prioritises
    // the built-in and would copy the wrong instance's presence on a clone screen.
    val presenceConfigs by rpcManager.presenceConfigs.collectAsState()
    val selfConfig = presenceConfigs[targetInstanceId]
    val manualRpcRunning = targetInstanceId in activeInstances

    val defaultTitle = stringResource(id = R.string.manual_rpc)
    val screenTitle = remember(targetInstanceId, defaultTitle) {
        Prefs.getHomeRpcInstances().firstOrNull { it.id == targetInstanceId }?.displayLabel(context) ?: defaultTitle
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        rememberTopAppBarState(),
        canScroll = { true }
    )

    // Scaffold with Edge-to-Edge layout, top bar, nested scroll, and safe padding values.
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                colors = screenTopAppBarColors(),
                title = {
                    Text(
                        text = screenTitle,
                        style = MaterialTheme.typography.headlineMedium,
                    )
                },
                navigationIcon = { BackButton { onBackPressed() } },
                scrollBehavior = scrollBehavior
            )
        }
    ) { paddingValues ->
        Column(modifier = Modifier.padding(paddingValues)) {
            if (enableUsageAccess) {
                AnimatedVisibility(visible = !hasUsageAccess) {
                    PreferencesHint(
                        title = stringResource(id = R.string.usage_access),
                        description = stringResource(id = R.string.usage_access_desc),
                        icon = ImageVector.vectorResource(R.drawable.ic_apps_outage),
                    ) {
                        if (!hasUsageAccess) {
                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        }
                    }
                }
            }

            AnimatedVisibility(visible = !hasNotificationAccess) {
                PreferencesHint(
                    title = stringResource(id = R.string.permission_required),
                    description = stringResource(id = R.string.request_for_notification_access),
                    icon = ImageVector.vectorResource(R.drawable.ic_warning),
                ) {
                    if (!hasNotificationAccess) {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }
                }
            }

            SwitchBar(
                title = stringResource(id = R.string.enable_manual_rpc),
                isChecked = manualRpcRunning,
                enabled = enableUsageAccess && hasUsageAccess && hasNotificationAccess,
            ) {
                val targetEnabled = !manualRpcRunning
                scope.launch {
                    if (targetEnabled) {
                        val inst = Prefs.getHomeRpcInstances().firstOrNull { it.id == targetInstanceId }
                        val oauthIndex = inst?.oauthIndex?.takeIf { it > 0 } ?: 3
                        rpcManager.switchToInstance(
                            instanceId = targetInstanceId,
                            rpcType = RpcType.ManualRpc,
                            oauthIndex = oauthIndex,
                        )
                    } else {
                        rpcManager.stopInstance(targetInstanceId, RpcType.ManualRpc)
                    }
                }
            }

            // Bulk actions are STRICTLY instance-scoped: the ViewModel writes scoped
            // prefs and restarts only targetInstanceId, so sibling clones are untouched.
            val gameToast = stringResource(R.string.manual_game_preset_applied)
            val fillToast = stringResource(R.string.manual_overrides_filled)
            val clearToast = stringResource(R.string.manual_overrides_cleared)
            val noPresenceToast = stringResource(R.string.manual_no_presence_for_instance)
            val gamesExportedToast = stringResource(R.string.console_games_exported)
            // Configuration-aware resources: callbacks launched later must not read
            // localized strings through LocalContext.current (stale after a locale change).
            val resources = LocalResources.current

            var showGamesImportDialog by remember { mutableStateOf(false) }
            var showGamesExportDialog by remember { mutableStateOf(false) }
            var gamesForExport by remember { mutableStateOf(state.gamePresets) }
            LaunchedEffect(state.gamePresets) {
                gamesForExport = state.gamePresets
            }

            val gamesImportLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.GetContent()
            ) { uri ->
                context.handleGamesImportResult(uri) { imported ->
                    onEvent(UiEvent.GamesImported(imported))
                    Toast.makeText(
                        context,
                        resources.getString(R.string.console_games_imported, imported.size),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }

            val gamesFileName = stringResource(R.string.console_games_file_name)
            val gamesExportLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.CreateDocument("application/json")
            ) { uri ->
                uri?.let {
                    context.contentResolver.openOutputStream(it, "wt")?.use { out ->
                        out.write(gamesForExport.toGamesJson().toByteArray())
                    }
                    Toast.makeText(
                        context,
                        gamesExportedToast,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                TextButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onEvent(UiEvent.TriggerGamePresetDialog) },
                ) {
                    Text(
                        text = stringResource(R.string.manual_select_game_preset),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = { showGamesImportDialog = true }
                    ) {
                        Text(
                            text = stringResource(R.string.console_import_games),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = { showGamesExportDialog = true }
                    ) {
                        Text(
                            text = stringResource(R.string.console_export_games),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
                TextButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val config = selfConfig
                        if (config != null) {
                            onEvent(UiEvent.ApplyCurrentPresenceToOverrides(config))
                            Toast.makeText(context, fillToast, Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, noPresenceToast, Toast.LENGTH_SHORT).show()
                        }
                    },
                ) {
                    Text(
                        text = stringResource(R.string.manual_fill_overrides_from_presence),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                TextButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        onEvent(UiEvent.ClearAllOverrides)
                        Toast.makeText(context, clearToast, Toast.LENGTH_SHORT).show()
                    },
                ) {
                    Text(
                        text = stringResource(R.string.manual_clear_overrides),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            if (state.showGamePresetDialog) {
                // Search + icon list are local dialog UI only. Selecting a game writes
                // scoped prefs for targetInstanceId through the ViewModel.
                var gameQuery by remember { mutableStateOf("") }
                val visibleGames = remember(gameQuery, state.gamePresets) {
                    if (gameQuery.isBlank()) {
                        state.gamePresets
                    } else {
                        state.gamePresets.filter { it.game_title.contains(gameQuery, ignoreCase = true) }
                    }
                }
                FrostedAlertDialog(
                    onDismissRequest = { onEvent(UiEvent.TriggerGamePresetDialog) },
                    title = { Text(stringResource(R.string.manual_select_game_preset)) },
                    text = {
                        Column {
                            OutlinedTextField(
                                value = gameQuery,
                                onValueChange = { gameQuery = it },
                                label = { Text(stringResource(R.string.manual_search_games)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(modifier = Modifier.padding(vertical = 4.dp))
                            when {
                                state.gamePresetsLoading -> {
                                    Text(stringResource(R.string.manual_games_loading))
                                }
                                state.gamePresets.isEmpty() -> {
                                    Text(stringResource(R.string.manual_no_games))
                                }
                                visibleGames.isEmpty() -> {
                                    Text(stringResource(R.string.manual_no_games_match))
                                }
                                else -> {
                                    LazyColumn {
                                        items(visibleGames.size) { index ->
                                            val game = visibleGames[index]
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        onEvent(UiEvent.ApplyGamePreset(game))
                                                        Toast.makeText(
                                                            context,
                                                            gameToast,
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                    }
                                                    .padding(12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                val iconUrl = game.large_image?.takeIf { it.isNotBlank() }
                                                    ?: game.small_image.takeIf { it.isNotBlank() }
                                                if (iconUrl != null) {
                                                    AsyncImage(
                                                        model = iconUrl,
                                                        contentDescription = null,
                                                        modifier = Modifier
                                                            .size(40.dp)
                                                            .padding(end = 12.dp),
                                                    )
                                                }
                                                Text(
                                                    text = game.game_title,
                                                    style = MaterialTheme.typography.bodyLarge,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { onEvent(UiEvent.TriggerGamePresetDialog) }) {
                            Text(stringResource(android.R.string.cancel))
                        }
                    },
                )
            }

            if (showGamesImportDialog) {
                FrostedAlertDialog(
                    onDismissRequest = { showGamesImportDialog = false },
                    confirmButton = {},
                    title = { Text(text = stringResource(R.string.select_a_games_file)) },
                    text = {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .padding(horizontal = 16.dp)
                        ) {
                            TextButton(
                                onClick = {
                                    showGamesImportDialog = false
                                    gamesImportLauncher.launch("application/json")
                                }
                            ) {
                                Text(text = stringResource(R.string.browse_files))
                            }
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showGamesImportDialog = false }) {
                            Text(text = stringResource(R.string.cancel))
                        }
                    }
                )
            }

            if (showGamesExportDialog) {
                FrostedAlertDialog(
                    onDismissRequest = { showGamesExportDialog = false },
                    confirmButton = {
                        OutlinedButton(
                            onClick = {
                                showGamesExportDialog = false
                                gamesExportLauncher.launch(gamesFileName)
                            }
                        ) {
                            Text(text = stringResource(R.string.save))
                        }
                    },
                    title = { Text(text = stringResource(R.string.console_export_games)) },
                    text = {
                        Text(
                            text = stringResource(R.string.console_games_exported_desc, state.gamePresets.size)
                        )
                    },
                    dismissButton = {
                        TextButton(onClick = { showGamesExportDialog = false }) {
                            Text(text = stringResource(R.string.cancel))
                        }
                    }
                )
            }

            LazyColumn {
                item {
                    ManualRpcPreview(state = state)
                }

                item {
                    Subtitle(text = stringResource(R.string.general_settings))
                }


                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.enable_media_rpc),
                        description = stringResource(R.string.manual_rpc_detect_media),
                        isChecked = state.isMediaRpcPartEnabled,
                        onClick = {
                            onEvent(UiEvent.ToggleMediaRpcPart(!state.isMediaRpcPartEnabled))
                        },
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_media_rpc),
                                modifier = Modifier
                                    .padding(start = 8.dp, end = 16.dp)
                                    .size(24.dp),
                                contentDescription = null
                            )
                        },
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.auto_detect_activity_type),
                        description = stringResource(R.string.auto_detect_activity_type_desc),
                        isChecked = state.isAutoActivityTypeEnabled,
                        onClick = {
                            onEvent(UiEvent.ToggleAutoActivityType(!state.isAutoActivityTypeEnabled))
                        },
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_apps),
                                modifier = Modifier
                                    .padding(start = 8.dp, end = 16.dp)
                                    .size(24.dp),
                                contentDescription = null
                            )
                        },
                    )
                }

                item {
                    SettingItem(
                        title = stringResource(R.string.app_preferences),
                        description = stringResource(R.string.app_preferences_desc),
                        icon = ImageVector.vectorResource(R.drawable.ic_app_settings_alt)
                    ) {
                        navigateToAppSelection()
                    }
                }

                item {
                    Subtitle(text = stringResource(R.string.media_rpc))
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.enable_artist_name),
                        description = stringResource(R.string.manual_rpc_detect_artist),
                        isChecked = state.showArtistName,
                        onClick = {
                            onEvent(UiEvent.ToggleShowArtistName(!state.showArtistName))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.enable_album_name),
                        description = stringResource(R.string.manual_rpc_detect_album),
                        isChecked = state.showAlbumName,
                        onClick = {
                            onEvent(UiEvent.ToggleShowAlbumName(!state.showAlbumName))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_album),
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.show_cover_art),
                        description = stringResource(R.string.show_cover_art_desc),
                        isChecked = state.showCoverArt,
                        onClick = {
                            onEvent(UiEvent.ToggleShowCoverArt(!state.showCoverArt))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_image),
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.show_app_icon),
                        isChecked = state.showAppIcon,
                        onClick = {
                            onEvent(UiEvent.ToggleShowAppIcon(!state.showAppIcon))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_apps),
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.show_channel_icon),
                        description = stringResource(R.string.show_channel_icon_desc),
                        isChecked = state.showChannelIcon,
                        onClick = {
                            onEvent(UiEvent.ToggleShowChannelIcon(!state.showChannelIcon))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_account_circle),
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.show_lyrics),
                        description = stringResource(R.string.show_lyrics_desc),
                        isChecked = state.showLyrics,
                        onClick = {
                            onEvent(UiEvent.ToggleShowLyrics(!state.showLyrics))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                    )
                }


                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.enable_timestamps),
                        isChecked = state.enableTimestamps,
                        onClick = {
                            onEvent(UiEvent.ToggleEnableTimestamps(!state.enableTimestamps))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_timer)
                    )
                }

                if (state.enableTimestamps) {
                    item {
                        val tsIcon = if (state.timestampModeExpanded)
                            ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up)
                        else
                            ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)

                        val tsModes = linkedMapOf(
                            stringResource(R.string.timestamp_mode_default) to "default",
                            stringResource(R.string.timestamp_mode_current) to "current",
                            stringResource(R.string.timestamp_mode_custom) to "custom",
                        )
                        val tsLabel = tsModes.entries
                            .firstOrNull { it.value == state.timestampMode }?.key ?: state.timestampMode

                        RpcField(
                            value = tsLabel,
                            label = R.string.timestamp_mode,
                            trailingIcon = {
                                Icon(
                                    imageVector = tsIcon,
                                    contentDescription = null,
                                    modifier = Modifier.clickable {
                                        onEvent(UiEvent.TriggerTimestampModeDropDownMenu)
                                    }
                                )
                            },
                            content = {
                                DropdownMenu(
                                    expanded = state.timestampModeExpanded,
                                    onDismissRequest = {
                                        onEvent(UiEvent.TriggerTimestampModeDropDownMenu)
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    tsModes.forEach { (label, value) ->
                                        DropdownMenuItem(
                                            text = { Text(text = label) },
                                            onClick = { onEvent(UiEvent.SetTimestampMode(value)) },
                                        )
                                    }
                                }
                            }
                        )
                    }

                    if (state.timestampMode == "custom") {
                        item {
                            RpcField(
                                value = state.customTimestampStart,
                                label = R.string.start_timestamp_ms,
                                trailingIcon = {
                                    Icon(
                                        imageVector = ImageVector.vectorResource(R.drawable.ic_edit_calendar),
                                        contentDescription = null,
                                        modifier = Modifier.clickable {
                                            onEvent(UiEvent.TriggerStartDateTimePickerDialog)
                                        })
                                },
                                content = {
                                    if (state.showStartDateTimePickerDialog) {
                                        DateTimePickerDialog(
                                            selectedDate = state.customTimestampStart.toLongOrNull(),
                                            onDismiss = { onEvent(UiEvent.TriggerStartDateTimePickerDialog) }
                                        ) {
                                            onEvent(
                                                UiEvent.SetCustomTimestampStart(it.toString())
                                            )
                                        }
                                    }
                                },
                                onValueChange = { onEvent(UiEvent.SetCustomTimestampStart(it)) }
                            )
                        }

                        item {
                            RpcField(
                                value = state.customTimestampEnd,
                                label = R.string.end_timestamp_ms,
                                trailingIcon = {
                                    Icon(
                                        imageVector = ImageVector.vectorResource(R.drawable.ic_edit_calendar),
                                        contentDescription = null,
                                        modifier = Modifier.clickable {
                                            onEvent(UiEvent.TriggerStopDateTimePickerDialog)
                                        })
                                },
                                content = {
                                    if (state.showStopDateTimePickerDialog) {
                                        DateTimePickerDialog(
                                            selectedDate = state.customTimestampEnd.toLongOrNull(),
                                            onDismiss = { onEvent(UiEvent.TriggerStopDateTimePickerDialog) }
                                        ) {
                                            onEvent(
                                                UiEvent.SetCustomTimestampEnd(it.toString())
                                            )
                                        }
                                    }
                                },
                                onValueChange = { onEvent(UiEvent.SetCustomTimestampEnd(it)) }
                            )
                        }
                    }
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.show_playback_state),
                        isChecked = state.showPlaybackState,
                        onClick = {
                            onEvent(UiEvent.ToggleShowPlaybackState(!state.showPlaybackState))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_play_circle)
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.hide_on_pause),
                        isChecked = state.hideOnPause,
                        onClick = {
                            onEvent(UiEvent.ToggleHideOnPause(!state.hideOnPause))
                        },
                        icon = ImageVector.vectorResource(R.drawable.ic_pause_circle)
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.manual_rpc_title_toggle),
                        description = stringResource(R.string.manual_rpc_title_toggle_desc),
                        isChecked = state.showSongAsTitle,
                        onClick = { onEvent(UiEvent.ToggleShowSongAsTitle(!state.showSongAsTitle)) },
                        icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                    )
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.show_app_name_in_details),
                        description = stringResource(R.string.show_app_name_in_details_desc),
                        isChecked = state.showAppNameInDetails,
                        onClick = { onEvent(UiEvent.ToggleShowAppNameInDetails(!state.showAppNameInDetails)) },
                        icon = ImageVector.vectorResource(R.drawable.ic_apps),
                    )
                }

                if (state.showSongAsTitle) {
                    item {
                        val titleSources = linkedMapOf(
                            stringResource(R.string.title_source_song) to "title",
                            stringResource(R.string.title_source_artist) to "artist",
                        )
                        val titleIcon = if (state.titleSourceExpanded)
                            ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up)
                        else
                            ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)
                        val titleLabel = titleSources.entries
                            .firstOrNull { it.value == state.titleSource }?.key ?: ""
                        RpcField(
                            value = titleLabel,
                            label = R.string.manual_rpc_title_toggle,
                            trailingIcon = {
                                Icon(
                                    imageVector = titleIcon,
                                    contentDescription = null,
                                    modifier = Modifier.clickable {
                                        onEvent(UiEvent.TriggerTitleSourceDropDown)
                                    }
                                )
                            },
                            content = {
                                DropdownMenu(
                                    expanded = state.titleSourceExpanded,
                                    onDismissRequest = { onEvent(UiEvent.TriggerTitleSourceDropDown) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    titleSources.forEach { (label, value) ->
                                        DropdownMenuItem(
                                            text = { Text(text = label) },
                                            onClick = { onEvent(UiEvent.SetTitleSource(value)) },
                                        )
                                    }
                                }
                            }
                        )
                    }
                }

                item {
                    Subtitle(text = stringResource(R.string.advanced_settings))
                }

                item {
                    RpcFieldWithCompletions(
                        value = state.templateName,
                        label = R.string.activity_name_label,
                        onValueChange = { onEvent(UiEvent.SetTemplateName(it)) },
                        completionList = completions
                    )
                }

                item {
                    RpcFieldWithCompletions(
                        value = state.templateDetails,
                        label = R.string.activity_details_label,
                        onValueChange = { onEvent(UiEvent.SetTemplateDetails(it)) },
                        completionList = completions
                    )
                }

                item {
                    RpcFieldWithCompletions(
                        value = state.templateState,
                        label = R.string.activity_state_label,
                        onValueChange = { onEvent(UiEvent.SetTemplateState(it)) },
                        completionList = completions
                    )
                }

                item {
                    val platformIcon = if (state.platformIsExpanded)
                        ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up)
                    else
                        ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)

                    val platforms = linkedMapOf(
                        stringResource(R.string.platform_none_desktop) to "",
                        stringResource(R.string.platform_desktop) to "desktop",
                        stringResource(R.string.platform_web) to "web",
                        stringResource(R.string.platform_android) to "android",
                        stringResource(R.string.platform_ios) to "ios",
                        stringResource(R.string.platform_samsung) to "samsung",
                        stringResource(R.string.platform_xbox) to "xbox",
                        stringResource(R.string.platform_ps4) to "ps4",
                        stringResource(R.string.platform_ps5) to "ps5",
                        stringResource(R.string.platform_nintendo_switch_2) to "nintendo-switch-2",
                        stringResource(R.string.platform_droideck) to "droideck",
                        stringResource(R.string.platform_eden) to "eden",
                        stringResource(R.string.platform_playstation) to "playstation",
                        stringResource(R.string.platform_vr) to "vr",
                    )
                    val platformLabel = platforms.entries
                        .firstOrNull { it.value == state.platform }?.key ?: state.platform

                    RpcField(
                        value = platformLabel,
                        label = R.string.activity_platform,
                        trailingIcon = {
                            Icon(
                                imageVector = platformIcon,
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    onEvent(UiEvent.TriggerPlatformDropDownMenu)
                                }
                            )
                        },
                        content = {
                            DropdownMenu(
                                expanded = state.platformIsExpanded,
                                onDismissRequest = {
                                    onEvent(UiEvent.TriggerPlatformDropDownMenu)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                platforms.forEach { (label, value) ->
                                    DropdownMenuItem(
                                        text = { Text(text = label) },
                                        onClick = { onEvent(UiEvent.SetPlatform(value)) },
                                    )
                                }
                            }
                        }
                    ) {
                        // Selection is driven by the dropdown; ignore free-text input.
                    }
                }

                item {
                    Subtitle(text = stringResource(R.string.rpc_buttons))
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.use_custom_buttons),
                        isChecked = state.buttonsEnabled,
                        onClick = {
                            onEvent(UiEvent.ToggleButtons(!state.buttonsEnabled))
                        },
                    )
                }

                if (state.buttonsEnabled) {
                    item {
                        RpcField(
                            value = state.button1Text,
                            label = R.string.button1_label,
                            onValueChange = { onEvent(UiEvent.SetButton1Text(it)) }
                        )
                    }

                    item {
                        RpcField(
                            value = state.button1Url,
                            label = R.string.button1_url,
                            onValueChange = { onEvent(UiEvent.SetButton1Url(it)) }
                        )
                    }

                    item {
                        RpcField(
                            value = state.button2Text,
                            label = R.string.button2_label,
                            onValueChange = { onEvent(UiEvent.SetButton2Text(it)) }
                        )
                    }

                    item {
                        RpcField(
                            value = state.button2Url,
                            label = R.string.button2_url,
                            onValueChange = { onEvent(UiEvent.SetButton2Url(it)) }
                        )
                    }
                }

                item {
                    Subtitle(text = stringResource(R.string.application_id))
                }

                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.custom_application_id),
                        description = stringResource(R.string.custom_application_id_desc),
                        isChecked = state.useCustomAppId,
                        onClick = {
                            onEvent(UiEvent.ToggleUseCustomAppId(!state.useCustomAppId))
                        },
                    )
                }

                if (state.useCustomAppId) {
                    item {
                        RpcField(
                            value = state.applicationId,
                            label = R.string.application_id,
                            onValueChange = { onEvent(UiEvent.SetApplicationId(it)) }
                        )
                    }
                }

                item {
                    val activityTypeIcon = if (state.activityTypeIsExpanded)
                        ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up)
                    else
                        ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)
                    val activityTypes = Constants.ACTIVITY_TYPE
                    val activityTypeLabel = activityTypes.entries
                        .firstOrNull { it.value.toString() == state.activityType }?.key ?: state.activityType
                    RpcField(
                        value = activityTypeLabel,
                        label = R.string.activity_type_label,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            Icon(
                                imageVector = activityTypeIcon,
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    onEvent(UiEvent.TriggerActivityTypeDropDownMenu)
                                }
                            )
                        },
                        content = {
                            DropdownMenu(
                                expanded = state.activityTypeIsExpanded,
                                onDismissRequest = {
                                    onEvent(UiEvent.TriggerActivityTypeDropDownMenu)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                activityTypes.forEach { (label, value) ->
                                    DropdownMenuItem(
                                        text = { Text(text = label) },
                                        onClick = { onEvent(UiEvent.SetActivityType(value.toString())) },
                                    )
                                }
                            }
                        }
                    ) {
                        onEvent(UiEvent.SetActivityType(it))
                    }
                }

                item {
                    val statusIcon = if (state.statusIsExpanded)
                        ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up)
                    else
                        ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)
                    val statuses = Constants.ACTIVITY_STATUS
                    val statusIdx = (0 until statuses.size())
                        .firstOrNull { i -> statuses.valueAt(i) == state.status }
                    val statusLabel = statusIdx?.let { idx -> stringResource(statuses.keyAt(idx)) } ?: state.status
                    RpcField(
                        value = statusLabel,
                        label = R.string.custom_activity_status,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            Icon(
                                imageVector = statusIcon,
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    onEvent(UiEvent.TriggerStatusDropDownMenu)
                                }
                            )
                        },
                        content = {
                            DropdownMenu(
                                expanded = state.statusIsExpanded,
                                onDismissRequest = {
                                    onEvent(UiEvent.TriggerStatusDropDownMenu)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                (0 until statuses.size()).forEach { i ->
                                    val label = statuses.keyAt(i)
                                    val value = statuses.valueAt(i)
                                    DropdownMenuItem(
                                        text = { Text(text = stringResource(label)) },
                                        onClick = { onEvent(UiEvent.SetStatus(value)) },
                                    )
                                }
                            }
                        }
                    ) {
                        onEvent(UiEvent.SetStatus(it))
                    }
                }

                // Large Image
                item {
                    var openPickerDialog by remember { mutableStateOf(false) }
                    var showProgress by remember { mutableStateOf(false) }

                    RpcField(
                        value = state.largeImage,
                        label = R.string.large_image,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                        trailingIcon = {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_image),
                                contentDescription = "openGallery",
                                modifier = Modifier
                                    .size(20.dp)
                                    .clickable { openPickerDialog = true }
                            )
                        },
                        content = {
                            ImagePicker(
                                visible = openPickerDialog,
                                onDismiss = { openPickerDialog = false },
                                showProgress = showProgress
                            ) { uri ->
                                val file: File = context.uriToFile(uri) ?: return@ImagePicker
                                showProgress = true
                                onEvent(
                                    UiEvent.UploadImage(file) { result ->
                                        showProgress = false
                                        openPickerDialog = false
                                        if (result != null) {
                                            onEvent(UiEvent.SetLargeImage(result))
                                        }
                                    }
                                )
                            }
                        }
                    ) {
                        onEvent(UiEvent.SetLargeImage(it))
                    }
                }

                item {
                    AnimatedVisibility(visible = state.largeImage.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = stringResource(id = R.string.large_image),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            AsyncImage(
                                model = coverArtPreviewUrl(state.largeImage),
                                contentDescription = null,
                                modifier = Modifier
                                    .size(200.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                                placeholder = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_image)),
                                error = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_broken_image))
                            )
                        }
                    }
                }

                // Small Image
                item {
                    var openPickerDialog by remember { mutableStateOf(false) }
                    var showProgress by remember { mutableStateOf(false) }

                    RpcField(
                        value = state.smallImage,
                        label = R.string.small_image,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                        trailingIcon = {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_image),
                                contentDescription = "openGallery",
                                modifier = Modifier
                                    .size(20.dp)
                                    .clickable { openPickerDialog = true }
                            )
                        },
                        content = {
                            ImagePicker(
                                visible = openPickerDialog,
                                onDismiss = { openPickerDialog = false },
                                showProgress = showProgress
                            ) { uri ->
                                val file: File = context.uriToFile(uri) ?: return@ImagePicker
                                showProgress = true
                                onEvent(
                                    UiEvent.UploadImage(file) { result ->
                                        showProgress = false
                                        openPickerDialog = false
                                        if (result != null) {
                                            onEvent(UiEvent.SetSmallImage(result))
                                        }
                                    }
                                )
                            }
                        }
                    ) {
                        onEvent(UiEvent.SetSmallImage(it))
                    }
                }

                item {
                    AnimatedVisibility(visible = state.smallImage.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = stringResource(id = R.string.small_image),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            AsyncImage(
                                model = coverArtPreviewUrl(state.smallImage),
                                contentDescription = null,
                                modifier = Modifier
                                    .size(200.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                                placeholder = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_image)),
                                error = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_broken_image))
                            )
                        }
                    }
                }

                item {
                    RpcField(
                        value = state.albumName,
                        label = R.string.large_text,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetAlbumName(it))
                    }
                }

                item {
                    RpcField(
                        value = state.playbackStatusText,
                        label = R.string.small_text,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetPlaybackStatusText(it))
                    }
                }

                item {
                    RpcField(
                        value = state.streamUrl,
                        label = R.string.stream_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetStreamUrl(it))
                    }
                }

                item {
                    RpcField(
                        value = state.detailsUrl,
                        label = R.string.rpc_details_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetDetailsUrl(it))
                    }
                }

                item {
                    RpcField(
                        value = state.stateUrl,
                        label = R.string.rpc_state_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetStateUrl(it))
                    }
                }

                item {
                    RpcField(
                        value = state.largeUrl,
                        label = R.string.rpc_large_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetLargeUrl(it))
                    }
                }

                item {
                    RpcField(
                        value = state.smallUrl,
                        label = R.string.rpc_small_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetSmallUrl(it))
                    }
                }

                item {
                    RpcField(
                        value = state.partyCurrentSize,
                        label = R.string.party_current_label,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    ) {
                        onEvent(UiEvent.SetPartyCurrentSize(it))
                    }
                }

                item {
                    RpcField(
                        value = state.partyMaxSize,
                        label = R.string.party_max,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    ) {
                        onEvent(UiEvent.SetPartyMaxSize(it))
                    }
                }

                item {
                    Column(
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .fillMaxWidth(),
                        horizontalAlignment = Alignment.Start,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = ImageVector.vectorResource(R.drawable.ic_info),
                            contentDescription = null,
                        )
                        Text(
                            text = stringResource(R.string.rpc_templates_note),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Light,
                        )
                    }
                }
            }
        }
    }
}

private fun sampleManualRpcUiState(): UiState = UiState(
    isLoading = false,
    error = null,
    isMediaRpcPartEnabled = true,
    templateName = "Media Playback",
    templateDetails = "Playing Spotify",
    templateState = "Artist - Song Title",
    showCoverArt = true,
    showAppIcon = true,
    showPlaybackState = true,
    enableTimestamps = true,
    hideOnPause = false,
    platform = "desktop",
    platformIsExpanded = false,
    buttonsEnabled = true,
    button1Text = "Play / Pause",
    button1Url = "https://spotify.com",
    button2Text = "Next Track",
    button2Url = "https://spotify.com",
    useCustomAppId = false,
    applicationId = "",
    timestampMode = "default",
    timestampModeExpanded = false,
    customTimestampStart = "",
    customTimestampEnd = "",
    showSongAsTitle = false,
    titleSource = "title",
    titleSourceExpanded = false,
    activityType = "",
    status = "online",
    largeImage = "",
    smallImage = "",
    albumName = "",
    playbackStatusText = "",
    streamUrl = "",
    partyCurrentSize = "",
    partyMaxSize = "",
    activityTypeIsExpanded = false,
    statusIsExpanded = false,
)

@Preview(name = "ManualRpcScreen (Light)")
@Composable
fun ManualRpcScreenLightPreview() {
    ManualRpcScreen(
        onBackPressed = {},
        state = sampleManualRpcUiState(),
        hasUsageAccess = true,
        hasNotificationAccess = true,
        navigateToAppSelection = {},
        onEvent = {},
    )
}

@Preview(name = "ManualRpcScreen (Dark)")
@Composable
fun ManualRpcScreenDarkPreview() {
    KizzyTheme(
        darkTheme = true,
        isHighContrastModeEnabled = false,
        isDynamicColorEnabled = false,
    ) {
        ManualRpcScreen(
            onBackPressed = {},
            state = sampleManualRpcUiState(),
            hasUsageAccess = true,
            hasNotificationAccess = true,
            navigateToAppSelection = {},
            onEvent = {},
        )
    }
}

private fun coverArtPreviewUrl(url: String?): String? {
    val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val withoutMp = trimmed.removePrefix("mp:")
    return when {
        withoutMp.startsWith("attachments/") || withoutMp.startsWith("external/") ->
            "https://media.discordapp.net/$withoutMp"
        else -> withoutMp
    }
}
