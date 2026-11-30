/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * HomeScreenViewModel.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.feature_home

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.my.kizzy.domain.model.Resource
import com.my.kizzy.domain.model.release.Release
import com.my.kizzy.domain.model.update.UpdateCheckResult
import com.my.kizzy.domain.model.update.UpdateDownloadState
import com.my.kizzy.domain.repository.ReleaseUpdateRepository
import com.my.kizzy.domain.use_case.check_for_update.CheckForUpdateUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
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
    @ApplicationContext private val context: Context,
    private val checkForUpdateUseCase: CheckForUpdateUseCase,
    private val releaseUpdateRepository: ReleaseUpdateRepository,
    private val installLauncher: ApkInstallLauncher,
) : ViewModel() {

    private val _homeScreenState = MutableStateFlow<HomeScreenState>(HomeScreenState.Loading)

    /** Current release-check state observed by the Home screen. */
    val homeScreenState: StateFlow<HomeScreenState> = _homeScreenState.asStateFlow()

    private val _updateState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)

    /** Current OTA download/delta-patch/install state observed by the Home screen. */
    val updateState: StateFlow<UpdateDownloadState> = _updateState.asStateFlow()

    // Tracks the active OTA preparation coroutine so a new check or dismiss cancels stale work.
    private var activeOtaJob: Job? = null

    // Tracks the active release-check collection job so repeated triggers do not stack collectors.
    private var activeUpdateCheckJob: Job? = null

    /** Installed app version code (`YYYYMMDDNN`), resolved from PackageManager. */
    private val currentVersionCode: Int
        get() {
            return try {
                context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt()
            } catch (_: PackageManager.NameNotFoundException) {
                0
            }
        }

    /**
     * Triggers a remote release check and updates [homeScreenState] as loading,
     * success, or error results arrive.
     *
     * @param force When `true`, bypasses the cooldown and always fetches from the network.
     *              Used for manual "Check for Update" taps. When `false` (default),
     *              the repository's cooldown guards against redundant checks.
     */
    fun getLatestUpdate(force: Boolean = false) {
        activeUpdateCheckJob?.cancel()
        activeUpdateCheckJob = checkForUpdateUseCase(forceRefresh = force)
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
     * Emits progress through [updateState] as the update is downloaded, patched, and verified.
     *
     * @param release Target release metadata from the remote manifest.
     * @param autoLaunchInstaller When `true`, immediately invokes [launchApkInstaller] once ready.
     * @param hostActivity Optional active [Activity] forwarded to [ApkInstallLauncher].
     */
    fun downloadAndPrepareUpdate(
        release: Release,
        autoLaunchInstaller: Boolean = false,
        hostActivity: Activity? = null,
    ) {
        activeOtaJob?.cancel()
        activeOtaJob = viewModelScope.launch {
            _updateState.value = UpdateDownloadState.Idle

            try {
                val result = releaseUpdateRepository.checkForUpdate(
                    currentVersionCode = currentVersionCode,
                    supportedAbis = Build.SUPPORTED_ABIS.orEmpty().toList(),
                )

                when (result) {
                    is UpdateCheckResult.UpToDate -> {
                        _updateState.value = UpdateDownloadState.ReadyToInstall(
                            apkAbsolutePath = "",
                            usedDelta = false,
                            versionCode = result.latestVersionCode,
                            versionName = result.latestVersionName,
                        )
                        return@launch
                    }

                    is UpdateCheckResult.UpdateAvailable -> {
                        val selectedAbi = result.matchedAbi
                        val isDelta = result.delta != null

                        _updateState.value = UpdateDownloadState.Progress(
                            stage = UpdateDownloadState.Progress.Stage.DOWNLOADING_DELTA,
                            bytesRead = 0L,
                            totalBytes = null,
                        )

                        releaseUpdateRepository.prepareUpdateApk(
                            manifest = result.manifest,
                            matchedAbi = selectedAbi,
                            delta = result.delta,
                            fullApk = result.fullApk,
                        ).onEach { state ->
                            when (state) {
                                is UpdateDownloadState.Progress -> {
                                    _updateState.value = state
                                }
                                is UpdateDownloadState.ReadyToInstall -> {
                                    _updateState.value = state
                                    if (autoLaunchInstaller) {
                                        launchApkInstaller(java.io.File(state.apkAbsolutePath), hostActivity)
                                    }
                                }
                                is UpdateDownloadState.Failed -> {
                                    _updateState.value = state
                                }
                                is UpdateDownloadState.Idle -> {
                                    // No-op
                                }
                            }
                        }.launchIn(viewModelScope)
                    }

                    is UpdateCheckResult.Failed -> {
                        _updateState.value = UpdateDownloadState.Failed(
                            reason = result.reason,
                            cause = result.cause,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _updateState.value = UpdateDownloadState.Failed(
                    reason = e.message?.takeIf { it.isNotBlank() } ?: "Update preparation failed",
                    cause = e,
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
                _updateState.value = UpdateDownloadState.Idle
            }

            is InstallLaunchResult.PermissionSettingsOpened -> {
                _updateState.value = UpdateDownloadState.Failed(
                    reason = "Please enable 'Install unknown apps' for Kizzy, then retry.",
                    cause = null,
                )
            }

            is InstallLaunchResult.Failed -> {
                _updateState.value = UpdateDownloadState.Failed(
                    reason = launchResult.reason.takeIf { it.isNotBlank() }
                        ?: "Failed to launch APK installer",
                    cause = null,
                )
            }
        }
    }

    /**
     * Cancels any running OTA download/patching job and resets [updateState] to [UpdateDownloadState.Idle].
     */
    fun dismissUpdateState() {
        activeOtaJob?.cancel()
        activeOtaJob = null
        _updateState.value = UpdateDownloadState.Idle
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
