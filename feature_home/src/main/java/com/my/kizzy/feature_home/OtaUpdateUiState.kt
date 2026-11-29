/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * OtaUpdateUiState.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  * ******************************************************************
 *
 */

package com.my.kizzy.feature_home

import java.io.File

/**
 * UI state representing the end-to-end OTA update lifecycle:
 * manifest check → delta/full download + SHA-256 verification →
 * PackageInstaller launch.
 */
sealed interface OtaUpdateUiState {

    /** No update check has been performed yet. */
    data object Idle : OtaUpdateUiState

    /** A version check is currently in progress. */
    data object Checking : OtaUpdateUiState

    /**
     * The installed version is already equal to or newer than the latest release.
     *
     * @property latestVersionCode The latest version code available.
     * @property versionName       The latest version name available.
     */
    data class UpToDate(
        val versionCode: Int,
        val versionName: String,
    ) : OtaUpdateUiState

    /**
     * A newer release is available.
     *
     * @property release The release metadata from `release.json`.
     */
    data class UpdateAvailable(
        val release: com.my.kizzy.domain.model.release.Release,
    ) : OtaUpdateUiState

    /**
     * Downloading or patching an update.
     *
     * @param progress        `0f..1f` when total bytes are known, or `null` for indeterminate.
     * @param isDelta         `true` when downloading/applying an ABI `.hdiff` patch;
     *                        `false` for full APK.
     * @param statusLabel     Human-readable status text for the progress bar.
     */
    data class Preparing(
        val progress: Float?,
        val isDelta: Boolean,
        val statusLabel: String,
    ) : OtaUpdateUiState

    /**
     * Verified APK ready in cache; passing [apkFile] to
     * [ApkInstallLauncher.launchInstall] starts the Android installer.
     *
     * @property apkFile       Verified APK file ready to be passed through
     *                         [FileProvider] to the package installer.
     * @property versionCode   Target `YYYYMMDDNN` version code of the staged APK.
     * @property versionName   Human-readable version name of the staged APK.
     * @property appliedDelta  `true` if reconstructed via `.hdiff` delta patch;
     *                         `false` if downloaded as a full APK.
     */
    data class ReadyToInstall(
        val apkFile: java.io.File,
        val versionCode: Int,
        val versionName: String,
        val appliedDelta: Boolean,
    ) : OtaUpdateUiState

    /**
     * An error occurred while checking for or preparing an update.
     *
     * @property message Human-readable error message.
     */
    data class Error(
        val message: String,
    ) : OtaUpdateUiState