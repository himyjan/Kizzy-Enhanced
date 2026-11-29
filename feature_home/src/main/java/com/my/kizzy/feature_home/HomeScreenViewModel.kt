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
 * ViewModel backing the Home screen's release checks, delta/full OTA package
 * preparation, installer launches, and update lifecycle state.
 */
@HiltViewModel
class HomeScreenViewModel @Inject constructor(
    private val checkForUpdateUseCase: CheckForUpdateUseCase,
    private val releaseUpdater: GitHubReleaseUpdater,
    private val installLauncher: ApkInstallLauncher,
) : ViewModel() {

    private val _homeScreenState = MutableStateFlow<HomeScreenState>(HomeScreenState.Loading)

    /** Current release-check state observed by the Home screen. */
    val homeScreenState: StateFlow<HomeScreenState> = _homeScreenState.asStateFlow()

    private val _updateState = MutableStateFlow<OtaUpdateUiState>(OtaUpdateUiState.Idle)

    /** Current OTA download/delta-patch/install state observed by the Home screen. */
    val updateState: StateFlow<OtaUpdateUiState> = _updateState.asStateFlow()

    // Tracks the active OTA preparation coroutine so a new check or dismiss cancels stale work.
    private var activeOtaJob: Job? = null

    // Tracks the active release-check collection job so repeated triggers do not stack collectors.
    private var activeUpdateCheckJob: Job? = null

    /**
     * Triggers a remote release check and updates [homeScreenState] as loading,
     * success, or error results arrive.
     */
    fun getLatestUpdate() {
        activeUpdateCheckJob?.cancel()
        activeUpdateCheckJob = checkForUpdateUseCase()
            .onEach { result ->
                _homeScreenState.value = when (result) {
                    is Resource.Success -> HomeScreenState.LoadingCompleted(result.data ?: Release())
                    is Resource.Error -> HomeScreenState.Error(
                        result.message?.takeIf { it.isNotBlank() }
                            ?: "An unexpected error occurred",
                    )
                    is Resource.Loading -> HomeScreenState.Loading
                }
            }
            .launchIn(viewModelScope)
    }

    /**
     * Seeds [homeScreenState] from an already-loaded or cached [release] without
     * triggering a network call.
     */
    fun setReleaseFromPrefs(release: Release) {
        _homeScreenState.value = HomeScreenState.LoadingCompleted(release)
    }

    /**
     * Prepares an update for [release] using an ABI-matched `.hdiff` delta patch when
     * available, falling back to a full APK download, SHA-256 verification, and cache staging.
     *
     * @param release Target release metadata from the remote manifest.
     * @param currentVersionCode Installed app `versionCode` used to check upgrade eligibility.
     * @param autoLaunchInstaller When `true`, immediately invokes [launchApkInstaller] once ready.
     * @param hostActivity Optional active [Activity] forwarded to [ApkInstallLauncher].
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
                            progress = progress?.coerceIn(0f, 1f),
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
                // Preserve coroutine cancellation semantics rather than treating cancel as an error.
                throw e
            } catch (e: Exception) {
                _updateState.value = OtaUpdateUiState.Error(
                    message = e.message?.takeIf { it.isNotBlank() } ?: "Update preparation failed",
                    isRollback = false,
                )
            }
        }
    }

    /**
     * Launches Android's package installer for a verified [apkFile] and updates
     * [_updateState] based on the launch outcome.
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
                    message = launchResult.reason.takeIf { it.isNotBlank() }
                        ?: "Failed to launch APK installer",
                    isRollback = false,
                )
            }
        }
    }

    /**
     * Cancels any running OTA download/patching job and resets [updateState] to [OtaUpdateUiState.Idle].
     */
    fun dismissUpdateState() {
        activeOtaJob?.cancel()
        activeOtaJob = null
        _updateState.value = OtaUpdateUiState.Idle
    }

    /**
     * Picks the best ABI key present in [release.apks] for the current device,
     * falling back to `"universal"` when available.
     */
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
    /** Release check is currently in progress. */
    @Stable
    data object Loading : HomeScreenState

    /** Release check failed with a human-readable error message. */
    @Stable
    class Error(val error: String?) : HomeScreenState

    /** Release check succeeded with the latest [release] metadata. */
    @Stable
    class LoadingCompleted(val release: Release) : HomeScreenState
}