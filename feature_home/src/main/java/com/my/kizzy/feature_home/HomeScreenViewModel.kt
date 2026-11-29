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
import android.os.Build
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.my.kizzy.data.update.GitHubReleaseUpdater
import com.my.kizzy.domain.model.Resource
import com.my.kizzy.domain.model.release.Release
import com.my.kizzy.domain.model.release.UpdatePreparationResult
import com.my.kizzy.domain.use_case.check_for_update.CheckForUpdateUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import jakarta.inject.Inject
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * ViewModel backing Home release checks, delta/full OTA preparation, and APK installation.
 */
@HiltViewModel
class HomeScreenViewModel @Inject constructor(
    private val checkForUpdateUseCase: CheckForUpdateUseCase,
    private val releaseUpdater: GitHubReleaseUpdater,
    private val installLauncher: ApkInstallLauncher,
) : ViewModel() {

    private val _homeScreenState = MutableStateFlow<HomeScreenState>(HomeScreenState.Loading)
    val homeScreenState: StateFlow<HomeScreenState> = _homeScreenState.asStateFlow()

    private val _updateState = MutableStateFlow<OtaUpdateUiState>(OtaUpdateUiState.Idle)
    val updateState: StateFlow<OtaUpdateUiState> = _updateState.asStateFlow()

    private var activeOtaJob: Job? = null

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
     * Prepares an update for [release] using an ABI-matched `.hdiff` delta patch when available,
     * falling back to a full APK download, SHA-256 verification, and cache staging.
     */
    fun downloadAndPrepareUpdate(
        release: Release,
        currentVersionCode: Int,
        autoLaunchInstaller: Boolean = false,
        hostActivity: Activity? = null,
    ) {
        activeOtaJob?.cancel()
        activeOtaJob = viewModelScope.launch {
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
                        val readyState = OtaUpdateUiState.ReadyToInstall(
                            apkFile = result.apkFile,
                            versionCode = result.versionCode,
                            versionName = result.versionName,
                            appliedDelta = result.appliedDelta,
                        )
                        _updateState.value = readyState

                        if (autoLaunchInstaller) {
                            launchApkInstaller(result.apkFile, hostActivity)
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

    /**
     * Launches Android's package installer for a verified [apkFile].
     */
    fun launchApkInstaller(apkFile: File, hostActivity: Activity? = null) {
        when (val launchResult = installLauncher.launchInstall(apkFile, hostActivity)) {
            is InstallLaunchResult.Launched -> {
                _updateState.value = OtaUpdateUiState.Idle
            }

            is InstallLaunchResult.PermissionSettingsOpened -> {
                _updateState.value = OtaUpdateUiState.Error(
                    message = "Please enable 'Install unknown apps' for Kizzy, then retry.",
                    isRollback = false,
                )
            }

            is InstallLaunchResult.Failed -> {
                _updateState.value = OtaUpdateUiState.Error(
                    message = launchResult.reason,
                    isRollback = false,
                )
            }
        }
    }

    /**
     * Cancels any running OTA task and resets [updateState] back to [OtaUpdateUiState.Idle].
     */
    fun dismissUpdateState() {
        activeOtaJob?.cancel()
        activeOtaJob = null
        _updateState.value = OtaUpdateUiState.Idle
    }

    private fun resolveMatchingAbi(release: Release): String {
        val deviceAbis = Build.SUPPORTED_ABIS.orEmpty().toList()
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