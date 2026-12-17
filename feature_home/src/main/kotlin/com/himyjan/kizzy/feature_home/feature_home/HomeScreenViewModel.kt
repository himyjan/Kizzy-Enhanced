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

package com.himyjan.kizzy.feature_home

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.domain.model.Resource
import com.himyjan.kizzy.domain.model.release.Release
import com.himyjan.kizzy.domain.model.update.ApkAssetInfo
import com.himyjan.kizzy.domain.model.update.EntryDeltaInfo
import com.himyjan.kizzy.domain.model.update.PreparedApkSource
import com.himyjan.kizzy.domain.model.update.ReleaseManifest
import com.himyjan.kizzy.domain.model.update.StagedInstallCandidate
import com.himyjan.kizzy.domain.model.update.UpdateCacheCleanupMode
import com.himyjan.kizzy.domain.model.update.UpdateCheckResult
import com.himyjan.kizzy.domain.model.update.UpdateDownloadState
import com.himyjan.kizzy.domain.model.update.UpdateStage
import com.himyjan.kizzy.domain.model.update.UpdateUiEvent
import com.himyjan.kizzy.domain.model.update.UpdateUiState
import com.himyjan.kizzy.domain.repository.ReleaseUpdateRepository
import com.himyjan.kizzy.domain.use_case.check_for_update.CheckForUpdateUseCase
import com.himyjan.kizzy.resources.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    // One-shot UI events shared flow (no replay on configuration change).
    private val _events = MutableSharedFlow<UpdateUiEvent>(0, 64)
    /** One-shot update UI events (e.g., entry-delta fallback started, install failed). */
    val events: Flow<UpdateUiEvent> = _events

    // Aggregated UI state for the update status card.
    private val _uiState = MutableStateFlow<UpdateUiState>(UpdateUiState())
    /** Current update UI state observed by the Home screen's status card. */
    val uiState: StateFlow<UpdateUiState> = _uiState.asStateFlow()

    // Tracks "<versionCode>:<abi>" keys that already failed when installed from an entry delta.
    private val failedEntryDeltaKeys = mutableSetOf<String>()
    private var activeCandidate: StagedInstallCandidate? = null

    /** Installed app version code (`YYYYMMDDNN`), resolved from PackageManager. */
    private val currentVersionCode: Int
        get() {
            return try {
                val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, 0).versionCode
                }
                code.toInt()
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
        force: Boolean = false,
        /**
         * When set, only this update method is attempted (no fallback). Wired to the
         * updater popup's manual Entry / Delta / Full APK buttons.
         */
        forcedMethod: com.himyjan.kizzy.domain.model.update.UpdateMethod? = null,
    ) {
        activeOtaJob?.cancel()
        activeOtaJob = viewModelScope.launch {
            _updateState.value = UpdateDownloadState.Idle

            try {
                val result = releaseUpdateRepository.checkForUpdate(
                    currentVersionCode = currentVersionCode,
                    supportedAbis = Build.SUPPORTED_ABIS.orEmpty().toList(),
                    force = force,
                )

                when (result) {
                    is UpdateCheckResult.UpToDate -> {
                        // Already on the latest version: nothing to install. Emit Idle so the
                        // Ready-to-Install dialog (and its Install button -> re-download loop)
                        // is never shown for an empty path.
                        _updateState.value = UpdateDownloadState.Idle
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
                            forcedMethod = forcedMethod,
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
                    reason = e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.update_prepare_failed),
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
                    reason = context.getString(R.string.update_enable_unknown_apps),
                    cause = null,
                )
            }

            is InstallLaunchResult.Failed -> {
                _updateState.value = UpdateDownloadState.Failed(
                    reason = launchResult.reason.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.apk_installer_launch_failed),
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

    // ============================================================================
    // Update candidate preparation (entry-delta + full-APK fallback)
    // ============================================================================

    /**
     * Prepares an update candidate using [ReleaseUpdateRepository.prepareUpdateCandidate],
     * which tries an entry-level delta bundle first and falls back to full-APK download.
     *
     * Emits progress through [_uiState] and records the result as a staged candidate
     * ready for installation.
     *
     * @param manifest Release metadata from [checkForUpdate].
     * @param matchedAbi ABI resolved by [checkForUpdate].
     * @param entryDelta Optional per-entry delta bundle from the manifest.
     * @param fullApk Full APK asset from [checkForUpdate].
     * @param installedApkFile Currently installed APK.
     * @param onProgress Progress callback `0f..1f`.
     */
    fun prepareUpdate(
        manifest: ReleaseManifest,
        matchedAbi: String,
        entryDelta: EntryDeltaInfo?,
        fullApk: ApkAssetInfo,
        installedApkFile: File,
        onProgress: (Float) -> Unit = {},
    ) {
        _uiState.value = _uiState.value.copy(
            stage = UpdateStage.PREPARING_ENTRY_DELTA,
            source = null,
            progress = 0f,
            stagedCandidate = null,
            fallbackReason = null,
            errorMessage = null,
        )

        viewModelScope.launch {
            releaseUpdateRepository.prepareUpdateCandidate(
                manifest = manifest,
                matchedAbi = matchedAbi,
                entryDelta = entryDelta,
                fullApk = fullApk,
                installedApkFile = installedApkFile,
                onProgress = { value ->
                    _uiState.value = _uiState.value.copy(progress = value.coerceIn(0f, 1f))
                },
            ).onSuccess { candidate ->
                _uiState.value = _uiState.value.copy(
                    stage = UpdateStage.READY_TO_INSTALL,
                    source = candidate.source,
                    progress = 1f,
                    stagedCandidate = candidate,
                    errorMessage = null,
                )
                activeCandidate = candidate
            }.onFailure { throwable ->
                _uiState.value = _uiState.value.copy(
                    stage = UpdateStage.FAILED,
                    errorMessage = throwable.message ?: context.getString(R.string.update_prepare_failed),
                )
                _events.tryEmit(UpdateUiEvent.InstallFailed(throwable.message ?: context.getString(R.string.update_prepare_failed)))
            }
        }
    }

    /**
     * Tracks the active install candidate before launching the package installer.
     */
    fun trackPendingCandidate(candidate: StagedInstallCandidate) {
        activeCandidate = candidate
        _uiState.value = _uiState.value.copy(
            stagedCandidate = candidate,
            source = candidate.source,
            errorMessage = null,
        )
    }

    /**
     * Marks the UI as [UpdateStage.INSTALLING] right before launching the installer.
     */
    fun markInstallLaunching() {
        _uiState.value = _uiState.value.copy(
            stage = UpdateStage.INSTALLING,
            errorMessage = null,
        )
    }

    /**
     * Marks the UI as [UpdateStage.FAILED] with [message] and sends an install-failed event.
     */
    fun markInstallLaunchFailed(message: String) {
        activeCandidate = null
        _uiState.value = _uiState.value.copy(
            stage = UpdateStage.FAILED,
            errorMessage = message,
        )
        _events.tryEmit(UpdateUiEvent.InstallFailed(message))
    }

    /**
     * Starts the package installer for the staged [activeCandidate].
     */
    fun startInstall(activity: Activity, requestCode: Int): Boolean {
        val candidate = activeCandidate ?: return false
        _uiState.value = _uiState.value.copy(
            stage = UpdateStage.INSTALLING,
            errorMessage = null,
        )

        return when (val launchResult = installLauncher.launchInstall(candidate.apkFile, activity)) {
            is InstallLaunchResult.Launched -> true
            is InstallLaunchResult.PermissionSettingsOpened -> {
                _uiState.value = _uiState.value.copy(
                    stage = UpdateStage.FAILED,
                    errorMessage = context.getString(R.string.update_enable_unknown_apps),
                )
                false
            }
            is InstallLaunchResult.Failed -> {
                markInstallLaunchFailed(launchResult.reason.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.apk_installer_launch_failed))
                false
            }
        }
    }

    /**
     * Handles the installer activity result. If an entry-patched APK did not complete
     * installation, falls back to full-APK download once per versionCode + abi.
     */
    fun onInstallerResult(
        activity: Activity,
        resultCode: Int,
        installerRequestCode: Int,
    ) {
        val candidate = activeCandidate ?: return
        activeCandidate = null

        if (resultCode == Activity.RESULT_OK) {
            _uiState.value = _uiState.value.copy(
                stage = UpdateStage.IDLE,
                progress = 0f,
                stagedCandidate = null,
                fallbackReason = null,
                errorMessage = null,
            )
            viewModelScope.launch {
                releaseUpdateRepository.cleanupUpdateCaches(
                    mode = UpdateCacheCleanupMode.POST_INSTALL,
                )
            }
            return
        }

        if (candidate.source == PreparedApkSource.ENTRY_DELTA) {
            val failureKey = "${candidate.targetVersionCode}:${candidate.abi}"
            if (failedEntryDeltaKeys.add(failureKey)) {
                val reason = context.getString(R.string.update_entry_delta_fallback)
                _uiState.value = _uiState.value.copy(
                    stage = UpdateStage.FALLING_BACK_TO_FULL_APK,
                    source = PreparedApkSource.FULL_APK,
                    progress = 0f,
                    fallbackReason = reason,
                    errorMessage = null,
                )
                _events.tryEmit(UpdateUiEvent.EntryDeltaFallbackStarted(reason))
            }
        } else {
            _uiState.value = _uiState.value.copy(
                stage = UpdateStage.READY_TO_INSTALL,
                errorMessage = null,
            )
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
