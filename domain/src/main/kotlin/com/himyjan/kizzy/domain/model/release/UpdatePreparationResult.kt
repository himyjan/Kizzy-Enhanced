/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * UpdatePreparationResult.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.model.release

import java.io.File

/**
 * Result of preparing an update via [GitHubReleaseUpdater].
 *
 * @property versionCode The version code of the release (`YYYYMMDDNN`).
 * @property versionName The human-readable version name of the release.
 */
sealed interface UpdatePreparationResult {

    /**
     * The installed version is already equal to or newer than the latest release.
     *
     * @property latestVersionCode The latest version code available.
     * @property latestVersionName The latest version name available.
     */
    data class UpToDate(
        val latestVersionCode: Int,
        val latestVersionName: String,
    ) : UpdatePreparationResult

    /**
     * An update APK has been downloaded, verified via SHA-256, and staged for installation.
     *
     * @property apkFile The verified APK file ready to be passed through [FileProvider]
     * to the package installer.
     * @property versionCode Target `YYYYMMDDNN` version code of the staged APK.
     * @property versionName Human-readable version string of the staged APK.
     * @property appliedDelta `true` if reconstructed via `.hdiff` delta patch;
     * `false` if downloaded as a full APK.
     */
    data class ReadyToInstall(
        val apkFile: File,
        val versionCode: Int,
        val versionName: String,
        val appliedDelta: Boolean,
    ) : UpdatePreparationResult
}