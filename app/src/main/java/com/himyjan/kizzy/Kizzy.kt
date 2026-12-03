/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Kizzy.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.himyjan.kizzy.domain.model.toVersion

import com.himyjan.kizzy.feature_about.about.About
import com.himyjan.kizzy.feature_about.about.Credits
import com.himyjan.kizzy.feature_about.about.CreditsScreenViewModel
import com.himyjan.kizzy.feature_apps_rpc.AppsRPC
import com.himyjan.kizzy.feature_apps_rpc.AppsScreenViewModel
import com.himyjan.kizzy.feature_custom_rpc.CustomRPC
import com.himyjan.kizzy.feature_custom_rpc.CustomScreenViewModel
import com.himyjan.kizzy.feature_home.Home
import com.himyjan.kizzy.feature_home.HomeScreenViewModel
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
import com.himyjan.kizzy.feature_settings.rpc_settings.CustomRpcBoardScreen
import com.himyjan.kizzy.feature_settings.rpc_settings.LeaderboardSettings
import com.himyjan.kizzy.feature_settings.rpc_settings.RpcSettings
import com.himyjan.kizzy.feature_settings.style.Appearance
import com.himyjan.kizzy.feature_settings.style.DarkThemePreferences
import com.himyjan.kizzy.feature_startup.StartUp
import com.himyjan.kizzy.navigation.AppRoute
import com.himyjan.kizzy.preference.Prefs
import xyz.dead8309.feature_manual_rpc.ManualRpcScreen
import xyz.dead8309.feature_manual_rpc.ManualRpcViewmodel
import xyz.dead8309.feature_manual_rpc.apps.ManualRpcAppsScreen

/**
 * Root Navigation 3 host composable for Kizzy.
 * Owns the `NavBackStack` of `@Serializable` `AppRoute` keys and maps each key to its screen.
 */
@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
internal fun Kizzy(
    usageAccessStatus: MutableState<Boolean>,
    notificationListenerAccess: MutableState<Boolean>,
    batteryOptimizationStatus: MutableState<Boolean>,
    authTabLauncher: ActivityResultLauncher<Intent>? = null,
    onBindAuthTabCallback: (((Int, Intent?) -> Unit) -> Unit)? = null,
) {
    MaterialTheme {
        // Prefs starts empty until DataStore is read. Deciding the start route
        // here would use the default (IS_FIRST_LAUNCHED = true) on every cold
        // start and send returning users back to Setup/Login. Start with Setup
        // as a safe placeholder, then swap the root to Home once prefs are ready.
        val backStack = rememberNavBackStack(AppRoute.Setup)
        LaunchedEffect(Unit) {
            Prefs.awaitInitialized()
            android.util.Log.d(
                "KizzyStart",
                "prefsReady firstLaunched=${Prefs[Prefs.IS_FIRST_LAUNCHED, true]} stack=${backStack.size} root=${backStack.lastOrNull()}",
            )
            val isFirstLaunched = Prefs[Prefs.IS_FIRST_LAUNCHED, true]
            val hasValidToken = Prefs[Prefs.TOKEN, ""].trim().isNotBlank() ||
                Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].trim().isNotBlank() ||
                Prefs.getConfiguredOAuthAppCount() > 0
            // Heal stale IS_FIRST_LAUNCHED when a valid token exists (e.g., after OAuth login
            // bypasses StartUp.navigateToHome where the flag is normally cleared).
            if (hasValidToken && isFirstLaunched) {
                Prefs[Prefs.IS_FIRST_LAUNCHED] = false
            }
            if ((!isFirstLaunched || hasValidToken) &&
                backStack.size == 1 && backStack.last() == AppRoute.Setup
            ) {
                backStack.clear()
                backStack.add(AppRoute.Home)
            }
        }

        // Guard against popping past the root destination on rapid back presses
        fun goBack() {
            if (backStack.size > 1) {
                backStack.removeLastOrNull()
            }
        }

        // Push destination unless it is already at the top of the stack
        fun navigateTo(route: AppRoute) {
            if (backStack.lastOrNull() != route) {
                backStack.add(route)
            }
        }

        // Replace the entire back stack with a single destination (e.g., after onboarding)
        fun navigateAndClearTo(route: AppRoute) {
            backStack.clear()
            backStack.add(route)
        }

        NavDisplay(
            backStack = backStack,
            modifier = Modifier.fillMaxSize(),
            onBack = { goBack() },
            // Scope SaveableState and ViewModels to each individual NavEntry
            entryDecorators = listOf(
                rememberSaveableStateHolderNavEntryDecorator(),
                rememberViewModelStoreNavEntryDecorator(),
            ),
            entryProvider = entryProvider {
                // First-time setup & permission onboarding flow
                entry<AppRoute.Setup> {
                    StartUp(
                        usageAccessStatus = usageAccessStatus,
                        mediaControlStatus = notificationListenerAccess,
                        batteryOptimizationStatus = batteryOptimizationStatus,
                        enableDirectApkInstall = BuildConfig.ENABLE_DIRECT_APK_INSTALL,
                        navigateToLanguages = { navigateTo(AppRoute.Languages) },
                        navigateToHome = {
                            Prefs[Prefs.IS_FIRST_LAUNCHED] = false
                            navigateAndClearTo(AppRoute.Home)
                        },
                        navigateToLogin = { navigateTo(AppRoute.Profile) },
                    )
                }

                // Home screen with RPC toggles, clones, and update check
                entry<AppRoute.Home> {
                    // Use Unit as remember key so release is read once per composition
                    // entry, not every time the user navigates back to Home. This
                    // prevents the LaunchedEffect below from re-triggering
                    // downloadAndPrepareUpdate on every focus.
                    val release = remember(Unit) {
                        Prefs.getSavedLatestRelease()
                    }
                    val user = Prefs.getUser()
                    val viewModel = hiltViewModel<HomeScreenViewModel>()
                    val state by viewModel.homeScreenState.collectAsState()
                    val showBadge = release
                        ?.toVersion()
                        ?.whetherNeedUpdate(BuildConfig.VERSION_NAME.toVersion())
                        ?: false

                    // Auto-check for update only once when this entry composes
                    // (app start or when auto-check setting changes). Not on every
                    // navigation back to Home — users tap "Check for Update" manually.
                    LaunchedEffect(release, Prefs[Prefs.AUTO_CHECK_UPDATE, true]) {
                        if (Prefs[Prefs.AUTO_CHECK_UPDATE, true]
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
                        hasUsageAccess = usageAccessStatus,
                        hasNotificationAccess = notificationListenerAccess,
                    )
                }

                // App Detection screen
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
                    )
                }

                // Built-in or cloned Custom RPC screen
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

                // Cloned Custom RPC instance screen keyed by `key.instanceId`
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

                // Built-in or cloned Media RPC screen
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

                // Cloned Media RPC instance screen keyed by `key.instanceId`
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

                // Discord user profile & OAuth login screen
                entry<AppRoute.Profile> {
                    val viewModel = hiltViewModel<UserViewModel>()
                    val logoutScope = rememberCoroutineScope()
                    val state by viewModel.state.collectAsState()
                    UserScreen(
                        state = state,
                        onBackPressed = { goBack() },
                        onLogout = { ctx, clearScrobbling ->
                            viewModel.logout(ctx, logoutScope, clearScrobbling)
                        },
                        authTabLauncher = authTabLauncher,
                        onBindAuthTabCallback = onBindAuthTabCallback,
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

                // Language selector screen
                entry<AppRoute.Languages> {
                    Language(
                        onBackPressed = { goBack() },
                        updateLocaleLanguage = MainActivity::setLanguage,
                    )
                }

                // Appearance & theme settings
                entry<AppRoute.StyleAndAppearance> {
                    Appearance(
                        onBackPressed = { goBack() },
                        navigateToDarkTheme = { navigateTo(AppRoute.DarkTheme) },
                    )
                }

                // Dark theme preference screen
                entry<AppRoute.DarkTheme> {
                    DarkThemePreferences { goBack() }
                }

                // RPC settings hub
                entry<AppRoute.RpcSettings> {
                    RpcSettings(
                        onBackPressed = { goBack() },
                        authTabLauncher = authTabLauncher,
                        onBindAuthTabCallback = onBindAuthTabCallback,
                        navigateToCustomRpcBoardScreen = { navigateTo(AppRoute.CustomRpcBoard) },
                        navigateToLeaderboardScreen = { navigateTo(AppRoute.Leaderboard) },
                    )
                }

                // Leaderboard settings
                entry<AppRoute.Leaderboard> {
                    LeaderboardSettings(onBackPressed = { goBack() })
                }

                // Custom RPC board screen
                entry<AppRoute.CustomRpcBoard> {
                    CustomRpcBoardScreen(onBackPressed = { goBack() })
                }

                // Logs viewer screen
                entry<AppRoute.LogsScreen> {
                    val viewModel = hiltViewModel<LogsViewModel>()
                    LogScreen(viewModel, onBackPressed = { goBack() })
                }

                // About screen
                entry<AppRoute.About> {
                    About(
                        onBackPressed = { goBack() },
                        navigateToCredits = { navigateTo(AppRoute.Credits) },
                    )
                }

                // Credits screen
                entry<AppRoute.Credits> {
                    val viewModel = hiltViewModel<CreditsScreenViewModel>()
                    val state by viewModel.creditScreenState.collectAsState()
                    Credits(
                        state = state,
                        onBackPressed = { goBack() },
                    )
                }

                // RPC presence preview screen with assisted `instanceId`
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

                // Built-in or cloned Manual RPC screen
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
                        navigateToAppSelection = { navigateTo(AppRoute.ManualRpcApps(key.instanceId)) },
                    )
                }

                // Cloned Manual RPC instance screen keyed by `key.instanceId`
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
                        navigateToAppSelection = { navigateTo(AppRoute.ManualRpcApps(key.instanceId)) },
                    )
                }

                // App picker for Manual RPC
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
    }
}