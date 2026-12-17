/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * OtaUpdateUiState.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  * *****************************************************************
 *
 */

package com.himyjan.kizzy.feature_home

import com.himyjan.kizzy.domain.model.release.Release
import java.io.File

/**
 * UI state representing the end-to-end OTA update and rollback lifecycle:
 * manifest check -> delta/full download + SHA-256 verification -> PackageInstaller launch.
 */
sealed interface OtaUpdateUiState {

    /** No update or rollback operation is currently active. */
    data object Idle : OtaUpdateUiState

    /** A version check is currently in progress. */
    data object Checking : OtaUpdateUiState

    /**
     * The installed build already matches or exceeds the latest published release.
     */
    data class UpToDate(
        val versionCode: Int,
        val versionName: String,
    ) : OtaUpdateUiState

    /**
     * A newer release manifest is available.
     */
    data class UpdateAvailable(
        val release: Release,
    ) : OtaUpdateUiState

    /**
     * Downloading, hashing, or delta-patching an update or rollback package.
     *
     * @property progress    `0f..1f` when byte length is known, or `null` for indeterminate.
     * @property isDelta     `true` when applying an ABI `.hdiff` patch; `false` for full APK.
     * @property statusLabel Human-readable status text shown in the progress UI.
     */
    data class Preparing(
        val progress: Float?,
        val isDelta: Boolean,
        val statusLabel: String,
    ) : OtaUpdateUiState

    /**
     * Verified APK staged in cache and ready to pass to [ApkInstallLauncher.launchInstall].
     */
    data class ReadyToInstall(
        val apkFile: File,
        val versionCode: Int,
        val versionName: String,
        val appliedDelta: Boolean,
    ) : OtaUpdateUiState

    /**
     * Terminal error state for an update check, package preparation, or installer launch.
     *
     * @property message    Human-readable error description.
     * @property isRollback `true` when the failure occurred during a rollback flow.
     */
    data class Error(
        val message: String,
        val isRollback: Boolean = false,
    ) : OtaUpdateUiState
}