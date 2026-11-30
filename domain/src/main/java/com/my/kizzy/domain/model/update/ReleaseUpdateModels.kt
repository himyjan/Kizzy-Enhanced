/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * ReleaseUpdateModels.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.domain.model.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Full APK artifact published in a release, keyed by ABI.
 */
@Serializable
data class ApkAssetInfo(
    @SerialName("file") val file: String = "",
    @SerialName("url") val url: String = "",
    @SerialName("size") val size: Long = 0L,
    @SerialName("sha256") val sha256: String = "",
)

/**
 * Per-ABI binary delta patch (`.hdiff`) published in `release.json`.
 *
 * @property fromVersionCode Installed `YYYYMMDDNN` version code this patch applies to.
 * @property toVersionCode Target `YYYYMMDDNN` version code produced after patching.
 * @property abi Target Android ABI (e.g., `arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`, `universal`).
 * @property file Patch filename.
 * @property url Direct download URL for the `.hdiff` patch.
 * @property size Expected byte size of the `.hdiff` patch.
 * @property patchSha256 Lowercase hex SHA-256 digest of the `.hdiff` patch itself.
 * @property targetApkSha256 Lowercase hex SHA-256 digest expected on the reconstructed full APK.
 */
@Serializable
data class DeltaPatchInfo(
    @SerialName("fromVersionCode") val fromVersionCode: Int = 0,
    @SerialName("toVersionCode") val toVersionCode: Int = 0,
    @SerialName("abi") val abi: String = "",
    @SerialName("file") val file: String = "",
    @SerialName("url") val url: String = "",
    @SerialName("size") val size: Long = 0L,
    @SerialName("patchSha256") val patchSha256: String = "",
    @SerialName("targetApkSha256") val targetApkSha256: String = "",
)

/**
 * GitHub release metadata, parsed from the release manifest.
 *
 * @property versionCode Latest release `versionCode` (`YYYYMMDDNN`).
 * @property versionName Human-readable version name.
 * @property apks Full APK artifacts keyed by ABI.
 * @property deltas Per-ABI binary delta patches.
 */
@Serializable
data class ReleaseManifest(
    @SerialName("versionCode") val versionCode: Int = 0,
    @SerialName("versionName") val versionName: String = "",
    @SerialName("apks") val apks: Map<String, ApkAssetInfo> = emptyMap(),
    @SerialName("deltas") val deltas: List<DeltaPatchInfo> = emptyList(),
)

/**
 * Result of checking for an available update.
 */
sealed interface UpdateCheckResult {

    /** The installed version is already equal to or newer than the latest release. */
    data class UpToDate(
        val latestVersionCode: Int,
        val latestVersionName: String,
    ) : UpdateCheckResult

    /** A newer release is available with resolved ABI, delta, and full-APK fallbacks. */
    data class UpdateAvailable(
        val manifest: ReleaseManifest,
        val matchedAbi: String,
        val delta: DeltaPatchInfo?,
        val fullApk: ApkAssetInfo,
    ) : UpdateCheckResult

    /** The update check failed. */
    data class Failed(val reason: String, val cause: Throwable? = null) : UpdateCheckResult
}

/**
 * Progress states emitted while preparing an update APK.
 */
sealed interface UpdateDownloadState {

    /** No operation in progress. */
    object Idle : UpdateDownloadState

    /** Download/patch/verify progress. */
    data class Progress(
        val stage: Stage,
        val bytesRead: Long,
        val totalBytes: Long?,
    ) : UpdateDownloadState {
        enum class Stage {
            DOWNLOADING_DELTA,
            APPLYING_DELTA,
            DOWNLOADING_FULL_APK,
            VERIFYING_CHECKSUM,
        }
    }

    /** Verified APK staged and ready for the package installer. */
    data class ReadyToInstall(
        val apkAbsolutePath: String,
        val usedDelta: Boolean,
        val versionCode: Int,
        val versionName: String,
    ) : UpdateDownloadState

    /** Preparation failed. */
    data class Failed(val reason: String, val cause: Throwable? = null) : UpdateDownloadState
}
