/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * HomeScreenViewModel.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  * *****************************************************************
 *
 */

package com.my.kizzy.feature_home

import android.app.Activity
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.my.kizzy.data.update.GitHubReleaseUpdater
import com.my.kizzy.domain.model.Resource
import com.my.kizzy.domain.model.release.Release
import com.my.kizzy.domain.model.release.UpdatePreparationResult
import com.my.kizzy.domain.use_case.check_for_update.CheckForUpdateUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * ViewModel backing release update checks and release state on the Home screen.
 */
@HiltViewModel
class HomeScreenViewModel @Inject constructor(
    private val checkForUpdateUseCase: CheckForUpdateUseCase,
    private val releaseUpdater: GitHubReleaseUpdater,
    private val installLauncher: ApkInstallLauncher,
) : ViewModel() {

    // Backing state for release check progress, errors, and loaded release metadata.
    private val _homeScreenState = MutableStateFlow<HomeScreenState>(HomeScreenState.Loading)
    val homeScreenState: StateFlow<HomeScreenState> = _homeScreenState.asStateFlow()

    // Backing state for the end-to-end OTA update / rollback flow.
    private val _updateState = MutableStateFlow<OtaUpdateUiState>(OtaUpdateUiState.Idle)
    val updateState: StateFlow<OtaUpdateUiState> = _updateState.asStateFlow()

    /**
     * Triggers a remote release check and updates [homeScreenState] as results arrive.
     */
    fun getLatestUpdate() {
        checkForUpdateUseCase().onEach { result ->
            _homeScreenState.value = when (result) {
                is Resource.Success -> HomeScreenState.LoadingCompleted(result.data ?: Release())
                is Resource.Error -> HomeScreenState.Error(
                    result.message ?: "An unexpected error occurred",
                )
                is Resource.Loading -> HomeScreenState.Loading
            }
        }.launchIn(viewModelScope)
    }

    /**
     * Seeds [homeScreenState] from a cached/persisted [release] without making a network request.
     */
    fun setReleaseFromPrefs(release: Release) {
        _homeScreenState.value = HomeScreenState.LoadingCompleted(release)
    }

    /**
     * Drives the full OTA update flow: download (delta or full APK), SHA-256 verify, stage,
     * and launch the system package installer.
     *
     * @param release The newer [Release] to install.
     * @param currentVersionCode The installed app's `versionCode` (`YYYYMMDDNN`).
     * @param hostActivity Optional host [Activity] for launching the installer.
     */
    fun downloadAndPrepareUpdate(
        release: Release,
        currentVersionCode: Int,
        hostActivity: Activity? = null,
    ) {
        viewModelScope.launch {
            _updateState.value = OtaUpdateUiState.Checking

            try {
                if (release.versionCode <= currentVersionCode) {
                    _updateState.value = OtaUpdateUiState.UpToDate(
                        versionCode = release.versionCode,
                        versionName = release.versionName,
                    )
                    return@launch
                }

                val selectedAbi = resolveMatchingAbi(release)
                val isDelta = release.deltas.any { it.abi.equals(selectedAbi, ignoreCase = true) }

                _updateState.value = OtaUpdateUiState.Preparing(
                    progress = 0f,
                    isDelta = isDelta,
                    statusLabel = if (isDelta) "Preparing delta update…" else "Downloading update…",
                )

                val result = releaseUpdater.prepareUpdate(
                    release = release,
                    currentVersionCode = currentVersionCode,
                    onProgress = { progress ->
                        _updateState.value = OtaUpdateUiState.Preparing(
                            progress = progress,
                            isDelta = isDelta,
                            statusLabel = if (isDelta) "Applying delta patch…" else "Downloading update…",
                        )
                    },
                )

                when (result) {
                    is UpdatePreparationResult.ReadyToInstall -> {
                        _updateState.value = OtaUpdateUiState.ReadyToInstall(
                            apkFile = result.apkFile,
                            versionCode = result.versionCode,
                            versionName = result.versionName,
                            appliedDelta = result.appliedDelta,
                        )

                        // Launch the system package installer for the verified, staged APK.
                        val launchResult = installLauncher.launchInstall(
                            apkFile = result.apkFile,
                            hostActivity = hostActivity,
                        )

                        if (launchResult is InstallLaunchResult.Failed) {
                            _updateState.value = OtaUpdateUiState.Error(
                                message = launchResult.reason,
                                isRollback = false,
                            )
                        } else if (launchResult is InstallLaunchResult.PermissionSettingsOpened) {
                            _updateState.value = OtaUpdateUiState.Error(
                                message = "Please enable 'Install unknown apps' for Kizzy, then retry.",
                                isRollback = false,
                            )
                        }
                    }

                    is UpdatePreparationResult.UpToDate -> {
                        _updateState.value = OtaUpdateUiState.UpToDate(
                            versionCode = result.latestVersionCode,
                            versionName = result.latestVersionName,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _updateState.value = OtaUpdateUiState.Error(
                    message = e.message ?: "Update preparation failed",
                    isRollback = false,
                )
            }
        }
    }

    private fun resolveMatchingAbi(release: Release): String {
        val deviceAbis = android.os.Build.SUPPORTED_ABIS.orEmpty().toList()
        for (abi in deviceAbis) {
            if (release.apks.containsKey(abi)) {
                return abi
            }
        }
        return if (release.apks.containsKey("universal")) {
            "universal"
        } else {
            deviceAbis.firstOrNull() ?: "universal"
        }
    }
}

/**
 * UI state holder for release update checks on the Home screen.
 */
@Stable
sealed interface HomeScreenState {
    /** Update check is currently in progress. */
    @Stable
    data object Loading : HomeScreenState

    /** Update check failed with an optional error description. */
    @Stable
    class Error(val error: String?) : HomeScreenState

    /** Update check succeeded with the latest [release] metadata. */
    @Stable
    class LoadingCompleted(val release: Release) : HomeScreenState
}
