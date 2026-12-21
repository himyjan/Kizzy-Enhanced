/*
 *
 *  ****************-------------------------------------------------
 *  *  * Copyright (C) 2022
 *  *  * Home.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *****************************************************************
 *
 */

package com.himyjan.kizzy.feature_home

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.domain.rpc.VoiceRpcTurnState

import com.himyjan.kizzy.feature_home.feature_home.VoiceAssistantFab
import com.himyjan.kizzy.feature_home.feature_home.VoiceRpcHomeCardHost
import com.himyjan.kizzy.feature_home.feature_home.VoiceRpcViewModel

import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.Icon
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Menu
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import com.himyjan.kizzy.ui.frosted.frostedBackdrop
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil3.compose.AsyncImage
import com.himyjan.kizzy.domain.model.release.Release
import com.himyjan.kizzy.domain.model.toVersion
import com.himyjan.kizzy.domain.model.update.UpdateDownloadState
import com.himyjan.kizzy.domain.model.user.User
import com.himyjan.kizzy.feature_home.feature.HomeFeature
import com.himyjan.kizzy.feature_home.feature.homeFeaturesProvider
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.services.KizzyTileService
import com.himyjan.kizzy.feature_settings.SettingsDrawer
import com.himyjan.kizzy.navigation.AppRoute
import com.himyjan.kizzy.preference.BUILT_IN_INSTANCES
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RpcInstance
import com.himyjan.kizzy.preference.displayLabel
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.KSwitch
import com.himyjan.kizzy.ui.components.UpdateDialog
import com.himyjan.kizzy.ui.theme.LocalHasThemeBackground
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

// Distribution builds (Play) can't sideload APKs; link to their listing instead.
private const val PLAY_STORE_APP_URL = "https://play.google.com/store/apps/details?id=com.himyjan.kizzy.play"
private const val GITHUB_RELEASES_URL = "https://github.com/himyjan/Kizzy-Enhanced/releases"

// Walks wrapped Context instances to locate the hosting Activity for installer intents.
private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Home screen composable rendering built-in RPC feature cards and cloned RPC cards,
 * with clone creation, inline renaming, deletion, long-press drag-and-drop reordering,
 * navigation drawer controls, and OTA update dialogs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("DEPRECATION")
@Composable
fun Home(
    state: HomeScreenState,
    checkForUpdates: () -> Unit,
    updateState: StateFlow<UpdateDownloadState> = MutableStateFlow(UpdateDownloadState.Idle),
    onStartDeltaUpdate: (Release, Activity?) -> Unit = { _, _ -> },
    /** Starts an update using an explicit method (Entry delta / Delta / Full APK). */
    onStartUpdateByMethod: (
        release: Release,
        method: com.himyjan.kizzy.domain.model.update.UpdateMethod,
        activity: Activity?,
    ) -> Unit = { _, _, _ -> },
    onInstallApk: (File, Activity?) -> Unit = { _, _ -> },
    onDismissOtaState: () -> Unit = {},
    /** True for distributions that must upgrade via store/release links instead of APK install. */
    useStoreUpgradeLinks: Boolean = false,
    showBadge: Boolean,
    user: User?,
    navigateToProfile: () -> Unit,
    navigateToStyleAndAppearance: () -> Unit,
    navigateToLanguages: () -> Unit,
    navigateToAbout: () -> Unit,
    navigateToRpcSettings: () -> Unit,
    navigateToLogsScreen: () -> Unit,
    navigateTo: (AppRoute) -> Unit = {},
    /** Whether the device meets local-AI requirements; gates the Voice-to-RPC Home card. */
    voiceRpcEligible: Boolean = false,
    hasUsageAccess: MutableState<Boolean>,
    hasNotificationAccess: MutableState<Boolean>,
    enableUsageAccess: Boolean = false,
    onReloadHome: () -> Unit = {},
    viewModel: HomeScreenViewModel? = null,
    /** Full Idle background state; defaults keep previews and legacy call sites compiling. */
    fullIdleState: com.himyjan.kizzy.domain.idle.FullIdleUiState =
        com.himyjan.kizzy.domain.idle.FullIdleUiState(),
    onRequestToggleFullIdle: (Boolean) -> Unit = {},
    onConfirmHardIdle: () -> Unit = {},
    onDismissFullIdleDialog: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val hasThemeBackground = LocalHasThemeBackground.current
    val hostActivity = remember(ctx) { ctx.findActivity() }
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val rpcManager = remember(ctx) { RpcManager.getInstance(ctx) }
    val density = LocalDensity.current

    // Resolve localized string resources once in composition.
    val updateCheckText = stringResource(R.string.update_check_for_update)
    val noUpdatesText = stringResource(R.string.update_no_updates_available)
    val qsTileLabel = stringResource(R.string.qs_tile_label)
    val mediaRpcLabel = stringResource(R.string.media_rpc)
    val manualRpcLabel = stringResource(R.string.manual_rpc)
    val customRpcLabel = stringResource(R.string.custom_rpc)
    val learnMoreText = stringResource(R.string.learn_more)
    val saveText = stringResource(R.string.save)
    val cancelText = stringResource(android.R.string.cancel)
    val okText = stringResource(android.R.string.ok)

    // Dialog and selection state.
    var showUpdateDialog by remember { mutableStateOf(false) }
    var showAddRpcDialog by remember { mutableStateOf(false) }
    var selectedRpcType by remember { mutableStateOf<String?>(null) }
    var renamingTarget by remember { mutableStateOf<HomeFeature?>(null) }

    val currentOtaState by updateState.collectAsState(initial = UpdateDownloadState.Idle)

    // Navigation drawer state.
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    var drawerOpen by remember { mutableStateOf(false) }
    var isDrawerAnimating by remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        rememberTopAppBarState(),
        canScroll = { false },
    )

    val builtInIds = remember { BUILT_IN_INSTANCES.mapTo(hashSetOf()) { it.id } }

    // Ordered clone-only instances used as the source of truth during drag reordering.
    val rpcInstances = remember {
        mutableStateOf(emptyList<RpcInstance>(), neverEqualPolicy()).apply {
            value = Prefs.getHomeRpcInstances().filterNot { it.id in builtInIds }
        }
    }

    // Active drag gesture state for clone cards.
    var isDragging by remember { mutableStateOf(false) }
    var draggedInstanceId by remember { mutableStateOf<String?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    // Card height (84.dp) + LazyColumn verticalArrangement spacing (12.dp).
    val rowHeightPx = remember(density) { with(density) { 84.dp.toPx() } }
    val spacingPx = remember(density) { with(density) { 12.dp.toPx() } }
    val itemPitchPx = rowHeightPx + spacingPx
    val swapThresholdPx = itemPitchPx * 0.5f

    val prefsMap by Prefs.prefsState.collectAsState(initial = emptyMap<String, Any?>())

    // Persists the current in-memory clone ordering to Prefs.
    fun commitInstancesToPrefs() {
        Prefs.reorderHomeRpcInstances(rpcInstances.value)
    }

    // Refreshes clone instances from Prefs only when no drag gesture is in progress.
    fun syncInstancesFromPrefs() {
        if (isDragging) return
        val latestClones = Prefs.getHomeRpcInstances().filterNot { it.id in builtInIds }
        rpcInstances.value = latestClones
    }

    // Keep local clone order aligned with Prefs updates outside active drag gestures.
    LaunchedEffect(prefsMap, isDragging) {
        if (!isDragging) {
            syncInstancesFromPrefs()
        }
    }

    // Retrieve full HomeFeature items with live RPC running state and callbacks.
    val features = homeFeaturesProvider(
        prefsMap = prefsMap,
        navigateTo = navigateTo,
        hasUsageAccess = hasUsageAccess,
        hasNotificationAccess = hasNotificationAccess,
        enableUsageAccess = enableUsageAccess,
        userVerified = user?.verified == true,
        onAddInstance = { instance ->
            Prefs.addHomeRpcInstance(instance)
            syncInstancesFromPrefs()
        },
        onDeleteInstance = { instanceId ->
            Prefs.deleteHomeRpcInstance(instanceId)
            syncInstancesFromPrefs()
        },
        onReorder = { instances ->
            Prefs.reorderHomeRpcInstances(instances)
            syncInstancesFromPrefs()
        },
    )

    // Keep built-in items in place and order clone items according to rpcInstances.
    val displayFeatures = remember(features, rpcInstances.value) {
        val featureById = features.associateBy { it.instanceId }
        val builtIns = features.filter { !it.isDeletable && !it.isAddButton }
        val orderedClones = rpcInstances.value.mapNotNull { inst ->
            val baseFeature = featureById[inst.id] ?: return@mapNotNull null
            val resolvedTitle = inst.label.ifBlank { inst.displayLabel(ctx) }.ifBlank { baseFeature.title }
            baseFeature.copy(
                title = resolvedTitle,
                isDeletable = true,
            )
        }
        val trackedIds = rpcInstances.value.mapTo(hashSetOf()) { it.id }
        val remainingClones = features.filter {
            it.isDeletable && !it.isAddButton && it.instanceId !in trackedIds
        }
        builtIns + orderedClones + remainingClones
    }

    // Creates a new clone RPC instance, adds it to UI state immediately, and persists it.
    fun addCloneRpc(type: String) {
        val baseLabel = when (type) {
            "media_rpc" -> mediaRpcLabel
            "manual_rpc" -> manualRpcLabel
            "custom_rpc" -> customRpcLabel
            else -> type
        }
        val existingCount = rpcInstances.value.count {  it.type == type }
        val label = if (existingCount > 0) {
            "$baseLabel #${existingCount + 1}"
        } else {
            baseLabel
        }
        val newInstance = RpcInstance(
            id = RpcInstance.newId(type),
            type = type,
            label = label,
            oauthIndex = Prefs.getRoundRobinOAuthIndex(existingCount),
        )
        if (rpcInstances.value.none { it.id == newInstance.id }) {
            rpcInstances.value = rpcInstances.value + listOf(newInstance)
        }
        Prefs.addHomeRpcInstance(newInstance)
    }

    // Renames a clone instance in memory and persists the updated list.
    fun renameCloneRpc(target: HomeFeature, newLabel: String) {
        val trimmed = newLabel.trim()
        if (trimmed.isEmpty() || target.instanceId.isBlank()) return

        val idx = rpcInstances.value.indexOfFirst { it.id == target.instanceId }
        if (idx >= 0) {
            val updated = rpcInstances.value.toMutableList()
            updated[idx] = updated[idx].copy(label = trimmed)
            rpcInstances.value = updated
            commitInstancesToPrefs()
        }
    }

    // Deletes a clone instance, invokes its feature cleanup callback, and persists deletion.
    fun deleteCloneRpc(target: HomeFeature) {
        if (target.instanceId.isBlank()) return
        // Built-in instances (including App Detection) can never be deleted.
        if (target.instanceId in builtInIds) return
        rpcInstances.value = rpcInstances.value.filter { it.id != target.instanceId }
        target.onDelete()
        Prefs.deleteHomeRpcInstance(target.instanceId)
        commitInstancesToPrefs()
    }

    // Refresh active RPC service statuses and persisted clone list when returning to Home.
    OnLifecycleEvent { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) {
            rpcManager.refreshFromServices()
            syncInstancesFromPrefs()
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            val frostedEnabled = com.himyjan.kizzy.ui.theme.LocalFrostedGlassEnabled.current
            val frostedSpec = com.himyjan.kizzy.ui.frosted.LocalFrostedGlassSpec.current
            ModalDrawerSheet(
                modifier = Modifier
                    .width(300.dp)
                    // Frosted glass: blur content behind the drawer and clip to the sheet edge.
                    .then(
                        if (frostedEnabled) {
                            Modifier.frostedBackdrop(
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(
                                    topEnd = frostedSpec.cornerRadius,
                                    bottomEnd = frostedSpec.cornerRadius,
                                ),
                                blurRadiusPx = frostedSpec.blurRadiusPx,
                                enabled = true,
                            )
                        } else {
                            Modifier
                        },
                    ),
                // Translucent when frosted so the blurred backdrop reads through; keep the
                // previous near-opaque tint when a custom background is active but glass is off.
                drawerContainerColor = when {
                    frostedEnabled -> MaterialTheme.colorScheme.surface.copy(alpha = frostedSpec.surfaceAlpha)
                    hasThemeBackground -> MaterialTheme.colorScheme.surface.copy(alpha = 0.90f)
                    else -> MaterialTheme.colorScheme.surface
                },
            ) {
                SettingsDrawer(
                    user = user,
                    showKizzyQuickieRequestItem = !LocalInspectionMode.current && !KizzyTileService.tileAdded.value,
                    onRequestAddTile = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val cn = ComponentName(ctx, KizzyTileService::class.java)
                            val sbm = ctx.getSystemService(StatusBarManager::class.java)
                            sbm?.requestAddTileService(
                                cn,
                                qsTileLabel,
                                Icon.createWithResource(ctx, R.drawable.ic_tile_play),
                                {},
                                {},
                            )
                        }
                    },
                    navigateToProfile = navigateToProfile,
                    navigateToStyleAndAppearance = navigateToStyleAndAppearance,
                    navigateToLanguages = navigateToLanguages,
                    navigateToAbout = navigateToAbout,
                    navigateToRpcSettings = navigateToRpcSettings,
                    navigateToLogsScreen = navigateToLogsScreen,
                )
            }
        },
    ) {
        // Scaffold with Edge-to-Edge layout, top bar, and safe padding values.
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                LargeTopAppBar(
                    title = {
                        val displayName = user?.globalName ?: user?.username ?: ""
                        Text(
                            text = stringResource(id = R.string.welcome) +
                                    if (displayName.isNotEmpty()) ", $displayName" else "",
                            style = MaterialTheme.typography.headlineMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                if (!isDrawerAnimating) {
                                    isDrawerAnimating = true
                                    val targetOpen = !drawerOpen
                                    scope.launch {
                                        try {
                                            if (targetOpen) {
                                                drawerState.open()
                                            } else {
                                                drawerState.close()
                                            }
                                        } finally {
                                            drawerOpen = targetOpen
                                            isDrawerAnimating = false
                                        }
                                    }
                                }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Menu,
                                contentDescription = "Open navigation drawer",
                            )
                        }
                    },
                    actions = {
                        val onUpdateClick = {
                            Toast.makeText(ctx, updateCheckText, Toast.LENGTH_SHORT).show()
                            checkForUpdates()
                            showUpdateDialog = true
                        }

                        // Local AI / Voice-to-RPC entry point. Kept lightweight: opens the
                        // AssistantScreen destination which owns model + permission UI.
                        IconButton(
                            onClick = { navigateTo(AppRoute.Assistant) },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_auto_awesome),
                                contentDescription = "Local AI Voice Assistant",
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))

                        if (showBadge) {
                            BadgedBox(
                                badge = {
                                    Badge(
                                        modifier = Modifier
                                            .offset(8.dp, (-14).dp)
                                            .size(8.dp)
                                            .clip(CircleShape),
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError,
                                    )
                                },
                            ) {
                                Icon(
                                    imageVector = ImageVector.vectorResource(R.drawable.ic_update),
                                    contentDescription = "Check for updates",
                                    modifier = Modifier.clickable(onClick = onUpdateClick),
                                )
                            }
                        } else {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_update),
                                contentDescription = "Check for updates",
                                modifier = Modifier.clickable(onClick = onUpdateClick),
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        IconButton(onClick = navigateToProfile) {
                            val avatarImage = user?.getAvatarImage()
                            if (user != null && avatarImage != null) {
                                AsyncImage(
                                    model = avatarImage,
                                    modifier = Modifier
                                        .size(52.dp)
                                        .border(
                                            2.dp,
                                            MaterialTheme.colorScheme.secondaryContainer,
                                            CircleShape,
                                        )
                                        .clip(CircleShape),
                                    placeholder = painterResource(R.drawable.error_avatar),
                                    contentDescription = user.username,
                                )
                            } else {
                                Icon(
                                    imageVector = ImageVector.vectorResource(R.drawable.ic_person),
                                    contentDescription = "Profile",
                                )
                            }
                        }
                    },
                    // The default top-app-bar container is opaque `surface`, which hides
                    // the custom background behind the status bar and welcome header.
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = if (hasThemeBackground) {
                            Color.Transparent
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        scrolledContainerColor = if (hasThemeBackground) {
                            Color.Transparent
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                    ),
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { paddingValues ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .imePadding(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Full Idle toggle first, outside all drag handles so its switch and
                // confirmation dialog never participate in clone reorder gestures.
                item(key = "full_idle_background") {
                    com.himyjan.kizzy.feature_home.idle.HomeIdleBackgroundSection(
                        state = fullIdleState,
                        onRequestToggle = onRequestToggleFullIdle,
                        onConfirmHardIdle = onConfirmHardIdle,
                        onDismissDialog = onDismissFullIdleDialog,
                    )
                }

                item(key = "features_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(id = R.string.features),
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        FilledTonalButton(
                            onClick = { showAddRpcDialog = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_home_add_rpc),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = stringResource(R.string.home_add_rpc))
                        }
                    }
                }

                items(
                    items = displayFeatures,
                    key = { feature ->
                        if (feature.instanceId.isNotBlank()) {
                            feature.instanceId
                        } else {
                            "builtin_${feature.title}_${feature.route.hashCode()}"
                        }
                    },
                ) { item ->
                    val isItemDragging = item.isDeletable &&
                            item.instanceId.isNotBlank() &&
                            item.instanceId == draggedInstanceId

                    // Swap adjacent clone items in rpcInstances once vertical drag crosses half pitch.
                    val handleDragDelta: (Float) -> Unit = { deltaY ->
                        if (isDragging && draggedInstanceId == item.instanceId) {
                            dragOffsetY += deltaY
                            val currentCloneIdx = rpcInstances.value.indexOfFirst { it.id == item.instanceId }
                            if (currentCloneIdx >= 0) {
                                val updated = rpcInstances.value.toMutableList()
                                if (dragOffsetY > swapThresholdPx && currentCloneIdx < updated.size - 1) {
                                    val targetIdx = currentCloneIdx + 1
                                    val moved = updated.removeAt(currentCloneIdx)
                                    updated.add(targetIdx, moved)
                                    rpcInstances.value = updated
                                    dragOffsetY -= itemPitchPx
                                } else if (dragOffsetY < -swapThresholdPx && currentCloneIdx > 0) {
                                    val targetIdx = currentCloneIdx - 1
                                    val moved = updated.removeAt(currentCloneIdx)
                                    updated.add(targetIdx, moved)
                                    rpcInstances.value = updated
                                    dragOffsetY += itemPitchPx
                                }
                            }
                        }
                    }

                    // Reset drag state and persist the reordered clone list when the gesture finishes or cancels.
                    val finishDrag: () -> Unit = {
                        if (draggedInstanceId == item.instanceId || isDragging) {
                            draggedInstanceId = null
                            dragOffsetY = 0f
                            isDragging = false
                            commitInstancesToPrefs()
                        }
                    }

                    val cardContent: @Composable () -> Unit = {
                        FeatureCard(
                            feature = item,
                            isDragging = isItemDragging,
                            dragOffsetY = if (isItemDragging) dragOffsetY else 0f,
                            onDragStart = {
                                if (item.isDeletable && item.instanceId.isNotBlank()) {
                                    isDragging = true
                                    draggedInstanceId = item.instanceId
                                    dragOffsetY = 0f
                                }
                            },
                            onDragDelta = handleDragDelta,
                            onDragEnd = finishDrag,
                            onToggle = { item.onCheckedChange(!item.isChecked) },
                            onRename = { renamingTarget = item },
                            onDelete = { deleteCloneRpc(item) },
                        )
                    }

                    if (item.tooltipText.isNotBlank()) {
                        TooltipBox(
                            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                                positioning = TooltipAnchorPosition.Above,
                            ),
                            state = rememberTooltipState(),
                            tooltip = {
                                RichTooltip(
                                    title = {
                                        Text(item.title, style = MaterialTheme.typography.titleMedium)
                                    },
                                    text = { Text(item.tooltipText) },
                                    action = {
                                        if (item.featureDocsLink.isNotBlank()) {
                                            TextButton(onClick = { uriHandler.openUri(item.featureDocsLink) }) {
                                                Text(text = learnMoreText)
                                            }
                                        }
                                    },
                                )
                            },
                            content = cardContent,
                        )
                    } else {
                        cardContent()
                    }
                }
            }

            // Dialog for renaming a cloned RPC instance.
            renamingTarget?.let { target ->
                val nameState = rememberTextFieldState(initialText = target.title)
                LaunchedEffect(target.instanceId, target.title) {
                    nameState.setTextAndPlaceCursorAtEnd(target.title)
                }

                FrostedAlertDialog(
                    onDismissRequest = { renamingTarget = null },
                    title = { Text(text = "Rename RPC") },
                    text = {
                        TextField(
                            state = nameState,
                            label = { Text(text = "Name") },
                            lineLimits = TextFieldLineLimits.SingleLine,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                val updatedName = nameState.text.toString()
                                val currentTarget = target
                                renamingTarget = null
                                renameCloneRpc(currentTarget, updatedName)
                            },
                        ) {
                            Text(text = saveText)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { renamingTarget = null }) {
                            Text(text = cancelText)
                        }
                    },
                )
            }

            // Dialog for adding a new Media, Manual, or Custom RPC clone instance.
            if (showAddRpcDialog) {
                val dismissAddDialog = {
                    showAddRpcDialog = false
                    selectedRpcType = null
                }

                FrostedAlertDialog(
                    onDismissRequest = dismissAddDialog,
                    title = { Text(text = stringResource(R.string.home_add_rpc)) },
                    text = {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = stringResource(R.string.add_rpc_select_type),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            // Only Manual RPC can be added. App Detection RPC is a single
                            // built-in card; Media/Custom capabilities are reachable via
                            // Manual RPC's per-instance media-data toggle and overrides.
                            RpcTypeRow(
                                type = "manual_rpc",
                                label = manualRpcLabel,
                                selectedRpcType = selectedRpcType,
                                onSelect = { selectedRpcType = it },
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = selectedRpcType != null,
                            onClick = {
                                val type = selectedRpcType ?: return@TextButton
                                dismissAddDialog()
                                addCloneRpc(type)
                            },
                        ) {
                            Text(text = okText)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = dismissAddDialog) {
                            Text(text = cancelText)
                        }
                    },
                )
            }

            // Release dialog when a newer version is available.
            if (state is HomeScreenState.LoadingCompleted && showUpdateDialog) {
                val needUpdate = state.release.toVersion()
                    .whetherNeedUpdate(BuildConfig.VERSION_NAME.toVersion())
                if (needUpdate) {
                    with(state.release) {
                        UpdateDialog(
                            newVersionPublishDate = publishedAt ?: "",
                            newVersionSize = assets?.getOrNull(0)?.size ?: 0,
                            newVersionLog = body ?: "",
                            // Never hand an APK URL to the dialog: the DownloadManager install
                            // path is broken (downloads to Downloads/, installs from cacheDir
                            // which was never written). The verified OTA path
                            // (downloadAndPrepareUpdate) handles download + install for
                            // GitHub builds. For Play builds, playStoreUrl opens the store.
                            apkUrl = null,
                            playStoreUrl = if (useStoreUpgradeLinks) PLAY_STORE_APP_URL else null,
                            releasePageUrl = GITHUB_RELEASES_URL,
                            hasEntryDelta = entryDeltas.any { entry ->
                                val candidateAbis = android.os.Build.SUPPORTED_ABIS.orEmpty().toList()
                                val matchedAbi = candidateAbis.firstOrNull { apks.containsKey(it) }
                                    ?: apks.keys.firstOrNull()
                                    ?: candidateAbis.firstOrNull()
                                    ?: "universal"
                                entry.toVersionCode == versionCode && entry.abi.equals(matchedAbi, ignoreCase = true)
                            },
                            hasDelta = deltas.any { delta ->
                                val candidateAbis = android.os.Build.SUPPORTED_ABIS.orEmpty().toList()
                                val matchedAbi = candidateAbis.firstOrNull { apks.containsKey(it) }
                                    ?: apks.keys.firstOrNull()
                                    ?: candidateAbis.firstOrNull()
                                    ?: "universal"
                                delta.toVersionCode == versionCode && delta.abi.equals(matchedAbi, ignoreCase = true)
                            },
                            // Manual OTA method buttons: map the components-local enum to the
                            // domain enum and dispatch through the host callback.
                            onUpdateByMethod = { method ->
                                val domainMethod = when (method) {
                                    com.himyjan.kizzy.ui.components.UpdateMethod.ENTRY ->
                                        com.himyjan.kizzy.domain.model.update.UpdateMethod.ENTRY
                                    com.himyjan.kizzy.ui.components.UpdateMethod.DELTA ->
                                        com.himyjan.kizzy.domain.model.update.UpdateMethod.DELTA
                                    com.himyjan.kizzy.ui.components.UpdateMethod.FULL_APK ->
                                        com.himyjan.kizzy.domain.model.update.UpdateMethod.FULL_APK
                                }
                                onStartUpdateByMethod(this@with, domainMethod, hostActivity)
                                showUpdateDialog = false
                            },
                            onDismissRequest = { showUpdateDialog = false },
                        )
                    }
                } else {
                    LaunchedEffect(state.release.tagName, showUpdateDialog) {
                        Toast.makeText(ctx, noUpdatesText, Toast.LENGTH_SHORT).show()
                        showUpdateDialog = false
                    }
                }
            }

            // Delta / full-APK OTA preparation, ready-to-install, and error dialogs.
            when (val ota = currentOtaState) {
                is UpdateDownloadState.Progress -> {
                    val stageText = when (ota.stage) {
                        UpdateDownloadState.Progress.Stage.DOWNLOADING_DELTA -> stringResource(R.string.ota_stage_downloading_delta)
                        UpdateDownloadState.Progress.Stage.APPLYING_DELTA -> stringResource(R.string.ota_stage_applying_delta)
                        UpdateDownloadState.Progress.Stage.DOWNLOADING_ENTRY_BUNDLE -> stringResource(R.string.ota_stage_downloading_entry_bundle)
                        UpdateDownloadState.Progress.Stage.APPLYING_ENTRY_DELTA -> stringResource(R.string.ota_stage_applying_entry_delta)
                        UpdateDownloadState.Progress.Stage.REBUILDING_APK -> stringResource(R.string.ota_stage_rebuilding_apk)
                        UpdateDownloadState.Progress.Stage.DOWNLOADING_FULL_APK -> stringResource(R.string.ota_stage_downloading_update)
                        UpdateDownloadState.Progress.Stage.VERIFYING_CHECKSUM -> stringResource(R.string.ota_stage_verifying_checksum)
                    }
                    FrostedAlertDialog(
                        onDismissRequest = {
                            onDismissOtaState()
                            showUpdateDialog = false
                        },
                        title = {
                            Text(text = stageText)
                        },
                        text = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = stageText,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                // Best practice: a single LinearWavyProgressIndicator handles both
                                // states. Float.NaN signals indeterminate (wavy animation), and a
                                // concrete 0..1 value transitions smoothly to determinate progress.
                                val progress = ota.totalBytes?.let { total ->
                                    ota.bytesRead.toFloat() / total.toFloat()
                                }?.coerceIn(0f, 1f) ?: Float.NaN
                                LinearWavyProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                val totalBytes = ota.totalBytes
                                val bytesRead = ota.bytesRead
                                val progressDetailText = if (totalBytes != null && totalBytes > 0L) {
                                    val pct = ((bytesRead.toDouble() / totalBytes.toDouble()) * 100.0)
                                        .coerceIn(0.0, 100.0)
                                        .toInt()
                                    val readMb = bytesRead / (1024.0 * 1024.0)
                                    val totalMb = totalBytes / (1024.0 * 1024.0)
                                    String.format(java.util.Locale.US, "%.1f / %.1f MB (%d%%)", readMb, totalMb, pct)
                                } else if (bytesRead > 0L) {
                                    val readMb = bytesRead / (1024.0 * 1024.0)
                                    String.format(java.util.Locale.US, "%.1f MB", readMb)
                                } else {
                                    null
                                }
                                if (progressDetailText != null) {
                                    Text(
                                        text = progressDetailText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        confirmButton = {},
                        dismissButton = {
                            TextButton(
                                onClick = {
                                    onDismissOtaState()
                                    showUpdateDialog = false
                                },
                            ) {
                                Text(text = cancelText)
                            }
                        },
                    )
                }

                is UpdateDownloadState.ReadyToInstall -> {
                    FrostedAlertDialog(
                        onDismissRequest = {
                            onDismissOtaState()
                            showUpdateDialog = false
                        },
                        title = { Text(text = stringResource(R.string.ota_update_ready)) },
                        text = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.ota_ready_to_install, ota.versionName, ota.versionCode),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = stringResource(
                                        if (ota.usedDelta) R.string.ota_reconstructed_delta
                                        else R.string.ota_full_apk_verified
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    showUpdateDialog = false
                                    onInstallApk(java.io.File(ota.apkAbsolutePath), hostActivity)
                                },
                            ) {
                                Text(text = stringResource(R.string.ota_install))
                            }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = {
                                    onDismissOtaState()
                                    showUpdateDialog = false
                                },
                            ) {
                                Text(text = cancelText)
                            }
                        },
                    )
                }

                is UpdateDownloadState.Failed -> {
                    FrostedAlertDialog(
                        onDismissRequest = {
                            onDismissOtaState()
                            showUpdateDialog = false
                        },
                        title = {
                            Text(text = stringResource(R.string.ota_update_error))
                        },
                        text = {
                            Text(
                                text = ota.reason,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    onDismissOtaState()
                                    showUpdateDialog = false
                                },
                            ) {
                                Text(text = okText)
                            }
                        },
                    )
                }

                else -> Unit
            }

            // Update status card: progress, fallback banner, install action.
            viewModel?.let { vm ->
                UpdateStatusCard(
                    viewModel = vm,
                    onRetryPrepare = {
                        vm.getLatestUpdate(force = true)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }

    // ┌─────────────────────────────────────────────────────────────────────┐
    // │ Floating Voice Assistant Button + Jetpacker-style Popup Bottom Sheet  │
    // │ Opens a live ModalBottomSheet over Home with VoiceRpcTurnState and  │
    // │ quick Stop / Full Assistant actions.                                │
    // └─────────────────────────────────────────────────────────────────────┘
    val voiceRpcViewModel: VoiceRpcViewModel = hiltViewModel()
    val voiceUiState by voiceRpcViewModel.uiState.collectAsStateWithLifecycle()
    var showAssistantSheet by remember { mutableStateOf(false) }
    // Capture Compose context explicitly so Activity rationale checks never collide with Kotlin context().
    val assistantContext = LocalContext.current
    // Request RECORD_AUDIO permission when starting a voice turn from the sheet.
    val audioPermissionLauncher = rememberLauncherForActivityResult(contract = ActivityResultContracts.RequestPermission()) { isGranted -> val activity = assistantContext as? Activity; val shouldShowRationale = activity?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) ?: false; voiceRpcViewModel.onPermissionResult(isGranted = isGranted, shouldShowRationale = shouldShowRationale) }
    // Map active VoiceRpcTurnState values to concise status text inside the sheet.
    val assistantStatusText = when (val turn = voiceUiState.turnState) { VoiceRpcTurnState.Listening -> "Listening for voice command..."; is VoiceRpcTurnState.DownloadingModel -> "Downloading model (${turn.bytesDownloaded / (1024 * 1024)} MB)..."; is VoiceRpcTurnState.Transcribing -> "Heard: ${turn.partialText}"; is VoiceRpcTurnState.ExecutingTool -> "Running ${turn.toolName}..."; is VoiceRpcTurnState.StreamingResponse -> turn.partialReply; is VoiceRpcTurnState.Completed -> turn.reply.ifBlank { "Updated from: ${turn.transcript}" }; is VoiceRpcTurnState.Failed -> turn.reason; null -> if (voiceUiState.isSpeakingConfirmation) "Speaking confirmation..." else "Ready for voice RPC command" }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) { VoiceAssistantFab(onVoiceTriggered = { showAssistantSheet = true; voiceRpcViewModel.onVoiceRpcTriggered(onRequestSystemPermission = { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }) }, modifier = Modifier.padding(16.dp).padding(bottom = 32.dp)) }
    if (showAssistantSheet) {
        var textReplyInput by remember { mutableStateOf("") }
        val activeReplyText = when (val turn = voiceUiState.turnState) {
            is VoiceRpcTurnState.StreamingResponse -> turn.partialReply.ifBlank { voiceUiState.lastReply.orEmpty() }
            is VoiceRpcTurnState.Completed -> turn.reply.ifBlank { voiceUiState.lastReply.orEmpty() }
            else -> voiceUiState.lastReply.orEmpty()
        }
        val sendTextReply = {
            val trimmed = textReplyInput.trim()
            if (trimmed.isNotEmpty()) {
                voiceRpcViewModel.submitTextCommand(trimmed)
                textReplyInput = ""
            }
        }
        @OptIn(ExperimentalMaterial3Api::class)
        ModalBottomSheet(onDismissRequest = { voiceRpcViewModel.stopVoiceListening(); showAssistantSheet = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text = "Voice RPC Assistant", style = MaterialTheme.typography.titleMedium)
                Text(text = assistantStatusText, style = MaterialTheme.typography.bodyMedium)
                // Dedicated agent reply area so streamed/completed responses stay visible inside the popup sheet.
                Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(text = "Agent Reply", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Text(text = activeReplyText.ifBlank { "No agent reply yet. Speak or type a command below." }, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                // Text reply / fallback command input inside the bottom sheet for typed interaction.
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(value = textReplyInput, onValueChange = { textReplyInput = it }, modifier = Modifier.weight(1f), singleLine = true, placeholder = { Text("Type command or reply...") }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { sendTextReply() }))
                    Button(onClick = sendTextReply, enabled = textReplyInput.isNotBlank()) { Text("Send") }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { voiceRpcViewModel.stopVoiceListening() }, modifier = Modifier.weight(1f)) { Text("Stop") }
                    Button(onClick = { voiceRpcViewModel.stopVoiceListening(); showAssistantSheet = false; navigateTo(AppRoute.Assistant) }, modifier = Modifier.weight(1f)) { Text("Full Assistant") }
                }
            }
        }
    }
}

@Composable
private fun RpcTypeRow(
    type: String,
    label: String,
    selectedRpcType: String?,
    onSelect: (String) -> Unit,
) {
    val isSelected = selectedRpcType == type
    val iconRes = when (type) {
        "media_rpc" -> R.drawable.ic_media_rpc
        "manual_rpc" -> R.drawable.ic_manual_rpc
        "custom_rpc" -> R.drawable.ic_custom_rpc
        else -> R.drawable.ic_home_add_rpc
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect(type) }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = ImageVector.vectorResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isSelected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.weight(1f))
        if (isSelected) {
            Text(text = "✓", color = MaterialTheme.colorScheme.primary)
        }
    }
    HorizontalDivider(modifier = Modifier.fillMaxWidth())
}

@Composable
private fun FeatureCard(
    feature: HomeFeature,
    isDragging: Boolean = false,
    dragOffsetY: Float = 0f,
    onDragStart: () -> Unit = {},
    onDragDelta: (Float) -> Unit = {},
    onDragEnd: () -> Unit = {},
    onToggle: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    // Keep drag callbacks fresh across list swaps without restarting pointerInput.
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDragDelta by rememberUpdatedState(onDragDelta)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)

    val containerColor = if (feature.isChecked) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (feature.isChecked) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    val brush = remember(containerColor) {
        Brush.linearGradient(
            listOf(
                containerColor,
                containerColor.copy(alpha = 0.8f),
                containerColor.copy(alpha = 0.6f),
            ),
        )
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .zIndex(if (isDragging) 2f else 0f)
            .graphicsLayer {
                translationY = if (isDragging) dragOffsetY else 0f
            }
            .fillMaxWidth()
            .height(84.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(brush = brush)
            .clickable(enabled = feature.route != null) {
                feature.route?.let { feature.onClick(it) }
            }
            .padding(start = 22.dp, end = 12.dp, top = 16.dp, bottom = 16.dp),
    ) {
        Icon(
            painter = painterResource(id = feature.icon),
            contentDescription = null,
            modifier = Modifier.size(40.dp),
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = feature.title,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.W500),
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // Per-instance media-data toggle (Manual RPC cards only). Independent from
        // the main on/off switch: toggling one never affects the other.
        if (feature.showSecondarySwitch) {
            Spacer(modifier = Modifier.width(6.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = feature.secondaryLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor,
                    maxLines = 1,
                )
                Switch(
                    checked = feature.isSecondaryChecked,
                    onCheckedChange = { checked -> feature.onSecondaryCheckedChange(checked) },
                )
            }
        }
        if (feature.showSwitch) {
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.height(48.dp),
            ) {
                Switch(
                    checked = feature.isChecked,
                    onCheckedChange = { onToggle() },
                )
            }
        }
        // Inline rename, long-press drag handle, and delete controls for cloned RPC cards.
        if (feature.isDeletable && !feature.isAddButton) {
            Spacer(modifier = Modifier.width(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                IconButton(
                    onClick = onRename,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Text(
                            text = "✎",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                            color = contentColor,
                        )
                    }
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .pointerInput(feature.instanceId) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { currentOnDragStart() },
                                onDragEnd = { currentOnDragEnd() },
                                onDragCancel = { currentOnDragEnd() },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    currentOnDragDelta(dragAmount.y)
                                },
                            )
                        },
                ) {
                    Text(
                        text = "☰",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        color = contentColor,
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Text(
                            text = "\u2716",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OnLifecycleEvent(onEvent: (owner: LifecycleOwner, event: Lifecycle.Event) -> Unit) {
    val eventHandler = rememberUpdatedState(onEvent)
    val lifecycleOwner by rememberUpdatedState(LocalLifecycleOwner.current)

    DisposableEffect(lifecycleOwner) {
        val lifecycle = lifecycleOwner.lifecycle
        val observer = LifecycleEventObserver { owner, event ->
            eventHandler.value(owner, event)
        }

        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
        }
    }
}

@Preview
@Composable
fun HomeScreenPreview() {
    val previewUpdateState = remember { MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle) }
    Home(
        state = HomeScreenState.Loading,
        checkForUpdates = {},
        updateState = previewUpdateState,
        showBadge = true,
        user = fakeUser,
        navigateToProfile = {},
        navigateToStyleAndAppearance = {},
        navigateToLanguages = {},
        navigateToAbout = {},
        navigateToRpcSettings = {},
        navigateToLogsScreen = {},
        navigateTo = {},
        hasUsageAccess = remember { mutableStateOf(false) },
        hasNotificationAccess = remember { mutableStateOf(false) },
    )
}

val fakeUser = User(
    accentColor = null,
    avatar = null,
    avatarDecoration = null,
    badges = null,
    banner = null,
    bannerColor = null,
    discriminator = "3050",
    id = null,
    publicFlags = null,
    username = "yzziK",
    special = null,
    verified = false,
    nitro = true,
    bio = "Hello 👋",
)