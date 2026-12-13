/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * CustomRpc.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */
package com.himyjan.kizzy.feature_custom_rpc
import androidx.compose.ui.graphics.vector.ImageVector
import com.himyjan.kizzy.resources.R
import androidx.compose.ui.res.vectorResource

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.displayLabel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.data.rpc.Constants.MAX_ALLOWED_CHARACTER_LENGTH
import com.himyjan.kizzy.data.rpc.PlatformIcons
import com.himyjan.kizzy.data.utils.uriToFile
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.domain.model.user.User
import com.himyjan.kizzy.feature_custom_rpc.components.BottomSheet
import com.himyjan.kizzy.feature_custom_rpc.components.DateTimePickerDialog
import com.himyjan.kizzy.feature_custom_rpc.components.ImagePicker
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.DeleteConfigDialog
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.handleGamesImportResult
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.LoadConfig
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.toGamesJson
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.PreviewDialog
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.SaveConfigDialog
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.ShareConfig
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.ui.theme.LocalWindowWidthState
import com.himyjan.kizzy.ui.theme.LocalFoldingState
import com.himyjan.kizzy.ui.theme.FoldingUiState
import com.himyjan.kizzy.ui.components.BackButton
import com.himyjan.kizzy.ui.components.RpcField
import com.himyjan.kizzy.ui.components.SwitchBar
import com.himyjan.kizzy.ui.components.dialog.SingleChoiceItem
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

@Composable
fun CustomRPC(
    state: UiState = UiState(),
    onBackPressed: () -> Unit,
    onEvent: (UiEvent) -> Unit = {},
) {
    val snackBarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    CustomRpcScreen(
        onBackPressed = onBackPressed,
        onEvent = onEvent,
        snackBarHostState = snackBarHostState,
        state = state
    )
    if (state.showBottomSheet) {
        BottomSheet(onEvent = onEvent, onDismiss = {
            onEvent(UiEvent.TriggerBottomSheet)
        })
    }
    if (state.showLoadDialog) {
        LoadConfig(
            onDismiss = {
                onEvent(UiEvent.SheetEvent.TriggerLoadDialog)
            },
            onConfigSelected = {
                onEvent(UiEvent.SetFieldsFromConfig(it))
            }
        )
    }
    if (state.showShareDialog) {
        ShareConfig(
            onDismiss = {
                onEvent(UiEvent.SheetEvent.TriggerShareDialog)
            }
        )
    }
    if (state.showSaveDialog) {
        SaveConfigDialog(
            rpc = state.rpcConfig,
            onDismiss = { onEvent(UiEvent.SheetEvent.TriggerSaveDialog) },
            onSaved = {
                scope.launch {
                    snackBarHostState.showSnackbar(it)
                }
            }
        )
    }
    if (state.showDeleteDialog) {
        DeleteConfigDialog(
            onDismiss = {
                onEvent(UiEvent.SheetEvent.TriggerDeleteDialog)
            },
            onFilesDeleted = {
                scope.launch {
                    snackBarHostState.showSnackbar(it)
                }
            }
        )
    }
    if (state.showPreviewDialog) {
        val json = Prefs[Prefs.USER_DATA, "{}"]
        val user = Json.decodeFromString<User>(json)
        PreviewDialog(
            user = user,
            rpc = state.rpcConfig,
            onDismiss = {
                onEvent(UiEvent.SheetEvent.TriggerPreviewDialog)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomRpcScreen(
    snackBarHostState: SnackbarHostState,
    state: UiState,
    onBackPressed: () -> Unit,
    onEvent: (UiEvent) -> Unit,
) {
    val scrollBehavior =
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
            rememberTopAppBarState(),
            canScroll = { true })

    val context = LocalContext.current
    val targetInstanceId = state.instanceId ?: RPC_INSTANCE_CUSTOM
    val defaultTitle = stringResource(id = R.string.custom_rpc)
    val screenTitle = remember(targetInstanceId, defaultTitle) {
        Prefs.getHomeRpcInstances().firstOrNull { it.id == targetInstanceId }?.displayLabel(context) ?: defaultTitle
    }

    // Read existing window width state from SettingsProvider (no new dependency needed).
    val widthSizeClass = LocalWindowWidthState.current
    val foldingState = LocalFoldingState.current
    val useTwoPane = widthSizeClass == WindowWidthSizeClass.Expanded || foldingState.isBookPosture

    // Declare selectedTab before layout branch so both single-column and two-pane
    // layouts share the same tab state across rotation / multi-window resize.
    var selectedTab by remember { mutableStateOf(0) }

    // Scaffold with Edge-to-Edge layout, top bar, snackbar host, nested scroll, and safe padding values.
    Scaffold(
        snackbarHost = { SnackbarHost(snackBarHostState) },
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(
                        text = screenTitle,
                        style = MaterialTheme.typography.headlineMedium,
                    )
                },
                navigationIcon = { BackButton { onBackPressed() } },
                scrollBehavior = scrollBehavior,
                actions = {
                    IconButton(onClick = { onEvent(UiEvent.TriggerBottomSheet) }) {
                        Icon(
                            imageVector = ImageVector.vectorResource(R.drawable.ic_more_vert),
                            contentDescription = "menu"
                        )
                    }
                    IconButton(onClick = { onEvent(UiEvent.SheetEvent.ClearAllFields) }) {
                        Icon(
                            imageVector = ImageVector.vectorResource(R.drawable.ic_clear_all),
                            contentDescription = stringResource(id = R.string.clear_all_fields)
                        )
                    }
                })
        }) { padding ->
        if (useTwoPane) {
            // Two-pane layout for tablets, foldables (expanded), and desktop windows.
            // Left pane: tabs + form fields. Right pane: RPC preview.
            // Hinge avoidance: when separating (isSeparating), reserve space between panes
            // so controls and text never sit on the fold line.
            val density = LocalDensity.current
            val hingePaddingDp = if (foldingState.isSeparating && foldingState.hingeBoundsPx != null) {
                with(density) {
                    (foldingState.hingeBoundsPx!!.width() / density.density).toInt().dp
                }
            } else {
                0.dp
            }

            Row(modifier = Modifier.fillMaxSize().padding(padding).imePadding()) {
                Column(
                    modifier = Modifier
                        .weight(0.5f)
                        .fillMaxHeight(),
                ) {
                    var selectedTab by remember { mutableStateOf(0) }

                    PrimaryTabRow(
                        selectedTabIndex = selectedTab,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Tab(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            icon = {
                                Icon(
                                    imageVector = ImageVector.vectorResource(R.drawable.ic_edit),
                                    contentDescription = "Custom RPC",
                                    modifier = Modifier.size(24.dp),
                                    tint = if (selectedTab == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            text = { Text(text = stringResource(id = R.string.rpc_tab_custom_settings)) }
                        )
                        Tab(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            icon = {
                                Icon(
                                    imageVector = ImageVector.vectorResource(R.drawable.ic_sports_esports),
                                    contentDescription = "Console RPC",
                                    modifier = Modifier.size(24.dp),
                                    tint = if (selectedTab == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            text = { Text(text = stringResource(id = R.string.rpc_tab_console_presets)) }
                        )
                    }

                    RpcTextFieldsColumn(
                        snackBarHostState = snackBarHostState,
                        uiState = state,
                        onEvent = onEvent,
                        selectedTab = selectedTab,
                        onPresetSelected = { selectedTab = 0 }
                    )
                }
                if (hingePaddingDp > 0.dp) {
                    Spacer(modifier = Modifier.width(hingePaddingDp + 8.dp))
                }
                Column(
                    modifier = Modifier
                        .weight(0.5f)
                        .fillMaxHeight(),
                ) {
                    // Right pane: RPC preview area for expanded layout.
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.custom_rpc_preview_placeholder),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            // Single-column layout for compact phones.
            Column(modifier = Modifier.padding(padding).imePadding()) {
                PrimaryTabRow(
                    selectedTabIndex = selectedTab,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_edit),
                                contentDescription = "Custom RPC",
                                modifier = Modifier.size(24.dp),
                                tint = if (selectedTab == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        text = { Text(text = stringResource(id = R.string.rpc_tab_custom_settings)) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_sports_esports),
                                contentDescription = "Console RPC",
                                modifier = Modifier.size(24.dp),
                                tint = if (selectedTab == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        text = { Text(text = stringResource(id = R.string.rpc_tab_console_presets)) }
                    )
                }

                RpcTextFieldsColumn(
                    snackBarHostState = snackBarHostState,
                    uiState = state,
                    onEvent = onEvent,
                    selectedTab = selectedTab,
                    onPresetSelected = { selectedTab = 0 }
                )
            }
        }
    }
}

@Composable
private fun RpcTextFieldsColumn(
    onEvent: (UiEvent) -> Unit,
    uiState: UiState,
    snackBarHostState: SnackbarHostState,
    selectedTab: Int = 0,
    onPresetSelected: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val ctx = context
    var gamesImportSnackbar by remember { mutableStateOf<String?>(null) }
    var gamesExportSnackbar by remember { mutableStateOf<String?>(null) }
    var gamesForExport by remember { mutableStateOf(uiState.consoleGames) }
    LaunchedEffect(uiState.consoleGames) {
        gamesForExport = uiState.consoleGames
    }
    val gamesImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        ctx.handleGamesImportResult(uri) { imported ->
            onEvent(UiEvent.GamesImported(imported))
            gamesImportSnackbar = ctx.resources.getString(
                R.string.console_games_imported,
                imported.size
            )
        }
    }
    LaunchedEffect(gamesImportSnackbar) {
        val msg = gamesImportSnackbar
        if (msg != null) {
            scope.launch { snackBarHostState.showSnackbar(msg) }
            gamesImportSnackbar = null
        }
    }

    val gamesExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let {
            ctx.contentResolver.openOutputStream(it, "wt")?.use { out ->
                out.write(gamesForExport.toGamesJson().toByteArray())
            }
            gamesExportSnackbar = ctx.resources.getString(R.string.console_games_exported)
        }
    }
    LaunchedEffect(gamesExportSnackbar) {
        val msg = gamesExportSnackbar
        if (msg != null) {
            scope.launch { snackBarHostState.showSnackbar(msg) }
            gamesExportSnackbar = null
        }
    }

    val rpcManager = RpcManager.getInstance(context)
    val targetInstanceId = uiState.instanceId ?: RPC_INSTANCE_CUSTOM
    val activeInstances by rpcManager.activeInstances.collectAsState()
    val isCustomRpcEnabled = targetInstanceId in activeInstances
    var showLargeCoverArtPreview by remember { mutableStateOf(uiState.showLargeCoverArt) }
    var showSmallCoverArtPreview by remember { mutableStateOf(uiState.showSmallCoverArt) }
    var showCopyPicker by remember { mutableStateOf(false) }
    val presenceConfigs by rpcManager.presenceConfigs.collectAsState()

    LaunchedEffect(Unit) {
        rpcManager.refreshFromServices()
    }
    var consolePlatform by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_PLATFORM, "xbox"])
    }
    var consoleActivityType by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_ACTIVITY_TYPE, "0"])
    }
    var consoleStatus by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_STATUS, "online"])
    }
    var consoleEnableTimestamps by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_ENABLE_TIMESTAMPS, false])
    }
    var consoleShowCoverArt by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_SHOW_COVER_ART, true])
    }
    var consoleButton1Text by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_BUTTON1_TEXT, ""])
    }
    var consoleButton1Url by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_BUTTON1_URL, ""])
    }
    var consoleButton2Text by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_BUTTON2_TEXT, ""])
    }
    var consoleButton2Url by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_BUTTON2_URL, ""])
    }

    var consoleCustomPresets by remember { mutableStateOf(ConsolePresetStore.custom()) }
    var consoleSelectedPresetId by remember {
        mutableStateOf(
            ConsolePresetStore.selectedId().ifBlank {
                val platform = Prefs[Prefs.CONSOLE_RPC_PLATFORM, "xbox"]
                ConsolePresetStore.builtIns().firstOrNull { it.platform == platform }?.id ?: ""
            }
        )
    }
    var consolePresetEditorOpen by remember { mutableStateOf(false) }
    var consolePresetBeingEdited by remember { mutableStateOf<ConsolePreset?>(null) }
    var consoleAutoDetect by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_AUTO_DETECT, true])
    }
    var consoleIncludeSpoofed by remember {
        mutableStateOf(Prefs[Prefs.CONSOLE_RPC_INCLUDE_SPOOFED, false])
    }

    // These are per-instance overrides (including clones), so read them from this
    // editor's config rather than the global Manual RPC preferences.
    var customEnableTimestamps by remember {
        mutableStateOf(uiState.rpcConfig.enableTimestamps)
    }
    var customUseAppId by remember {
        mutableStateOf(uiState.rpcConfig.useCustomAppId)
    }
    // Copying a presence or switching instances replaces the config; keep the switches
    // in sync instead of showing a stale value from the first composition.
    LaunchedEffect(uiState.rpcConfig.enableTimestamps) {
        customEnableTimestamps = uiState.rpcConfig.enableTimestamps
    }
    LaunchedEffect(uiState.rpcConfig.useCustomAppId) {
        customUseAppId = uiState.rpcConfig.useCustomAppId
    }

    var consoleSearchText by remember { mutableStateOf("") }
    val consoleSearchTextState = rememberTextFieldState(initialText = "")
    var showGamesImportDialog by remember { mutableStateOf(false) }
    var showGamesExportDialog by remember { mutableStateOf(false) }

    LaunchedEffect(consoleSearchTextState) {
        snapshotFlow { consoleSearchTextState.text.toString() }
            .drop(1)
            .distinctUntilChanged()
            .collect { consoleSearchText = it }
    }

    val pickLargeCoverArt = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let {
            val edited = consolePresetBeingEdited
            if (edited != null) {
                consolePresetBeingEdited = edited.copy(
                    largeCoverArtUrl = it.toString()
                )
            }
        }
    }
    val pickSmallCoverArt = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let {
            val edited = consolePresetBeingEdited
            if (edited != null) {
                consolePresetBeingEdited = edited.copy(
                    smallCoverArtUrl = it.toString()
                )
            }
        }
    }

    fun persistConsoleSettings() {
        Prefs[Prefs.CONSOLE_RPC_PLATFORM] = consolePlatform
        Prefs[Prefs.CONSOLE_RPC_ACTIVITY_TYPE] = consoleActivityType
        Prefs[Prefs.CONSOLE_RPC_STATUS] = consoleStatus
        Prefs[Prefs.CONSOLE_RPC_ENABLE_TIMESTAMPS] = consoleEnableTimestamps
        Prefs[Prefs.CONSOLE_RPC_SHOW_COVER_ART] = consoleShowCoverArt
    }

    fun buildConsoleConfig(): RpcConfig {
        val startTs = if (consoleEnableTimestamps) "0" else ""
        val endTs = if (consoleEnableTimestamps) "3600000" else ""
        return RpcConfig(
            name = "Console RPC",
            details = "Console RPC running",
            type = consoleActivityType,
            status = consoleStatus,
            timestampsStart = startTs,
            timestampsStop = endTs,
            platform = consolePlatform,
            largeImage = if (consoleShowCoverArt) uiState.rpcConfig.largeImage else "",
            smallImage = if (consoleShowCoverArt) uiState.rpcConfig.smallImage else "",
            button1 = consoleButton1Text,
            button1link = consoleButton1Url,
            button2 = consoleButton2Text,
            button2link = consoleButton2Url,
        )
    }

    fun applyConsoleSettingsIfRunning() {
        if (RpcType.ConsoleRpc !in rpcManager.activeRpc.value) return
        scope.launch {
            rpcManager.switchTo(
                RpcType.ConsoleRpc,
                add = true,
                rpcConfigString = Json.encodeToString(buildConsoleConfig()),
                isConsoleRpc = true
            )
        }
    }

    fun applyConsolePreset(preset: ConsolePreset, presetName: String) {
        consolePlatform = preset.platform
        consoleActivityType = preset.activityType
        consoleStatus = preset.status
        consoleEnableTimestamps = preset.timestamps
        consoleShowCoverArt = preset.coverArt

        val startTs = if (preset.timestamps) "0" else ""
        val endTs = if (preset.timestamps) "3600000" else ""
        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(
            name = presetName,
            // Do not overwrite Activity Details — keep the user's existing value.
            // Selecting a preset should only set name/type/status/images, not clobber details.
            type = preset.activityType,
            status = preset.status,
            timestampsStart = startTs,
            timestampsStop = endTs,
            largeImage = if (preset.coverArt) preset.largeCoverArtUrl else uiState.rpcConfig.largeImage,
            smallImage = if (preset.coverArt) preset.smallCoverArtUrl else uiState.rpcConfig.smallImage,
            button1 = uiState.rpcConfig.button1,
            button1link = uiState.rpcConfig.button1link,
            button2 = uiState.rpcConfig.button2,
            button2link = uiState.rpcConfig.button2link,
        )))

        persistConsoleSettings()

        if (RpcType.ConsoleRpc !in rpcManager.activeRpc.value) {
            scope.launch {
                rpcManager.switchTo(
                    RpcType.ConsoleRpc,
                    add = true,
                    rpcConfigString = Json.encodeToString(buildConsoleConfig()),
                    isConsoleRpc = true
                )
            }
        } else {
            applyConsoleSettingsIfRunning()
        }
    }

    fun applyConsoleGame(game: com.himyjan.kizzy.domain.model.Game, startTs: String, endTs: String) {
        consolePlatform = game.platform
        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(
            name = game.game_title,
            // Do not overwrite Activity Details — keep the user's existing value.
            // Selecting a game preset should only set name/type/images, not clobber
            // details with platform text or image URLs (e.g. XBOX_LINK).
            timestampsStart = startTs,
            timestampsStop = endTs,
            largeText = game.game_title,
            largeUrl = "",
            largeImage = if (consoleShowCoverArt) game.large_image.orEmpty() else "",
            smallImage = if (consoleShowCoverArt) game.small_image.orEmpty() else "",
        )))
        persistConsoleSettings()

        if (RpcType.ConsoleRpc !in rpcManager.activeRpc.value) {
            scope.launch {
                rpcManager.switchTo(
                    RpcType.ConsoleRpc,
                    add = true,
                    rpcConfigString = Json.encodeToString(buildConsoleConfig()),
                    isConsoleRpc = true
                )
            }
        } else {
            applyConsoleSettingsIfRunning()
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize()
    ) {
        if (selectedTab == 0) {
            item {
                SwitchBar(
                    title = stringResource(R.string.enable_custom_rpc),
                    isChecked = isCustomRpcEnabled,
                ) {
                    val newValue = !isCustomRpcEnabled
                    val customConfig = uiState.rpcConfig
                    scope.launch {
                        if (newValue) {
                            val instance = Prefs.getHomeRpcInstances().firstOrNull { it.id == targetInstanceId }
                            val oauthIndex = instance?.oauthIndex?.takeIf { it > 0 } ?: -1
                            rpcManager.switchToInstance(
                                instanceId = targetInstanceId,
                                rpcType = RpcType.CustomRpc,
                                oauthIndex = oauthIndex,
                                config = Json.encodeToString(customConfig),
                            )
                        } else {
                            rpcManager.stopInstance(targetInstanceId, RpcType.CustomRpc)
                        }
                    }
                }
            }
        }

        var freezeTimeline = uiState.rpcConfig.freezeTimeline
        if (selectedTab == 0) {
            with(uiState.rpcConfig) {
                item {
                    RpcField(
                        value = name, label = R.string.activity_name_label
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(name = it)))
                    }
                }

                item {
                    RpcField(
                        value = details, label = R.string.activity_details_label
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(details = it)))
                    }
                }

                item {
                    RpcField(
                        value = state, label = R.string.activity_state_label
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(state = it)))
                    }
                }

                item {
                    Row {
                        RpcField(
                            value = partyCurrentSize,
                            label = R.string.party_current_label,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            isError =
                                partyCurrentSize.isNotEmpty() && (
                                        partyCurrentSize.toIntOrNull() == null ||
                                                0 >= partyCurrentSize.toInt() ||
                                                (partyMaxSize.toIntOrNull() != null && partyCurrentSize.toInt() > partyMaxSize.toInt())
                                        ),
                            errorMessage =
                                if (partyCurrentSize.isNotEmpty()) {
                                    if (partyCurrentSize.toIntOrNull() == null) {
                                        stringResource(R.string.party_invalid_number)
                                    } else if (0 >= partyCurrentSize.toInt()) {
                                        stringResource(R.string.party_less_than_zero)
                                    } else if (partyMaxSize.toIntOrNull() != null && partyCurrentSize.toInt() > partyMaxSize.toInt()) {
                                        stringResource(R.string.party_greater_than_max)
                                    } else {
                                        ""
                                    }
                                } else {
                                    ""
                                }
                        ) {
                            onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(partyCurrentSize = it)))
                        }
                    }
                }

                item {
                    AnimatedVisibility(visible = partyCurrentSize.isNotBlank()) {
                        RpcField(
                            value = partyMaxSize,
                            label = R.string.party_max,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            isError =
                                partyMaxSize.isNotEmpty() && (
                                        partyMaxSize.toIntOrNull() == null ||
                                                0 >= partyMaxSize.toInt() ||
                                                (partyCurrentSize.toIntOrNull() != null && partyCurrentSize.toInt() > partyMaxSize.toInt())
                                        ),
                            errorMessage =
                                if (partyMaxSize.isNotEmpty()) {
                                    if (partyMaxSize.toIntOrNull() == null) {
                                        stringResource(R.string.party_invalid_number)
                                    } else if (0 >= partyMaxSize.toInt()) {
                                        stringResource(R.string.party_less_than_zero)
                                    } else if (partyCurrentSize.toIntOrNull() != null && partyCurrentSize.toInt() > partyMaxSize.toInt()) {
                                        stringResource(R.string.party_greater_than_max)
                                    } else {
                                        ""
                                    }
                                } else if (partyCurrentSize.isNotEmpty() && partyMaxSize.isBlank()) {
                                    stringResource(R.string.party_max_cannot_be_empty)
                                } else {
                                    ""
                                }
                        ) {
                            onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(partyMaxSize = it)))
                        }
                    }
                }

                item {
                    RpcField(
                        value = timestampsStart,
                        label = R.string.activity_start_timestamps,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_edit_calendar),
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    onEvent(UiEvent.TriggerStartTimeStampsDialog)
                                })
                        },
                        content = {
                            if (uiState.showStartTimeStampsPickerDialog) {
                                DateTimePickerDialog(
                                    selectedDate = timestampsStart.toLongOrNull(),
                                    onDismiss = { onEvent(UiEvent.TriggerStartTimeStampsDialog) }
                                ) {
                                    onEvent(
                                        UiEvent.SetFieldsFromConfig(
                                            uiState.rpcConfig.copy(
                                                timestampsStart = it.toString()
                                            )
                                        )
                                    )
                                }
                            }
                        }) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(timestampsStart = it)))
                    }
                }

                item {
                    RpcField(
                        value = timestampsStop,
                        label = R.string.activity_stop_timestamps,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_edit_calendar),
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    onEvent(UiEvent.TriggerStopTimeStampsDialog)
                                })
                        },
                        content = {
                            if (uiState.showStopTimeStampsPickerDialog) {
                                DateTimePickerDialog(
                                    selectedDate = timestampsStop.toLongOrNull(),
                                    onDismiss = { onEvent(UiEvent.TriggerStopTimeStampsDialog) }
                                ) {
                                    onEvent(
                                        UiEvent.SetFieldsFromConfig(
                                            uiState.rpcConfig.copy(
                                                timestampsStop = it.toString()
                                            )
                                        )
                                    )
                                }
                            }
                        }) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(timestampsStop = it)))
                    }
                }

                item {
                    SwitchBar(
                        title = stringResource(R.string.freeze_timeline),
                        isChecked = freezeTimeline,
                        onClick = {
                            freezeTimeline = !freezeTimeline
                            onEvent(
                                UiEvent.SetFieldsFromConfig(
                                    uiState.rpcConfig.copy(freezeTimeline = freezeTimeline)
                                )
                            )
                        },
                    )
                }

                item {
                    RpcField(
                        value = platform,
                        label = R.string.activity_platform,
                        trailingIcon = {
                            Icon(
                                imageVector = if (uiState.activityTypeIsExpanded) ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up) else ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down),
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    onEvent(UiEvent.TriggerPlatformDropDownMenu)
                                })
                        },
                        content = {
                            DropdownMenu(
                                expanded = uiState.platformIsExpanded, onDismissRequest = {
                                    onEvent(UiEvent.TriggerPlatformDropDownMenu)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Constants.ACTIVITY_PLATFORMS.forEach { (label, value) ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(text = label)
                                        },
                                        onClick = {
                                            onEvent(
                                                UiEvent.SetFieldsFromConfig(
                                                    uiState.rpcConfig.copy(
                                                        platform = value,
                                                        smallImage = platformLogoUrl(value)
                                                    )
                                                )
                                            )
                                            onEvent(UiEvent.TriggerPlatformDropDownMenu)
                                        },
                                    )
                                }
                            }
                        }
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(platform = it)))
                    }
                }

                item {
                    RpcField(
                        value = status ?: "",
                        label = R.string.custom_activity_status,
                        trailingIcon = {
                            Icon(
                                imageVector = if (uiState.statusIsExpanded) ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up) else ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down),
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    onEvent(UiEvent.TriggerStatusDropDownMenu)
                                })
                        },
                        content = {
                            DropdownMenu(
                                expanded = uiState.statusIsExpanded, onDismissRequest = {
                                    onEvent(UiEvent.TriggerStatusDropDownMenu)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                (0 until Constants.ACTIVITY_STATUS.size()).forEach { i ->
                                    val resId = Constants.ACTIVITY_STATUS.keyAt(i)
                                    val value = Constants.ACTIVITY_STATUS.valueAt(i)
                                    DropdownMenuItem(
                                        text = {
                                            Text(text = stringResource(resId))
                                        },
                                        onClick = {
                                            onEvent(
                                                UiEvent.SetFieldsFromConfig(
                                                    uiState.rpcConfig.copy(
                                                        status = value
                                                    )
                                                )
                                            )
                                            onEvent(UiEvent.TriggerStatusDropDownMenu)
                                        },
                                    )
                                }
                            }
                        }
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(status = it)))
                    }
                }

                item {
                    RpcField(
                        value = button1, label = R.string.button1_label,
                        isError = button1.length >= MAX_ALLOWED_CHARACTER_LENGTH,
                        errorMessage = stringResource(R.string.activity_button_max_character)
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(button1 = it)))
                    }
                }

                item {
                    AnimatedVisibility(visible = button1.isNotBlank()) {
                        RpcField(
                            value = button1link,
                            label = R.string.button1_url
                        ) {
                            onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(button1link = it)))
                        }
                    }
                }

                item {
                    RpcField(
                        value = button2, label = R.string.button2_label,
                        isError = button2.length >= MAX_ALLOWED_CHARACTER_LENGTH,
                        errorMessage = stringResource(R.string.activity_button_max_character)
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(button2 = it)))
                    }
                }

                item {
                    AnimatedVisibility(visible = button2.isNotBlank()) {
                        RpcField(
                            value = button2link,
                            label = R.string.button2_url
                        ) {
                            onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(button2link = it)))
                        }
                    }
                }

                item {
                    var openPickerDialog by remember {
                        mutableStateOf(false)
                    }
                    var showProgress by remember {
                        mutableStateOf(false)
                    }
                    RpcField(
                        value = largeImage,
                        label = R.string.large_image,
                        trailingIcon = {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_image),
                                contentDescription = "openGallery",
                                modifier = Modifier.clickable {
                                    openPickerDialog = true
                                })
                        },
                        content = {
                            ImagePicker(
                                visible = openPickerDialog,
                                onDismiss = { openPickerDialog = false },
                                showProgress = showProgress
                            ) { uri ->
                                val file = context.uriToFile(uri)
                                if (file != null) {
                                    showProgress = true
                                    onEvent(UiEvent.UploadImage(file) { result ->
                                        showProgress = false
                                        openPickerDialog = false
                                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(largeImage = result)))
                                    })
                                } else {
                                    openPickerDialog = false
                                }
                            }
                        }) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(largeImage = it)))
                    }
                }

                item {
                    AnimatedVisibility(visible = showLargeCoverArtPreview && largeImage.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp, 8.dp)
                        ) {
                            Text(
                                text = stringResource(id = R.string.large_image),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            AsyncImage(
                                model = coverArtPreviewUrl(largeImage),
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
                    AnimatedVisibility(visible = largeImage.isNotBlank()) {
                        RpcField(
                            value = largeText,
                            label = R.string.large_text
                        ) {
                            onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(largeText = it)))
                        }
                    }
                }

                item {
                    var openPickerDialog by remember {
                        mutableStateOf(false)
                    }
                    var showProgress by remember {
                        mutableStateOf(false)
                    }
                    RpcField(
                        value = smallImage,
                        label = R.string.small_image,
                        trailingIcon = {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_image),
                                contentDescription = "openGallery",
                                modifier = Modifier.clickable {
                                    openPickerDialog = true
                                })
                        },
                        content = {
                            ImagePicker(
                                visible = openPickerDialog,
                                onDismiss = { openPickerDialog = false },
                                showProgress = showProgress
                            ) { uri ->
                                val file = context.uriToFile(uri)
                                if (file != null) {
                                    showProgress = true
                                    onEvent(UiEvent.UploadImage(file) { result ->
                                        showProgress = false
                                        openPickerDialog = false
                                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(smallImage = result)))
                                    })
                                } else {
                                    openPickerDialog = false
                                }
                            }
                        }) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(smallImage = it)))
                    }
                }

                item {
                    AnimatedVisibility(visible = showSmallCoverArtPreview && smallImage.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp, 8.dp)
                        ) {
                            Text(
                                text = stringResource(id = R.string.small_image),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            AsyncImage(
                                model = coverArtPreviewUrl(smallImage),
                                contentDescription = null,
                                modifier = Modifier
                                    .size(120.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                                placeholder = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_image)),
                                error = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_broken_image))
                            )
                        }
                    }
                }

                item {
                    AnimatedVisibility(visible = smallImage.isNotBlank()) {
                        RpcField(
                            value = smallText,
                            label = R.string.small_text
                        ) {
                            onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(smallText = it)))
                        }
                    }
                }

                item {
                    RpcField(
                        value = type,
                        label = R.string.activity_type_label,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            Icon(
                                imageVector = if (uiState.activityTypeIsExpanded) ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up) else ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down),
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    onEvent(UiEvent.TriggerActivityTypeDropDownMenu)
                                })
                        }) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(type = it)))
                    }

                    DropdownMenu(
                        expanded = uiState.activityTypeIsExpanded, onDismissRequest = {
                            onEvent(UiEvent.TriggerActivityTypeDropDownMenu)
                        }, modifier = Modifier.fillMaxWidth()
                    ) {
                        Constants.ACTIVITY_TYPE.forEach { (label, value) ->
                            DropdownMenuItem(
                                text = {
                                    Text(text = label)
                                },
                                onClick = {
                                    onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(type = value.toString())))
                                    onEvent(UiEvent.TriggerActivityTypeDropDownMenu)
                                },
                            )
                        }
                    }
                }

                // ===== Console RPC Settings =====
                item {
                    var consolePlatformExpanded by remember { mutableStateOf(false) }
                    val consolePlatformIcon = if (consolePlatformExpanded) ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up) else ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)

                    RpcField(
                        value = consolePlatform,
                        label = R.string.activity_platform,
                        trailingIcon = {
                            Icon(
                                imageVector = consolePlatformIcon,
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    consolePlatformExpanded = !consolePlatformExpanded
                                }
                            )
                        },
                        content = {
                            DropdownMenu(
                                expanded = consolePlatformExpanded,
                                onDismissRequest = { consolePlatformExpanded = false },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Constants.ACTIVITY_PLATFORMS.forEach { (label, value) ->
                                    DropdownMenuItem(
                                        text = { Text(text = label) },
                                        onClick = {
                                            consolePlatform = value
                                            consolePlatformExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    ) { }
                }

                item {
                    var consoleActivityTypeExpanded by remember { mutableStateOf(false) }
                    val consoleActivityTypeIcon = if (consoleActivityTypeExpanded) ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up) else ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)

                    RpcField(
                        value = consoleActivityType,
                        label = R.string.activity_type_label,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            Icon(
                                imageVector = consoleActivityTypeIcon,
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    consoleActivityTypeExpanded = !consoleActivityTypeExpanded
                                }
                            )
                        },
                        content = {
                            DropdownMenu(
                                expanded = consoleActivityTypeExpanded,
                                onDismissRequest = { consoleActivityTypeExpanded = false },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Constants.ACTIVITY_TYPE.forEach { (label, value) ->
                                    DropdownMenuItem(
                                        text = { Text(text = label) },
                                        onClick = {
                                            consoleActivityType = value.toString()
                                            consoleActivityTypeExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    ) { }
                }

                item {
                    var consoleStatusExpanded by remember { mutableStateOf(false) }
                    val consoleStatusIcon = if (consoleStatusExpanded) ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up) else ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)

                    RpcField(
                        value = consoleStatus,
                        label = R.string.custom_activity_status,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            Icon(
                                imageVector = consoleStatusIcon,
                                contentDescription = null,
                                modifier = Modifier.clickable {
                                    consoleStatusExpanded = !consoleStatusExpanded
                                }
                            )
                        },
                        content = {
                            DropdownMenu(
                                expanded = consoleStatusExpanded,
                                onDismissRequest = { consoleStatusExpanded = false },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                (0 until Constants.ACTIVITY_STATUS.size()).forEach { i ->
                                    val resId = Constants.ACTIVITY_STATUS.keyAt(i)
                                    val value = Constants.ACTIVITY_STATUS.valueAt(i)
                                    DropdownMenuItem(
                                        text = { Text(text = stringResource(resId)) },
                                        onClick = {
                                            consoleStatus = value
                                            consoleStatusExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    ) { }
                }

                item {
                    SwitchBar(
                        title = stringResource(id = R.string.enable_timestamps),
                        isChecked = consoleEnableTimestamps,
                    ) {
                        consoleEnableTimestamps = !consoleEnableTimestamps
                    }
                }

                item {
                    SwitchBar(
                        title = stringResource(id = R.string.show_cover_art),
                        isChecked = consoleShowCoverArt,
                    ) {
                        consoleShowCoverArt = !consoleShowCoverArt
                    }
                }

                item {
                    RpcField(
                        value = consoleButton1Text,
                        label = R.string.button1_label,
                    ) {
                        consoleButton1Text = it
                    }
                }

                item {
                    AnimatedVisibility(visible = consoleButton1Text.isNotBlank()) {
                        RpcField(
                            value = consoleButton1Url,
                            label = R.string.button1_url,
                        ) {
                            consoleButton1Url = it
                        }
                    }
                }

                item {
                    RpcField(
                        value = consoleButton2Text,
                        label = R.string.button2_label,
                    ) {
                        consoleButton2Text = it
                    }
                }

                item {
                    AnimatedVisibility(visible = consoleButton2Text.isNotBlank()) {
                        RpcField(
                            value = consoleButton2Url,
                            label = R.string.button2_url,
                        ) {
                            consoleButton2Url = it
                        }
                    }
                }

                item {
                    AnimatedVisibility(visible = type == "1") {
                        val streamUrlInfoText = stringResource(id = R.string.stream_url_info)
                        RpcField(
                            value = url,
                            label = R.string.stream_url,
                            trailingIcon = {
                                Icon(
                                    imageVector = ImageVector.vectorResource(R.drawable.ic_info),
                                    contentDescription = null,
                                    modifier = Modifier.clickable {
                                        scope.launch {
                                            snackBarHostState.showSnackbar(
                                                message = streamUrlInfoText
                                            )
                                        }
                                    })
                            }
                        ) {
                            onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(url = it)))
                        }
                    }
                }

                item {
                    SwitchBar(
                        title = stringResource(id = R.string.enable_timestamps),
                        isChecked = customEnableTimestamps,
                    ) {
                        customEnableTimestamps = !customEnableTimestamps
                        // Persist into this instance's config so the service can honor it
                        // without affecting the built-in RPC or any other clone.
                        onEvent(
                            UiEvent.SetFieldsFromConfig(
                                uiState.rpcConfig.copy(enableTimestamps = customEnableTimestamps),
                            ),
                        )
                    }
                }

                item {
                    SwitchBar(
                        title = stringResource(id = R.string.custom_application_id),
                        isChecked = customUseAppId,
                    ) {
                        customUseAppId = !customUseAppId
                        onEvent(
                            UiEvent.SetFieldsFromConfig(
                                uiState.rpcConfig.copy(useCustomAppId = customUseAppId),
                            ),
                        )
                    }
                }

                item {
                    AnimatedVisibility(visible = customUseAppId) {
                        RpcField(
                            value = uiState.rpcConfig.applicationId,
                            label = R.string.custom_application_id,
                        ) {
                            onEvent(
                                UiEvent.SetFieldsFromConfig(
                                    uiState.rpcConfig.copy(applicationId = it),
                                ),
                            )
                        }
                    }
                }

                // ===== Copy Current RPC =====
                item {
                    androidx.compose.material3.OutlinedButton(
                        onClick = { showCopyPicker = true },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.Text(
                                text = stringResource(R.string.copy_to_custom_rpc),
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                    }
                }

                item {
                    // RPC Link Fields - Discord Social SDK URLs
                    RpcField(
                        value = detailsUrl,
                        label = R.string.rpc_details_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(detailsUrl = it)))
                    }
                    RpcField(
                        value = stateUrl,
                        label = R.string.rpc_state_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(stateUrl = it)))
                    }
                    RpcField(
                        value = largeUrl,
                        label = R.string.rpc_large_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(largeUrl = it)))
                    }
                    RpcField(
                        value = smallUrl,
                        label = R.string.rpc_small_url,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    ) {
                        onEvent(UiEvent.SetFieldsFromConfig(uiState.rpcConfig.copy(smallUrl = it)))
                    }
                    Spacer(modifier = Modifier.size(100.dp))
                }
            }
        } else {
            item {
                Text(
                    text = stringResource(id = R.string.rpc_tab_console_presets_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }

            item {
                Text(
                    text = stringResource(id = R.string.console_options_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }

            item {
                SwitchBar(
                    title = stringResource(id = R.string.enable_timestamps),
                    isChecked = consoleEnableTimestamps,
                ) {
                    consoleEnableTimestamps = !consoleEnableTimestamps
                    persistConsoleSettings()
                    applyConsoleSettingsIfRunning()
                }
            }

            item {
                SwitchBar(
                    title = stringResource(id = R.string.show_cover_art),
                    isChecked = consoleShowCoverArt,
                ) {
                    consoleShowCoverArt = !consoleShowCoverArt
                    persistConsoleSettings()
                    applyConsoleSettingsIfRunning()
                }
            }

            item {
                SwitchBar(
                    title = stringResource(id = R.string.console_auto_detect),
                    isChecked = consoleAutoDetect,
                ) {
                    consoleAutoDetect = !consoleAutoDetect
                    Prefs[Prefs.CONSOLE_RPC_AUTO_DETECT] = consoleAutoDetect
                }
            }

            item {
                SwitchBar(
                    title = stringResource(id = R.string.console_include_spoofed),
                    isChecked = consoleIncludeSpoofed,
                ) {
                    consoleIncludeSpoofed = !consoleIncludeSpoofed
                    Prefs[Prefs.CONSOLE_RPC_INCLUDE_SPOOFED] = consoleIncludeSpoofed
                }
            }

            item {
                Spacer(modifier = Modifier.size(24.dp))
            }

            item {
                androidx.compose.material3.OutlinedButton(
                    onClick = onPresetSelected,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                ) {
                    Text(text = stringResource(id = R.string.rpc_tab_back_to_settings))
                }
            }

            item {
                Spacer(modifier = Modifier.size(100.dp))
            }

            // ===== Console RPC Game List with Search (Bottom Priority) =====
            item {
                Text(
                    text = stringResource(id = R.string.console_games_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            item {
                androidx.compose.material3.OutlinedTextField(
                    state = consoleSearchTextState,
                    label = { Text(text = stringResource(id = R.string.search)) },
                    leadingIcon = {
                        Icon(
                            imageVector = ImageVector.vectorResource(R.drawable.ic_search),
                            contentDescription = stringResource(id = R.string.search)
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item {
                val games = if (consoleSearchText.isBlank()) {
                    uiState.consoleGames
                } else {
                    uiState.consoleGames.filter { it.game_title.contains(consoleSearchText, ignoreCase = true) }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (uiState.consoleGames.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(100.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "No games found",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else {
                        items(games, key = { it.game_title }) { game ->
                            val gameSelectedText = stringResource(R.string.console_game_selected, game.game_title)
                            ConsoleGameItem(
                                game = game,
                                selected = uiState.consoleSelectedGameTitle == game.game_title,
                                onClick = {
                                    onEvent(UiEvent.SetSelectedGameTitle(game.game_title))
                                    val startTs = if (consoleEnableTimestamps) System.currentTimeMillis().toString() else ""
                                    val endTs = if (consoleEnableTimestamps) (System.currentTimeMillis() + 3600000L).toString() else ""
                                    scope.launch {
                                        snackBarHostState.showSnackbar(gameSelectedText)
                                    }
                                    applyConsoleGame(
                                        game = game,
                                        startTs = startTs,
                                        endTs = endTs
                                    )
                                }
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { showGamesImportDialog = true }
                    ) {
                        Text(text = stringResource(R.string.console_import_games))
                    }
                    OutlinedButton(
                        onClick = { showGamesExportDialog = true }
                    ) {
                        Text(text = stringResource(R.string.console_export_games))
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.size(24.dp))
            }
        }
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

    // Hoist the composable string read into composable scope; onClick is not composable.
    val gamesFileName = stringResource(R.string.console_games_file_name)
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
                    text = stringResource(R.string.console_games_exported_desc, uiState.consoleGames.size)
                )
            },
            dismissButton = {
                TextButton(onClick = { showGamesExportDialog = false }) {
                    Text(text = stringResource(R.string.cancel))
                }
            }
        )
    }

    val presetToEdit = consolePresetBeingEdited
    if (consolePresetEditorOpen && presetToEdit != null) {
        val isSavedCustomPreset =
            !presetToEdit.builtIn && consoleCustomPresets.any { it.id == presetToEdit.id }
        ConsolePresetEditorDialog(
            initial = presetToEdit,
            onDismiss = { consolePresetEditorOpen = false },
            onSave = { saved ->
                ConsolePresetStore.upsert(saved)
                consoleCustomPresets = ConsolePresetStore.custom()
                consolePresetEditorOpen = false
                applyConsolePreset(saved, saved.name)
                consoleSelectedPresetId = saved.id
            },
            onDelete = if (!isSavedCustomPreset) null else ({
                ConsolePresetStore.delete(presetToEdit.id)
                consoleCustomPresets = ConsolePresetStore.custom()
                consolePresetEditorOpen = false
                if (consoleSelectedPresetId == presetToEdit.id) {
                    consoleSelectedPresetId = ""
                }
            }),
            pickLargeImage = { pickLargeCoverArt.launch(it) },
            pickSmallImage = { pickSmallCoverArt.launch(it) },
        )
    }

    if (showCopyPicker) {
        CopyRpcPickerDialog(
            configs = presenceConfigs,
            onDismiss = { showCopyPicker = false },
            onSelected = { onEvent(UiEvent.SetFieldsFromConfig(it)) },
        )
    }
}

/** Picker for copying any RPC config that is currently being shown into this editor. */
@Composable
private fun CopyRpcPickerDialog(
    configs: Map<String, RpcConfig>,
    onDismiss: () -> Unit,
    onSelected: (RpcConfig) -> Unit,
) {
    val context = LocalContext.current
    val instances = Prefs.getHomeRpcInstances()
    val sorted = configs.toList().sortedBy { (id, _) ->
        val index = instances.indexOfFirst { it.id == id }
        if (index >= 0) index else Int.MAX_VALUE
    }
    FrostedAlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.cancel))
            }
        },
        title = { Text(text = stringResource(R.string.copy_to_custom_rpc)) },
        text = {
            if (sorted.isEmpty()) {
                Text(text = stringResource(R.string.copy_to_custom_rpc_no_presence))
            } else {
                LazyColumn {
                    items(sorted, key = { it.first }) { (id, config) ->
                        val label = instances.firstOrNull { it.id == id }
                            ?.displayLabel(context)
                            ?: config.name.ifBlank { id }
                        val subtitle = buildString {
                            if (config.name.isNotBlank() && config.name != label) append(config.name)
                            if (config.details.isNotBlank()) {
                                if (isNotBlank()) append(" • ")
                                append(config.details)
                            }
                            if (config.state.isNotBlank()) {
                                if (isNotBlank()) append(" • ")
                                append(config.state)
                            }
                        }
                        Column {
                            SingleChoiceItem(text = label, selected = false) {
                                onDismiss()
                                onSelected(config)
                            }
                            if (subtitle.isNotBlank()) {
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 52.dp, bottom = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
    )
}

@Preview
@Composable
fun CustomRpcPreview() {
    CustomRPC(onBackPressed = {})
}

/**
 * A row in the Console RPC game list.
 *
 * Shows the game title and platform, marks the selected game, and displays cover art.
 */
@Composable
fun ConsoleGameItem(
    game: com.himyjan.kizzy.domain.model.Game,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val contentColor = if (selected) colorScheme.onPrimaryContainer else colorScheme.onSurface

    androidx.compose.material3.ElevatedCard(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
    ) {
        Row(
            modifier = Modifier
                .padding(12.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(60.dp)
                    .clip(RoundedCornerShape(8.dp))
            ) {
                AsyncImage(
                    model = game.large_image,
                    contentDescription = game.game_title,
                    modifier = Modifier
                        .size(60.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
                androidx.compose.animation.AnimatedVisibility(
                    visible = selected,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(CircleShape)
                        .background(colorScheme.primary)
                        .size(24.dp)
                ) {
                    Icon(
                        imageVector = ImageVector.vectorResource(R.drawable.ic_check),
                        contentDescription = stringResource(id = R.string.selected),
                        modifier = Modifier
                            .size(16.dp)
                            .padding(2.dp),
                        tint = colorScheme.onPrimary
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = game.game_title,
                    style = MaterialTheme.typography.titleMedium,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = game.platform,
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * A row in the Console RPC preset list.
 *
 * Shows the platform name and the Discord platform it reports, marks the
 * selected preset, and offers an edit action for the presets the user created.
 */
@Composable
fun ConsolePresetChip(
    preset: ConsolePreset,
    selected: Boolean,
    onClick: () -> Unit,
    onEdit: (() -> Unit)? = null,
) {
    val colorScheme = MaterialTheme.colorScheme
    val contentColor = if (selected) colorScheme.onPrimaryContainer else colorScheme.onSurface
    val name = if (preset.nameRes != 0) stringResource(preset.nameRes) else preset.name

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) colorScheme.primaryContainer else colorScheme.surfaceVariant
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = consolePresetIcon(preset),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = if (selected) colorScheme.onPrimaryContainer else colorScheme.onSurfaceVariant
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleMedium,
                color = contentColor
            )
            Text(
                text = preset.platform,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) {
                    colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                } else {
                    colorScheme.onSurfaceVariant
                }
            )
        }
        if (onEdit != null) {
            IconButton(onClick = onEdit) {
                Icon(
                    imageVector = ImageVector.vectorResource(R.drawable.ic_edit),
                    contentDescription = stringResource(id = R.string.console_preset_edit),
                    modifier = Modifier.size(20.dp),
                    tint = contentColor
                )
            }
        }
        if (selected) {
            Icon(
                imageVector = ImageVector.vectorResource(R.drawable.ic_check),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = colorScheme.onPrimaryContainer
            )
        }
    }
}

/**
 * Converts a cover art path/URL to a previewable HTTP(S) URL for AsyncImage.
 *
 * Attachment paths (e.g. "attachments/123/456.png") and external paths
 * (e.g. "external/123/456.png") are not valid HTTP URLs, so they are
 * converted to "https://media.discordapp.net/...". The "mp:" prefix is
 * stripped first. Plain http(s) URLs are returned as-is.
 */
private fun coverArtPreviewUrl(url: String?): String? {
    val trimmed = url?.trim() ?: return null
    val withoutMp = trimmed.removePrefix("mp:")
    return when {
        withoutMp.startsWith("attachments") || withoutMp.startsWith("external") ->
            "https://media.discordapp.net/$withoutMp"
        else -> withoutMp
    }
}

/** Returns the cover art logo URL for a given platform value, or empty string if none. */
private fun platformLogoUrl(platform: String): String = when (platform) {
    "xbox" -> PlatformIcons.XBOX_LINK
    "ps5" -> PlatformIcons.PS5_LINK
    "ps4" -> PlatformIcons.PS4_LINK
    "nintendo-switch-2" -> PlatformIcons.NINTENDO_SWITCH_2_LINK
    "android" -> PlatformIcons.ANDROID_LINK
    "ios" -> PlatformIcons.IOS_LINK
    "samsung" -> PlatformIcons.SAMSUNG_LINK
    "droideck" -> PlatformIcons.DROIDDECK_LINK
    "eden" -> PlatformIcons.EDEN_LINK
    else -> ""
}
