/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Copyright (C) 2022 Kizzy-Enhanced
 *  *  ******************************************************************
 *
 */

package com.himyjan.kizzy

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import kotlinx.coroutines.launch
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.himyjan.kizzy.domain.model.toVersion
import com.himyjan.kizzy.assistant.ui.AssistantScreen
import com.himyjan.kizzy.assistant.checkLocalAiEligibility
import com.himyjan.kizzy.navigation.AppRoute
import com.himyjan.kizzy.navigation.ResultEventBus
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.feature_about.about.About
import com.himyjan.kizzy.feature_about.about.Credits
import com.himyjan.kizzy.feature_about.about.CreditsScreenViewModel
import com.himyjan.kizzy.feature_apps_rpc.AppsRPC
import com.himyjan.kizzy.feature_apps_rpc.AppsScreenViewModel
import com.himyjan.kizzy.feature_custom_rpc.CustomRPC
import com.himyjan.kizzy.feature_custom_rpc.CustomScreenViewModel
import com.himyjan.kizzy.feature_home.Home
import com.himyjan.kizzy.feature_home.HomeScreenViewModel
import com.himyjan.kizzy.feature_home.idle.FullIdleViewModel
import com.himyjan.kizzy.feature_logs.LogScreen
import com.himyjan.kizzy.feature_logs.LogsViewModel
import com.himyjan.kizzy.feature_media_rpc.MediaRPC
import com.himyjan.kizzy.feature_media_rpc.MediaScreenViewModel
import com.himyjan.kizzy.feature_profile.ui.component.RpcPreviewScreen
import com.himyjan.kizzy.feature_profile.ui.component.RpcPreviewViewModel
import com.himyjan.kizzy.feature_profile.ui.user.UserScreen
import com.himyjan.kizzy.feature_profile.ui.user.UserState
import com.himyjan.kizzy.feature_profile.ui.user.UserViewModel
import com.himyjan.kizzy.feature_settings.language.Language
import com.himyjan.kizzy.feature_settings.rpc_settings.LeaderboardSettings
import com.himyjan.kizzy.feature_settings.rpc_settings.ProfileWidgetBoardScreen
import com.himyjan.kizzy.feature_settings.rpc_settings.ProfileWidgetBoardViewModel
import com.himyjan.kizzy.feature_settings.rpc_settings.RpcSettings
import com.himyjan.kizzy.feature_settings.rpc_settings.WidgetOAuthLauncher
import com.himyjan.kizzy.feature_settings.style.Appearance
import com.himyjan.kizzy.feature_settings.style.DarkThemePreferences
import com.himyjan.kizzy.feature_startup.StartUp
import com.himyjan.kizzy.feature_manual_rpc.ManualRpcScreen
import com.himyjan.kizzy.feature_manual_rpc.ManualRpcViewmodel
import com.himyjan.kizzy.feature_manual_rpc.apps.ManualRpcAppsScreen

/**
 * Root Navigation 3 host composable for Kizzy.
 *
 * Best practices applied (see inline comments):
 *   1. Back stack as explicit state — `rememberNavBackStack` is the single
 *      source of truth. All navigation (push/pop/replace) mutates it directly.
 *   2. ViewModels scoped per back-stack entry —
 *      [rememberViewModelStoreNavEntryDecorator] ensures each [NavEntry]
 *      gets its own ViewModel instance that survives configuration changes
 *      but is cleared when the entry is popped.
 *   3. SaveableState per entry —
 *      [rememberSaveableStateHolderNavEntryDecorator] restores UI state
 *      across process death.
 *   4. Result cleanup on flow reset — [ResultEventBus.removeAllResults] is
 *      called on logout to prevent stale result values from leaking between
 *      flows.
 *   5. Scene-ready structure — For tablet/foldable layouts, replace
 *      [entryProvider] with [scene] blocks (see TODO below) to enable
 *      list-detail layouts without duplicating navigation graphs.
 *
 * @param enableUsageAccess Whether Usage Access (PACKAGE_USAGE_STATS) is available for this flavor.
 * @param usageAccessStatus Whether the Usage Access permission is granted.
 * @param notificationListenerAccess Whether the Notification Listener permission is granted.
 * @param batteryOptimizationStatus Whether battery optimization is disabled for Kizzy.
 * @param authTabLauncher Launcher for the auth tab (WebView login).
 * @param onBindAuthTabCallback Callback to bind the auth tab callback.
 */
@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun Kizzy(
    enableUsageAccess: Boolean = BuildConfig.ENABLE_USAGE_ACCESS,
    usageAccessStatus: MutableState<Boolean>,
    notificationListenerAccess: MutableState<Boolean>,
    batteryOptimizationStatus: MutableState<Boolean>,
    authTabLauncher: ActivityResultLauncher<Intent>? = null,
    onBindAuthTabCallback: (((Int, Intent?) -> Unit) -> Unit)? = null,
) {
    MaterialTheme {
        val appContext = LocalContext.current.applicationContext
        // ┌─────────────────────────────────────────────────────────────────┐
        // │ Back stack — explicit state, single source of truth             │
        // └─────────────────────────────────────────────────────────────────┘
        // rememberNavBackStack owns the NavBackStack<AppRoute>. Mutating it
        // (clear/add/removeLastOrNull) triggers recomposition of NavDisplay.
        // Always starts at AppRoute.Setup as a safe placeholder; the real
        // start route is resolved in LaunchedEffect below once DataStore is
        // ready. We intentionally do NOT render NavHost until navReady=true
        // so returning users never flash the Setup page before going to Home.
        val backStack = rememberNavBackStack(AppRoute.Setup)

        // Guards NavHost rendering until the start route has been resolved
        // from DataStore. Prevents showing Setup to returning users on cold
        // / warm restart while prefs load asynchronously.
        var navReady by remember { mutableStateOf<Boolean>(false) }

        // ┌─────────────────────────────────────────────────────────────────┐
        // │ Result event bus — cleared on flow reset                        │
        // └─────────────────────────────────────────────────────────────────┘
        // Caches Navigation 3 result values. Call removeAllResults() on
        // logout/onboarding reset so stale results cannot leak into the
        // next flow.
        val resultBus = remember { ResultEventBus() }

        // Prefs starts empty until DataStore is read. Deciding the start route
        // here would use the default (IS_FIRST_LAUNCHED = true) on every cold
        // start and send returning users back to Setup/Login. Start with Setup
        // as a safe placeholder, then swap the root to Home once prefs are ready.
        LaunchedEffect(Unit) {
            Prefs.awaitInitialized()
            android.util.Log.d(
                "KizzyStart",
                "prefsReady firstLaunched=${Prefs[Prefs.IS_FIRST_LAUNCHED, true]} stack=${backStack.size} root=${backStack.lastOrNull()}",
            )
            val isFirstLaunched = Prefs[Prefs.IS_FIRST_LAUNCHED, true]
            val hasValidToken = Prefs[Prefs.TOKEN, ""].trim().isNotBlank() ||
                    Prefs[Prefs.GATEWAY_USER_TOKEN, ""].trim().isNotBlank() ||
                    Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].trim().isNotBlank() ||
                    Prefs.getConfiguredOAuthAppCount() > 0 ||
                    // Local Discord IPC login has no OAuth token; treat its persisted
                    // login flag as a valid session so cold start goes to Home.
                    Prefs[Prefs.LOCAL_DISCORD_LOGGED_IN, false]
            // Play flavor does not declare PACKAGE_USAGE_STATS, so Usage Access
            // is not required there. Only gate on Usage Access for github flavor.
            val usageAccessGranted = if (enableUsageAccess) usageAccessStatus.value else true
            // Required permissions must be granted before sending returning users
            // to Home; otherwise they stay on Setup to grant Notification Listener /
            // Battery Optimization (and Usage Access on github flavor).
            val permissionsGranted = usageAccessGranted &&
                    notificationListenerAccess.value &&
                    batteryOptimizationStatus.value
            // Heal stale IS_FIRST_LAUNCHED when a valid token exists (e.g., after OAuth login
            // bypasses StartUp.navigateToHome where the flag is normally cleared).
            if (hasValidToken && isFirstLaunched) {
                Prefs[Prefs.IS_FIRST_LAUNCHED] = false
            }
            if ((!isFirstLaunched || hasValidToken) && permissionsGranted &&
                    backStack.size == 1 && backStack.last() == AppRoute.Setup
            ) {
                backStack.clear()
                backStack.add(AppRoute.Home)
            }
            // Route has been resolved — safe to render NavHost. Returning users
            // now go straight to Home without flashing Setup.
            navReady = true
        }

        // ┌─────────────────────────────────────────────────────────────────┐
        // │ Back navigation guard                                           │
        // └─────────────────────────────────────────────────────────────────┘
        // Prevents popping past the root destination on rapid back presses.
        fun goBack() {
            if (backStack.size > 1) {
                backStack.removeLastOrNull()
            }
        }

        // ┌─────────────────────────────────────────────────────────────────┐
        // │ Push destination                                                │
        // └─────────────────────────────────────────────────────────────────┘
        // Pushes [route] onto the back stack unless it is already at the top.
        fun navigateTo(route: AppRoute) {
            if (backStack.lastOrNull() != route) {
                backStack.add(route)
            }
        }

        // ┌─────────────────────────────────────────────────────────────────┐
        // │ Replace entire back stack                                       │
        // └─────────────────────────────────────────────────────────────────┘
        // Clears the stack and pushes a single destination. Used after
        // onboarding/login so the user cannot navigate back into Setup.
        fun navigateAndClearTo(route: AppRoute) {
            backStack.clear()
            backStack.add(route)
        }

        // ┌─────────────────────────────────────────────────────────────────┐
        // │ Logout / flow reset                                             │
        // └─────────────────────────────────────────────────────────────────┘
        // Clears all cached Navigation 3 results so the next flow starts clean.
        fun resetFlow() {
            resultBus.removeAllResults()
            backStack.clear()
            backStack.add(AppRoute.Setup)
        }

        // ┌─────────────────────────────────────────────────────────────────┐
        // │ NavDisplay                                                      │
        // └─────────────────────────────────────────────────────────────────┘
        // NOTE (tablet/foldable): For multi-pane list-detail layouts, replace
        // [entryProvider] with [scene] blocks:
        //
        //   NavDisplay(
        //       backStack = backStack,
        //       onBack = { goBack() },
        //       entryDecorators = listOf(
        //           rememberSaveableStateHolderNavEntryDecorator(),
        //           rememberViewModelStoreNavEntryDecorator(),
        //       ),
        //       scene = {
        //           scene<AppRoute.Home> { Home(...) }
        //           scene<AppRoute.MediaRpc> { MediaRPC(...) }
        //           // ...
        //       },
        //   )
        //
        // For now we use entryProvider (single-pane, works on all form factors).
        // Show a splash while DataStore initializes and the start route is
        // resolved, so returning users never see the Setup page flash before
        // being sent to Home.
        if (!navReady) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = androidx.compose.ui.Alignment.Center,
            ) {
                androidx.compose.material3.CircularWavyProgressIndicator()
            }
        } else {
            NavDisplay(
            backStack = backStack,
            modifier = Modifier.fillMaxSize(),
            onBack = { goBack() },
            // Scope SaveableState and ViewModels to each individual NavEntry.
            // ViewModels survive configuration changes but are cleared when
            // the entry is popped from the back stack.
            entryDecorators = listOf(
                rememberSaveableStateHolderNavEntryDecorator(),
                rememberViewModelStoreNavEntryDecorator(),
            ),
            // NOTE: Material 3 Navigation 3 transitions (HorizontalSharedAxisNavigationTransitions
            // / FadeThroughNavigationTransitions) are not available in navigation3 1.3.0-alpha06.
            // When upgrading to a version that provides androidx.navigation3.ui.transitions,
            // wire enterTransition/exitTransition/popEnterTransition/popExitTransition here for
            // predictive-back motion that matches M3 specs.
            entryProvider = entryProvider {
                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Core — Setup / Onboarding                      │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.Setup> {
                    StartUp(
                        usageAccessStatus = usageAccessStatus,
                        mediaControlStatus = notificationListenerAccess,
                        batteryOptimizationStatus = batteryOptimizationStatus,
                        enableDirectApkInstall = BuildConfig.ENABLE_DIRECT_APK_INSTALL,
                        enableUsageAccess = enableUsageAccess,
                        navigateToLanguages = { navigateTo(AppRoute.Languages) },
                        navigateToHome = {
                            Prefs[Prefs.IS_FIRST_LAUNCHED] = false
                            navigateAndClearTo(AppRoute.Home)
                        },
                        navigateToLogin = { navigateTo(AppRoute.Profile) },
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Home — RPC toggles, clones, update check       │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.Home> {
                    // remember(Unit) so the release value is read once per
                    // entry composition, not every time the user navigates
                    // back to Home. Prevents the LaunchedEffect below from
                    // re-triggering downloadAndPrepareUpdate on every focus.
                    val release = remember(Unit) {
                        Prefs.getSavedLatestRelease()
                    }
                    val user = Prefs.getUser()
                    val viewModel = hiltViewModel<HomeScreenViewModel>()
                    val state by viewModel.homeScreenState.collectAsState()
                    val fullIdleViewModel = hiltViewModel<FullIdleViewModel>()
                    val fullIdleState by fullIdleViewModel.uiState.collectAsState()
                    LaunchedEffect(fullIdleViewModel) {
                        fullIdleViewModel.effects.collect { effect ->
                            if (effect is com.himyjan.kizzy.domain.idle.FullIdleEffect.ShowMessage) {
                                android.widget.Toast.makeText(
                                    appContext,
                                    effect.message,
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }
                    val showBadge = release
                            ?.toVersion()
                            ?.whetherNeedUpdate(BuildConfig.VERSION_NAME.toVersion())
                            ?: false

                    // Compute local-AI eligibility once per Home entry composition to gate the
                    // lightweight Voice-to-RPC card. Heavy model/permission UI stays in AssistantScreen.
                    val voiceRpcEligible by produceState(initialValue = false, key1 = appContext) {
                        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            checkLocalAiEligibility(appContext).isSupported
                        }
                    }

                    // Auto-check for update only once when this entry composes
                    // (app start or when auto-check setting changes). Not on
                    // every navigation back to Home — users tap "Check for
                    // Update" manually.
                    LaunchedEffect(release, Prefs[Prefs.AUTO_CHECK_UPDATE, true]) {
                        // Play builds can't install sideloaded APKs. Starting the OTA download
                        // there only produces a DownloadManager notification that repeatedly
                        // appears and disappears; the release dialog now offers store links.
                        if (BuildConfig.ENABLE_DIRECT_APK_INSTALL
                            && Prefs[Prefs.AUTO_CHECK_UPDATE, true]
                            && release != null
                            && release.toVersion().whetherNeedUpdate(BuildConfig.VERSION_NAME.toVersion()))
                        {
                            viewModel.downloadAndPrepareUpdate(
                                release = release,
                                hostActivity = null,
                            )
                        }
                    }

                    Home(
                        state = state,
                        checkForUpdates = {
                            viewModel.getLatestUpdate(force = true)
                        },
                        updateState = viewModel.updateState,
                        viewModel = viewModel,
                        onDismissOtaState = {
                            viewModel.dismissUpdateState()
                        },
                        onStartUpdateByMethod = { release, method, activity ->
                            viewModel.downloadAndPrepareUpdate(
                                release = release,
                                hostActivity = activity,
                                force = true,
                                forcedMethod = method,
                            )
                        },
                        useStoreUpgradeLinks = !BuildConfig.ENABLE_DIRECT_APK_INSTALL,
                        onInstallApk = { apkFile, activity ->
                            // Play Store variant must not call direct APK install.
                            // GitHub variant can install directly; Play variant should
                            // redirect to Google Play Store page instead.
                            if (!BuildConfig.ENABLE_DIRECT_APK_INSTALL) {
                                val playStoreUrl = "https://play.google.com/store/apps/details?id=com.himyjan.kizzy.play"
                                activity?.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(playStoreUrl)),
                                )
                            } else if (release != null
                                && (!apkFile.exists() || !apkFile.isFile || apkFile.length() <= 0L))
                            {
                                // If the staged APK is missing (e.g. cache was cleared after a
                                // process restart), re-trigger update preparation with force to
                                // bypass the cooldown and re-download before installing.
                                viewModel.downloadAndPrepareUpdate(
                                    release = release,
                                    hostActivity = activity,
                                    force = true,
                                )
                            } else if (release != null) {
                                viewModel.launchApkInstaller(apkFile, activity)
                            }
                        },
                        showBadge = showBadge,
                        user = user,
                        navigateToProfile = { navigateTo(AppRoute.Profile) },
                        navigateToStyleAndAppearance = { navigateTo(AppRoute.StyleAndAppearance) },
                        navigateToLanguages = { navigateTo(AppRoute.Languages) },
                        navigateToAbout = { navigateTo(AppRoute.About) },
                        navigateToRpcSettings = { navigateTo(AppRoute.RpcSettings) },
                        navigateToLogsScreen = { navigateTo(AppRoute.LogsScreen) },
                        navigateTo = { route -> navigateTo(route) },
                        voiceRpcEligible = voiceRpcEligible,
                        hasUsageAccess = usageAccessStatus,
                        hasNotificationAccess = notificationListenerAccess,
                        enableUsageAccess = enableUsageAccess,
                        fullIdleState = fullIdleState,
                        onRequestToggleFullIdle = fullIdleViewModel::onRequestToggleFullIdle,
                        onConfirmHardIdle = fullIdleViewModel::onConfirmHardIdle,
                        onDismissFullIdleDialog = fullIdleViewModel::onDismissConfirmDialog,
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Local AI Assistant (voice-to-RPC + models)     │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.Assistant> {
                    AssistantScreen()
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: App Detection                                  │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.AppsDetection> {
                    val viewModel = hiltViewModel<AppsScreenViewModel>()
                    val state by viewModel.state.collectAsState()
                    AppsRPC(
                        state = state,
                        updateAppEnabled = viewModel::updateAppEnabled,
                        selectAllApps = viewModel::selectAllApps,
                        deselectAllApps = viewModel::deselectAllApps,
                        onAppActivityTypeChanged = viewModel::updateAppActivityType,
                        activityType = state.activityType,
                        onBackPressed = { goBack() },
                        hasUsageAccess = usageAccessStatus.value,
                        enableUsageAccess = enableUsageAccess,
                        onTemplateNameChanged = viewModel::setTemplateName,
                        onTemplateDetailsChanged = viewModel::setTemplateDetails,
                        onTemplateStateChanged = viewModel::setTemplateState,
                        onEnableTimestampsChanged = viewModel::setEnableTimestamps,
                        onShowAppIconChanged = viewModel::setShowAppIcon,
                        onUseButtonsChanged = viewModel::setUseButtons,
                        onButton1TextChanged = viewModel::setButton1Text,
                        onButton1UrlChanged = viewModel::setButton1Url,
                        onButton2TextChanged = viewModel::setButton2Text,
                        onButton2UrlChanged = viewModel::setButton2Url,
                        onUseCustomAppIdChanged = viewModel::setUseCustomAppId,
                        onCustomAppIdChanged = viewModel::setCustomAppId,
                        onStatusChanged = viewModel::setStatus,
                        onLargeImageChanged = viewModel::setLargeImage,
                        onSmallImageChanged = viewModel::setSmallImage,
                        onLargeTextChanged = viewModel::setLargeText,
                        onSmallTextChanged = viewModel::setSmallText,
                        onStreamUrlChanged = viewModel::setStreamUrl,
                        onDetailsUrlChanged = viewModel::setDetailsUrl,
                        onStateUrlChanged = viewModel::setStateUrl,
                        onLargeUrlChanged = viewModel::setLargeUrl,
                        onSmallUrlChanged = viewModel::setSmallUrl,
                        onPartyIdChanged = viewModel::setPartyId,
                        onPartyCurrentSizeChanged = viewModel::setPartyCurrentSize,
                        onPartyMaxSizeChanged = viewModel::setPartyMaxSize,
                        onSecretsJoinChanged = viewModel::setSecretsJoin,
                        onSecretsSpectateChanged = viewModel::setSecretsSpectate,
                        onSecretsMatchChanged = viewModel::setSecretsMatch,
                        onFlagsChanged = viewModel::setFlags,
                        onTimestampCustomStartChanged = viewModel::setTimestampCustomStart,
                        onTimestampCustomEndChanged = viewModel::setTimestampCustomEnd,
                        onActivityTypeChanged = viewModel::setActivityTypeStr,
                        onPlatformChanged = viewModel::setPlatform,
                        onToggleActivityTypeExpanded = viewModel::toggleActivityTypeExpanded,
                        onToggleStatusExpanded = viewModel::toggleStatusExpanded,
                        onTogglePlatformExpanded = viewModel::togglePlatformExpanded,
                        onUploadImage = viewModel::uploadImage,
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Custom RPC                                     │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.CustomRpc> { key ->
                    val viewModel = hiltViewModel<CustomScreenViewModel, CustomScreenViewModel.Factory>(
                        creationCallback = { factory -> factory.create(key.instanceId) }
                    )
                    val state by viewModel.uiState.collectAsState()
                    CustomRPC(
                        onBackPressed = { goBack() },
                        state = state,
                        onEvent = viewModel::onEvent,
                    )
                }

                entry<AppRoute.CustomRpcInstance> { key ->
                    val viewModel = hiltViewModel<CustomScreenViewModel, CustomScreenViewModel.Factory>(
                        creationCallback = { factory -> factory.create(key.instanceId) }
                    )
                    val state by viewModel.uiState.collectAsState()
                    CustomRPC(
                        onBackPressed = { goBack() },
                        state = state,
                        onEvent = viewModel::onEvent,
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Media RPC                                      │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.MediaRpc> { key ->
                    val viewModel = hiltViewModel<MediaScreenViewModel, MediaScreenViewModel.Factory>(
                        creationCallback = { factory -> factory.create(key.instanceId) }
                    )
                    val state by viewModel.state.collectAsState()
                    MediaRPC(
                        onBackPressed = { goBack() },
                        state = state,
                        hasNotificationAccess = notificationListenerAccess.value,
                        updateMediaAppEnabled = viewModel::updateMediaAppEnabled,
                        selectAllMediaApps = viewModel::selectAllMediaApps,
                        deselectAllMediaApps = viewModel::deselectAllMediaApps,
                        updateAppActivityType = viewModel::updateAppActivityType,
                        instanceId = key.instanceId,
                    )
                }

                entry<AppRoute.MediaRpcInstance> { key ->
                    val viewModel = hiltViewModel<MediaScreenViewModel, MediaScreenViewModel.Factory>(
                        creationCallback = { factory -> factory.create(key.instanceId) }
                    )
                    val state by viewModel.state.collectAsState()
                    MediaRPC(
                        onBackPressed = { goBack() },
                        state = state,
                        hasNotificationAccess = notificationListenerAccess.value,
                        updateMediaAppEnabled = viewModel::updateMediaAppEnabled,
                        selectAllMediaApps = viewModel::selectAllMediaApps,
                        deselectAllMediaApps = viewModel::deselectAllMediaApps,
                        updateAppActivityType = viewModel::updateAppActivityType,
                        instanceId = key.instanceId,
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Profile & Account                              │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.Profile> {
                    val viewModel = hiltViewModel<UserViewModel>()
                    val logoutScope = rememberCoroutineScope()
                    val state by viewModel.state.collectAsState()
                    UserScreen(
                        state = state,
                        onBackPressed = { goBack() },
                        onLogout = { ctx, clearScrobbling ->
                            viewModel.logout(ctx, logoutScope, clearScrobbling)
                            // Clear cached Navigation 3 results on logout so the
                            // next flow starts clean.
                            resultBus.removeAllResults()
                            navigateAndClearTo(AppRoute.Setup)
                        },
                        authTabLauncher = authTabLauncher,
                        onBindAuthTabCallback = onBindAuthTabCallback,
                        onStartLocalLogin = { viewModel.startLocalLogin() },
                        onNavigateToRpcPreview = { instanceId ->
                            val currentState = state
                            val user = when (currentState) {
                                is UserState.LoadingCompleted -> currentState.user
                                is UserState.Error -> currentState.user
                                UserState.Loading -> null
                            }
                            val userId = user?.id ?: ""
                            val avatarUrl = user?.getAvatarImage() ?: ""
                            navigateTo(
                                AppRoute.RpcPreview(
                                    userId = userId,
                                    avatarUrl = avatarUrl,
                                    instanceId = instanceId,
                                )
                            )
                        },
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Settings — Language                            │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.Languages> {
                    Language(
                        onBackPressed = { goBack() },
                        updateLocaleLanguage = MainActivity::setLanguage,
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Settings — Appearance                          │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.StyleAndAppearance> {
                    Appearance(
                        onBackPressed = { goBack() },
                        navigateToDarkTheme = { navigateTo(AppRoute.DarkTheme) },
                    )
                }

                entry<AppRoute.DarkTheme> {
                    DarkThemePreferences { goBack() }
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Settings — RPC                                 │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.RpcSettings> {
                    RpcSettings(
                        onBackPressed = { goBack() },
                        authTabLauncher = authTabLauncher,
                        onBindAuthTabCallback = onBindAuthTabCallback,
                        navigateToProfileWidgetBoardScreen = { navigateTo(AppRoute.ProfileWidgetBoard) },
                        navigateToLeaderboardScreen = { navigateTo(AppRoute.Leaderboard) },
                    )
                }

                entry<AppRoute.Leaderboard> {
                    LeaderboardSettings(onBackPressed = { goBack() })
                }

                entry<AppRoute.ProfileWidgetBoard> {
                    val viewModel = hiltViewModel<ProfileWidgetBoardViewModel>()
                    val activity = LocalContext.current as? Activity
                    val oauthScope = rememberCoroutineScope()
                    var widgetOAuthLauncher by remember {
                        mutableStateOf<WidgetOAuthLauncher?>(null)
                    }

                    // MainActivity forwards AuthTab/CustomTabs results through the same
                    // normalized callback used by the RPC settings OAuth flow.
                    DisposableEffect(onBindAuthTabCallback) {
                        val callback: (Int, Intent?) -> Unit = { resultCode, data ->
                            widgetOAuthLauncher?.onActivityResult(resultCode, data)
                        }
                        onBindAuthTabCallback?.invoke(callback)
                        onDispose { onBindAuthTabCallback?.invoke { _, _ -> } }
                    }

                    ProfileWidgetBoardScreen(
                        onBackPressed = { goBack() },
                        viewModel = viewModel,
                        onUploadArtwork = { config, slot, uri ->
                            viewModel.uploadWidgetImage(config, slot, uri)
                        },
                        onLaunchOAuth = { config, onResult ->
                            if (activity == null) {
                                onResult(
                                    com.himyjan.kizzy.data.rpc.widget.WidgetOAuthHelper.WidgetOAuthResult
                                        .Error("OAuth requires an Activity context"),
                                )
                            } else {
                                val launcher = viewModel.createOAuthLauncher(activity, authTabLauncher)
                                widgetOAuthLauncher = launcher
                                oauthScope.launch { onResult(launcher.link(config.appId)) }
                            }
                        },
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Logs                                           │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.LogsScreen> {
                    val viewModel = hiltViewModel<LogsViewModel>()
                    LogScreen(viewModel, onBackPressed = { goBack() })
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: About & Credits                                │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.About> {
                    About(
                        onBackPressed = { goBack() },
                        navigateToCredits = { navigateTo(AppRoute.Credits) },
                    )
                }

                entry<AppRoute.Credits> {
                    val viewModel = hiltViewModel<CreditsScreenViewModel>()
                    val state by viewModel.creditScreenState.collectAsState()
                    Credits(
                        state = state,
                        onBackPressed = { goBack() },
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: RPC Presence Preview                           │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.RpcPreview> { key ->
                    val viewModel = hiltViewModel<RpcPreviewViewModel, RpcPreviewViewModel.Factory>(
                        creationCallback = { factory -> factory.create(key.instanceId) }
                    )
                    val rpcConfig by viewModel.rpcConfig.collectAsState()
                    RpcPreviewScreen(
                        userId = key.userId,
                        avatarUrl = key.avatarUrl,
                        rpcConfig = rpcConfig,
                        onBackPressed = { goBack() },
                    )
                }

                // ┌─────────────────────────────────────────────────────────┐
                // │ Feature: Manual RPC                                     │
                // └─────────────────────────────────────────────────────────┘
                entry<AppRoute.ManualRpc> { key ->
                    val viewModel = hiltViewModel<ManualRpcViewmodel, ManualRpcViewmodel.Factory>(
                        creationCallback = { factory -> factory.create(key.instanceId) }
                    )
                    val state by viewModel.uiState.collectAsState()
                    ManualRpcScreen(
                        state = state,
                        onEvent = viewModel::onEvent,
                        onBackPressed = { goBack() },
                        hasUsageAccess = usageAccessStatus.value,
                        hasNotificationAccess = notificationListenerAccess.value,
                        enableUsageAccess = enableUsageAccess,
                        navigateToAppSelection = { navigateTo(AppRoute.ManualRpcApps(key.instanceId)) },
                    )
                }

                entry<AppRoute.ManualRpcInstance> { key ->
                    val viewModel = hiltViewModel<ManualRpcViewmodel, ManualRpcViewmodel.Factory>(
                        creationCallback = { factory -> factory.create(key.instanceId) }
                    )
                    val state by viewModel.uiState.collectAsState()
                    ManualRpcScreen(
                        state = state,
                        onEvent = viewModel::onEvent,
                        onBackPressed = { goBack() },
                        hasUsageAccess = usageAccessStatus.value,
                        hasNotificationAccess = notificationListenerAccess.value,
                        enableUsageAccess = enableUsageAccess,
                        navigateToAppSelection = { navigateTo(AppRoute.ManualRpcApps(key.instanceId)) },
                    )
                }

                entry<AppRoute.ManualRpcApps> { key ->
                    val viewModel = hiltViewModel<ManualRpcViewmodel, ManualRpcViewmodel.Factory>(
                        creationCallback = { factory -> factory.create(key.instanceId) }
                    )
                    val state by viewModel.uiState.collectAsState()
                    ManualRpcAppsScreen(
                        onBackPressed = { goBack() },
                        state = state,
                        onEvent = viewModel::onEvent,
                    )
                }
            }
        )
    }  // closes else { NavDisplay(...) }
}  // closes MaterialTheme {
}  // closes Kizzy composable
