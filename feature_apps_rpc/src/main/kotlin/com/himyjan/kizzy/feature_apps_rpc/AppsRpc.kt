package com.himyjan.kizzy.feature_apps_rpc

import com.himyjan.kizzy.ui.theme.screenTopAppBarColors

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.data.utils.AppsInfo
import com.himyjan.kizzy.data.utils.uriToFile
import coil3.compose.AsyncImage
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.ActivityTypeChip
import com.himyjan.kizzy.ui.components.AppsItem
import com.himyjan.kizzy.ui.components.BackButton
import com.himyjan.kizzy.ui.components.SearchBar
import com.himyjan.kizzy.ui.components.Subtitle
import com.himyjan.kizzy.ui.components.SwitchBar
import com.himyjan.kizzy.ui.components.RpcField
import com.himyjan.kizzy.ui.components.RpcFieldWithCompletions
import com.himyjan.kizzy.data.rpc.TemplateKeys
import com.himyjan.kizzy.ui.components.preference.PreferenceSwitch
import com.himyjan.kizzy.ui.components.preference.PreferencesHint
import com.himyjan.kizzy.ui.theme.LocalWindowWidthState
import com.himyjan.kizzy.ui.theme.LocalFoldingState
import com.himyjan.kizzy.ui.theme.FoldingUiState

/** Template completions for App Detection RPC overrides (uses {{app_name}}, {{battery}}, {{playback}}). */
private val appDetectionCompletions = listOf(
    TemplateKeys.APP_NAME to R.string.completion_app_name_short,
    TemplateKeys.BATTERY to R.string.completion_battery,
    TemplateKeys.PLAYBACK to R.string.completion_playback,
)

/** Preview URL for a Discord asset key or external artwork URL (mirrors Manual RPC). */
private fun appDetectionCoverArtPreviewUrl(url: String?): String? {
    val value = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) {
        return value
    }
    val asset = value.removePrefix("mp:")
    return when {
        // Uploaded images are stored as mp:attachments/<channel>/<attachment>/<file>.
        asset.startsWith("attachments/", ignoreCase = true) -> {
            val path = asset.substringAfter("attachments/").substringBefore('?')
            if (path.isBlank()) null else "https://cdn.discordapp.com/attachments/$path"
        }
        // Signed external asset keys cannot be previewed without their CDN signature.
        asset.startsWith("external/", ignoreCase = true) -> null
        else -> "https://cdn.discordapp.com/app-assets/$asset"
    }
}

/** A dropdown-backed RpcField mirroring the Manual RPC activity-type/status/platform pickers. */
@Composable
private fun AppDetectionDropdownField(
    value: String,
    labelRes: Int,
    options: Map<String, String>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSelect: (String) -> Unit,
    onTextChange: (String) -> Unit,
) {
    val arrow = if (expanded) R.drawable.ic_keyboard_arrow_up else R.drawable.ic_keyboard_arrow_down
    val display = options[value] ?: value
    RpcField(
        value = display,
        label = labelRes,
        trailingIcon = {
            Icon(
                imageVector = ImageVector.vectorResource(arrow),
                contentDescription = null,
                modifier = Modifier.clickable { onToggleExpanded() },
            )
        },
        content = {
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = onToggleExpanded,
                modifier = Modifier.fillMaxWidth(),
            ) {
                options.forEach { (key, optionLabel) ->
                    DropdownMenuItem(
                        text = { Text(optionLabel) },
                        onClick = { onSelect(key) },
                    )
                }
            }
        },
    ) { onTextChange(it) }
}

/**
 * Screen for configuring per-app Rich Presence detection and toggling [RpcType.AppDetectionRpc].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsRPC(
    state: AppsState,
    updateAppEnabled: (String) -> Unit,
    selectAllApps: () -> Unit,
    deselectAllApps: () -> Unit,
    onAppActivityTypeChanged: (String, Int?) -> Unit = { _, _ -> },
    activityType: Int = ActivityTypeResolver.DEFAULT_TYPE,
    onBackPressed: () -> Unit,
    hasUsageAccess: Boolean,
    enableUsageAccess: Boolean = false,
    // App Detection RPC override callbacks (parallel to Manual RPC override solution).
    onTemplateNameChanged: (String) -> Unit = {},
    onTemplateDetailsChanged: (String) -> Unit = {},
    onTemplateStateChanged: (String) -> Unit = {},
    onEnableTimestampsChanged: (Boolean) -> Unit = {},
    onShowAppIconChanged: (Boolean) -> Unit = {},
    onUseButtonsChanged: (Boolean) -> Unit = {},
    onButton1TextChanged: (String) -> Unit = {},
    onButton1UrlChanged: (String) -> Unit = {},
    onButton2TextChanged: (String) -> Unit = {},
    onButton2UrlChanged: (String) -> Unit = {},
    onUseCustomAppIdChanged: (Boolean) -> Unit = {},
    onCustomAppIdChanged: (String) -> Unit = {},
    onStatusChanged: (String) -> Unit = {},
    onLargeImageChanged: (String) -> Unit = {},
    onSmallImageChanged: (String) -> Unit = {},
    onLargeTextChanged: (String) -> Unit = {},
    onSmallTextChanged: (String) -> Unit = {},
    onStreamUrlChanged: (String) -> Unit = {},
    onDetailsUrlChanged: (String) -> Unit = {},
    onStateUrlChanged: (String) -> Unit = {},
    onLargeUrlChanged: (String) -> Unit = {},
    onSmallUrlChanged: (String) -> Unit = {},
    onPartyIdChanged: (String) -> Unit = {},
    onPartyCurrentSizeChanged: (String) -> Unit = {},
    onPartyMaxSizeChanged: (String) -> Unit = {},
    onSecretsJoinChanged: (String) -> Unit = {},
    onSecretsSpectateChanged: (String) -> Unit = {},
    onSecretsMatchChanged: (String) -> Unit = {},
    onFlagsChanged: (String) -> Unit = {},
    onTimestampCustomStartChanged: (String) -> Unit = {},
    onTimestampCustomEndChanged: (String) -> Unit = {},
    onActivityTypeChanged: (String) -> Unit = {},
    onPlatformChanged: (String) -> Unit = {},
    onToggleActivityTypeExpanded: () -> Unit = {},
    onToggleStatusExpanded: () -> Unit = {},
    onTogglePlatformExpanded: () -> Unit = {},
    onUploadImage: (java.io.File, (String?) -> Unit) -> Unit = { _, cb -> cb(null) },
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        rememberTopAppBarState(),
        canScroll = { true },
    )
    val context = LocalContext.current
    val rpcManager = remember(context) { RpcManager.getInstance(context) }
    val activeRpc by rpcManager.activeRpc.collectAsStateWithLifecycle()
    val serviceEnabled = RpcType.AppDetectionRpc in activeRpc

    // Read existing window width state from SettingsProvider (no new dependency needed).
    val widthSizeClass = LocalWindowWidthState.current
    val foldingState = LocalFoldingState.current
    val useTwoPane = widthSizeClass == WindowWidthSizeClass.Expanded || foldingState.isBookPosture

    LaunchedEffect(rpcManager) {
        rpcManager.refreshFromServices()
    }

    var searchText by remember { mutableStateOf("") }
    var isSearchBarVisible by remember { mutableStateOf(false) }

    val filteredApps = remember(state.apps, searchText) {
        val query = searchText.trim()
        if (query.isEmpty()) {
            state.apps
        } else {
            state.apps.filter { app ->
                app.name.contains(query, ignoreCase = true) ||
                        app.pkg.contains(query, ignoreCase = true)
            }
        }
    }

    // Scaffold with Edge-to-Edge layout, top bar (search bar), nested scroll, and safe padding values.
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            Column {
                LargeTopAppBar(
                    colors = screenTopAppBarColors(),
                    title = {
                        Text(
                            text = stringResource(id = R.string.app_detection_rpc),
                            style = MaterialTheme.typography.headlineMedium,
                        )
                    },
                    navigationIcon = { BackButton(onClick = onBackPressed) },
                    actions = {
                        IconButton(
                            onClick = {
                                isSearchBarVisible = !isSearchBarVisible
                                if (!isSearchBarVisible) searchText = ""
                            },
                        ) {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_search),
                                contentDescription = stringResource(id = R.string.search),
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
                AnimatedVisibility(visible = isSearchBarVisible) {
                    SearchBar(
                        text = searchText,
                        onTextChanged = { searchText = it },
                        onClose = {
                            isSearchBarVisible = false
                            searchText = ""
                        },
                        placeholder = stringResource(id = R.string.search_placeholder),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        },
    ) { paddingValues ->
        if (useTwoPane) {
            // Two-pane layout for tablets, foldables (expanded), and desktop windows.
            // Left pane: app list / settings. Right pane: preview / detail.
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

            Row(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
                Column(
                    modifier = Modifier
                        .weight(0.45f)
                        .fillMaxHeight(),
                ) {
                    AppsListContent(
                        state = state,
                        updateAppEnabled = updateAppEnabled,
                        onAppActivityTypeChanged = onAppActivityTypeChanged,
                        activityType = activityType,
                        filteredApps = filteredApps,
                        enableUsageAccess = enableUsageAccess,
                        hasUsageAccess = hasUsageAccess,
                        context = context,
                        rpcManager = rpcManager,
                        serviceEnabled = serviceEnabled,
                        selectAllApps = selectAllApps,
                        deselectAllApps = deselectAllApps,
                    )
                }
                if (hingePaddingDp > 0.dp) {
                    Spacer(modifier = Modifier.width(hingePaddingDp + 8.dp))
                }
                Column(
                    modifier = Modifier
                        .weight(0.55f)
                        .fillMaxHeight(),
                ) {
                    // Right pane placeholder: preview / detail area for expanded layout.
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.apps_rpc_detail_placeholder),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            // Single-column layout for compact phones.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                if (state.isLoading) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularWavyProgressIndicator(progress = { Float.NaN })
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        if (enableUsageAccess) {
                            item(key = "usage_access_hint") {
                                AnimatedVisibility(visible = !hasUsageAccess) {
                                    PreferencesHint(
                                        title = stringResource(id = R.string.usage_access),
                                        description = stringResource(id = R.string.usage_access_desc),
                                        icon = ImageVector.vectorResource(R.drawable.ic_apps_outage),
                                    ) {
                                        openUsageAccessSettingsSafely(context)
                                    }
                                }
                            }
                        }

                        item(key = "enable_apps_rpc_switch") {
                            SwitchBar(
                                title = stringResource(id = R.string.enable_app_detection_rpc),
                                isChecked = serviceEnabled,
                                enabled = enableUsageAccess && hasUsageAccess,
                            ) {
                                val nextEnabled = !serviceEnabled
                                if (nextEnabled) {
                                    if (enableUsageAccess && !hasUsageAccess) {
                                        openUsageAccessSettingsSafely(context)
                                        return@SwitchBar
                                    }
                                    rpcManager.switchTo(RpcType.AppDetectionRpc, add = true)
                                } else {
                                    rpcManager.stopRpcTypes(setOf(RpcType.AppDetectionRpc))
                                }
                            }
                        }

                        item(key = "apps_select_all_buttons") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(15.dp, 8.dp)
                            ) {
                                TextButton(
                                    onClick = { selectAllApps() },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(text = stringResource(id = R.string.turn_on_all_apps))
                                }
                                TextButton(
                                    onClick = { deselectAllApps() },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(text = stringResource(id = R.string.turn_off_all_apps))
                                }
                            }
                        }

                        // App Detection RPC override settings (parallel to Manual RPC).
                        item(key = "app_detection_overrides_header") {
                            Subtitle(text = stringResource(R.string.advanced_settings))
                        }

                        item(key = "app_detection_template_name") {
                            RpcFieldWithCompletions(
                                value = state.templateName,
                                label = R.string.activity_name_label,
                                onValueChange = onTemplateNameChanged,
                                completionList = appDetectionCompletions,
                            )
                        }

                        item(key = "app_detection_template_details") {
                            RpcFieldWithCompletions(
                                value = state.templateDetails,
                                label = R.string.activity_details_label,
                                onValueChange = onTemplateDetailsChanged,
                                completionList = appDetectionCompletions,
                            )
                        }

                        item(key = "app_detection_template_state") {
                            RpcFieldWithCompletions(
                                value = state.templateState,
                                label = R.string.activity_state_label,
                                onValueChange = onTemplateStateChanged,
                                completionList = appDetectionCompletions,
                            )
                        }

                        item(key = "app_detection_activity_type") {
                            AppDetectionDropdownField(
                                value = state.activityTypeStr,
                                labelRes = R.string.activity_type_label,
                                options = Constants.ACTIVITY_TYPE.entries.associate { it.value.toString() to it.key },
                                expanded = state.isActivityTypeExpanded,
                                onToggleExpanded = onToggleActivityTypeExpanded,
                                onSelect = onActivityTypeChanged,
                                onTextChange = onActivityTypeChanged,
                            )
                        }

                        item(key = "app_detection_status") {
                            AppDetectionDropdownField(
                                value = state.status,
                                labelRes = R.string.custom_activity_status,
                                options = (0 until Constants.ACTIVITY_STATUS.size()).associate { i ->
                                    Constants.ACTIVITY_STATUS.valueAt(i) to stringResource(Constants.ACTIVITY_STATUS.keyAt(i))
                                },
                                expanded = state.isStatusExpanded,
                                onToggleExpanded = onToggleStatusExpanded,
                                onSelect = onStatusChanged,
                                onTextChange = onStatusChanged,
                            )
                        }

                        item(key = "app_detection_platform") {
                            AppDetectionDropdownField(
                                value = state.platform,
                                labelRes = R.string.activity_platform,
                                options = mapOf(
                                    "" to stringResource(R.string.platform_none_desktop),
                                    "desktop" to stringResource(R.string.platform_desktop),
                                    "web" to stringResource(R.string.platform_web),
                                    "android" to stringResource(R.string.platform_android),
                                    "ios" to stringResource(R.string.platform_ios),
                                    "xbox" to stringResource(R.string.platform_xbox),
                                    "ps4" to stringResource(R.string.platform_ps4),
                                    "ps5" to stringResource(R.string.platform_ps5),
                                ),
                                expanded = state.isPlatformExpanded,
                                onToggleExpanded = onTogglePlatformExpanded,
                                onSelect = onPlatformChanged,
                                onTextChange = onPlatformChanged,
                            )
                        }

                        item(key = "app_detection_enable_timestamps") {
                            PreferenceSwitch(
                                title = stringResource(R.string.enable_timestamps),
                                isChecked = state.enableTimestamps,
                                onClick = { onEnableTimestampsChanged(!state.enableTimestamps) },
                            )
                        }

                        item(key = "app_detection_timestamp_start") {
                            RpcField(
                                value = state.timestampCustomStart,
                                label = R.string.start_timestamp_ms,
                                onValueChange = onTimestampCustomStartChanged,
                            )
                        }
                        item(key = "app_detection_timestamp_end") {
                            RpcField(
                                value = state.timestampCustomEnd,
                                label = R.string.end_timestamp_ms,
                                onValueChange = onTimestampCustomEndChanged,
                            )
                        }

                        item(key = "app_detection_show_app_icon") {
                            PreferenceSwitch(
                                title = stringResource(R.string.show_app_icon),
                                isChecked = state.showAppIcon,
                                onClick = { onShowAppIconChanged(!state.showAppIcon) },
                            )
                        }

                        item(key = "app_detection_use_buttons") {
                            PreferenceSwitch(
                                title = stringResource(R.string.use_custom_buttons),
                                isChecked = state.useButtons,
                                onClick = { onUseButtonsChanged(!state.useButtons) },
                            )
                        }

                        if (state.useButtons) {
                            item(key = "app_detection_button1") {
                                RpcField(
                                    value = state.button1Text,
                                    label = R.string.button1_label,
                                    onValueChange = onButton1TextChanged,
                                )
                            }
                            item(key = "app_detection_button1_url") {
                                RpcField(
                                    value = state.button1Url,
                                    label = R.string.button1_url,
                                    onValueChange = onButton1UrlChanged,
                                )
                            }
                            item(key = "app_detection_button2") {
                                RpcField(
                                    value = state.button2Text,
                                    label = R.string.button2_label,
                                    onValueChange = onButton2TextChanged,
                                )
                            }
                            item(key = "app_detection_button2_url") {
                                RpcField(
                                    value = state.button2Url,
                                    label = R.string.button2_url,
                                    onValueChange = onButton2UrlChanged,
                                )
                            }
                        }

                        item(key = "app_detection_custom_app_id") {
                            PreferenceSwitch(
                                title = stringResource(R.string.custom_application_id),
                                description = stringResource(R.string.custom_application_id_desc),
                                isChecked = state.useCustomAppId,
                                onClick = { onUseCustomAppIdChanged(!state.useCustomAppId) },
                            )
                        }

                        if (state.useCustomAppId) {
                            item(key = "app_detection_application_id") {
                                RpcField(
                                    value = state.customAppId,
                                    label = R.string.application_id,
                                    onValueChange = onCustomAppIdChanged,
                                )
                            }
                        }

                        // Large image with pick + preview (mirrors Manual RPC).
                        item(key = "app_detection_large_image") {
                            var openPicker by remember { mutableStateOf(false) }
                            var showProgress by remember { mutableStateOf(false) }
                            val ctx = LocalContext.current
                            RpcField(
                                value = state.largeImage,
                                label = R.string.large_image,
                                trailingIcon = {
                                    Icon(
                                        imageVector = ImageVector.vectorResource(R.drawable.ic_image),
                                        contentDescription = "openGallery",
                                        modifier = Modifier.size(20.dp).clickable { openPicker = true },
                                    )
                                },
                                content = {
                                    com.himyjan.kizzy.feature_apps_rpc.components.ImagePicker(
                                        visible = openPicker,
                                        onDismiss = { openPicker = false },
                                        showProgress = showProgress,
                                    ) { uri ->
                                        val file = ctx.uriToFile(uri) ?: return@ImagePicker
                                        showProgress = true
                                        onUploadImage(file) { result ->
                                            showProgress = false
                                            openPicker = false
                                            if (result != null) onLargeImageChanged(result)
                                        }
                                    }
                                },
                            ) { onLargeImageChanged(it) }
                        }
                        item(key = "app_detection_large_image_preview") {
                            AnimatedVisibility(visible = state.largeImage.isNotBlank()) {
                                coil3.compose.AsyncImage(
                                    model = appDetectionCoverArtPreviewUrl(state.largeImage),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(horizontal = 16.dp, vertical = 8.dp)
                                        .size(200.dp)
                                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)),
                                    error = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_broken_image)),
                                )
                            }
                        }

                        // Small image with pick + preview (mirrors Manual RPC).
                        item(key = "app_detection_small_image") {
                            var openPicker by remember { mutableStateOf(false) }
                            var showProgress by remember { mutableStateOf(false) }
                            val ctx = LocalContext.current
                            RpcField(
                                value = state.smallImage,
                                label = R.string.small_image,
                                trailingIcon = {
                                    Icon(
                                        imageVector = ImageVector.vectorResource(R.drawable.ic_image),
                                        contentDescription = "openGallery",
                                        modifier = Modifier.size(20.dp).clickable { openPicker = true },
                                    )
                                },
                                content = {
                                    com.himyjan.kizzy.feature_apps_rpc.components.ImagePicker(
                                        visible = openPicker,
                                        onDismiss = { openPicker = false },
                                        showProgress = showProgress,
                                    ) { uri ->
                                        val file = ctx.uriToFile(uri) ?: return@ImagePicker
                                        showProgress = true
                                        onUploadImage(file) { result ->
                                            showProgress = false
                                            openPicker = false
                                            if (result != null) onSmallImageChanged(result)
                                        }
                                    }
                                },
                            ) { onSmallImageChanged(it) }
                        }
                        item(key = "app_detection_small_image_preview") {
                            AnimatedVisibility(visible = state.smallImage.isNotBlank()) {
                                coil3.compose.AsyncImage(
                                    model = appDetectionCoverArtPreviewUrl(state.smallImage),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(horizontal = 16.dp, vertical = 8.dp)
                                        .size(200.dp)
                                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)),
                                    error = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_broken_image)),
                                )
                            }
                        }

                        item(key = "app_detection_large_text") {
                            RpcField(value = state.largeText, label = R.string.large_text, onValueChange = onLargeTextChanged)
                        }
                        item(key = "app_detection_small_text") {
                            RpcField(value = state.smallText, label = R.string.small_text, onValueChange = onSmallTextChanged)
                        }
                        item(key = "app_detection_stream_url") {
                            RpcField(value = state.streamUrl, label = R.string.stream_url, onValueChange = onStreamUrlChanged)
                        }
                        item(key = "app_detection_details_url") {
                            RpcField(value = state.detailsUrl, label = R.string.rpc_details_url, onValueChange = onDetailsUrlChanged)
                        }
                        item(key = "app_detection_state_url") {
                            RpcField(value = state.stateUrl, label = R.string.rpc_state_url, onValueChange = onStateUrlChanged)
                        }
                        item(key = "app_detection_large_url") {
                            RpcField(value = state.largeUrl, label = R.string.rpc_large_url, onValueChange = onLargeUrlChanged)
                        }
                        item(key = "app_detection_small_url") {
                            RpcField(value = state.smallUrl, label = R.string.rpc_small_url, onValueChange = onSmallUrlChanged)
                        }
                        item(key = "app_detection_party_id") {
                            RpcField(value = state.partyId, label = R.string.party_id, onValueChange = onPartyIdChanged)
                        }
                        item(key = "app_detection_party_current") {
                            RpcField(value = state.partyCurrentSize, label = R.string.party_current_label, onValueChange = onPartyCurrentSizeChanged)
                        }
                        item(key = "app_detection_party_max") {
                            RpcField(value = state.partyMaxSize, label = R.string.party_max, onValueChange = onPartyMaxSizeChanged)
                        }
                        item(key = "app_detection_secrets_join") {
                            RpcField(value = state.secretsJoin, label = R.string.secrets_join, onValueChange = onSecretsJoinChanged)
                        }
                        item(key = "app_detection_secrets_spectate") {
                            RpcField(value = state.secretsSpectate, label = R.string.secrets_spectate, onValueChange = onSecretsSpectateChanged)
                        }
                        item(key = "app_detection_secrets_match") {
                            RpcField(value = state.secretsMatch, label = R.string.secrets_match, onValueChange = onSecretsMatchChanged)
                        }
                        item(key = "app_detection_flags") {
                            RpcField(value = state.flags, label = R.string.activity_flags, onValueChange = onFlagsChanged)
                        }

                        items(
                            count = filteredApps.size,
                            key = { index -> filteredApps[index].pkg },
                        ) { index ->
                            val app = filteredApps[index]
                            AppsItem(
                                name = app.name,
                                pkg = app.pkg,
                                isChecked = state.enabledApps[app.pkg] ?: false,
                                onClick = { updateAppEnabled(app.pkg) }
                            ) {
                                ActivityTypeChip(
                                    selectedTypeId = state.activityTypes[app.pkg],
                                    detectedTypeId = ActivityTypeResolver.knownType(app.pkg) ?: activityType,
                                    onSelect = { onAppActivityTypeChanged(app.pkg, it) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun openUsageAccessSettingsSafely(context: Context) {
    val packageUri = Uri.fromParts("package", context.packageName, null)
    val candidates = buildList {
        add(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
    }

    for (intent in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) != null) {
            val started = runCatching { context.startActivity(intent) }.isSuccess
            if (started) return
        }
    }

    Toast.makeText(
        context,
        context.getString(R.string.usage_access),
        Toast.LENGTH_SHORT,
    ).show()
}

/**
 * Extracted app-list content used in both single-column (phone) and left pane (expanded) layouts.
 * Keeping this as a separate composable ensures state (e.g., search text, toggles) is preserved
 * when switching between one-pane and two-pane layouts on rotation or multi-window resize.
 */
@Composable
private fun AppsListContent(
    state: AppsState,
    updateAppEnabled: (String) -> Unit,
    onAppActivityTypeChanged: (String, Int?) -> Unit,
    activityType: Int,
    filteredApps: List<AppsInfo>,
    enableUsageAccess: Boolean,
    hasUsageAccess: Boolean,
    context: Context,
    rpcManager: RpcManager,
    serviceEnabled: Boolean,
    selectAllApps: () -> Unit,
    deselectAllApps: () -> Unit,
) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        if (enableUsageAccess) {
            item(key = "usage_access_hint") {
                AnimatedVisibility(visible = !hasUsageAccess) {
                    PreferencesHint(
                        title = stringResource(id = R.string.usage_access),
                        description = stringResource(id = R.string.usage_access_desc),
                        icon = ImageVector.vectorResource(R.drawable.ic_apps_outage),
                    ) {
                        openUsageAccessSettingsSafely(context)
                    }
                }
            }
        }

        item(key = "enable_apps_rpc_switch") {
            SwitchBar(
                title = stringResource(id = R.string.enable_app_detection_rpc),
                isChecked = serviceEnabled,
                enabled = enableUsageAccess && hasUsageAccess,
            ) {
                val nextEnabled = !serviceEnabled
                if (nextEnabled) {
                    if (enableUsageAccess && !hasUsageAccess) {
                        openUsageAccessSettingsSafely(context)
                        return@SwitchBar
                    }
                    rpcManager.switchTo(RpcType.AppDetectionRpc, add = true)
                } else {
                    rpcManager.stopRpcTypes(setOf(RpcType.AppDetectionRpc))
                }
            }
        }

        item(key = "apps_select_all_buttons") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(15.dp, 8.dp)
            ) {
                TextButton(
                    onClick = { selectAllApps() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = stringResource(id = R.string.turn_on_all_apps))
                }
                TextButton(
                    onClick = { deselectAllApps() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = stringResource(id = R.string.turn_off_all_apps))
                }
            }
        }

        items(
            count = filteredApps.size,
            key = { index -> filteredApps[index].pkg },
        ) { index ->
            val app = filteredApps[index]
            AppsItem(
                name = app.name,
                pkg = app.pkg,
                isChecked = state.enabledApps[app.pkg] ?: false,
                onClick = { updateAppEnabled(app.pkg) }
            ) {
                ActivityTypeChip(
                    selectedTypeId = state.activityTypes[app.pkg],
                    detectedTypeId = ActivityTypeResolver.knownType(app.pkg) ?: activityType,
                    onSelect = { onAppActivityTypeChanged(app.pkg, it) },
                )
            }
        }
    }
}
