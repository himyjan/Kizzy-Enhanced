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

package com.himyjan.kizzy.domain.model.update

import java.io.File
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

    /**
     * Entry-level delta bundle artifact published alongside full APKs.
     * When present, the client reconstructs the target APK by applying per-entry
     * `.hdiff` patches against the installed APK instead of downloading the full APK.
     */
    @SerialName("entryDelta") val entryDelta: EntryDeltaInfo? = null,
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
 * Per-entry (archive-aware) delta bundle published alongside full APKs in `release.json`.
 *
 * The CI unpacks old/new APKs entry-by-entry, generates per-entry `.hdiff` patches for
 * changed entries, and bundles them into a `.zip`. The client downloads this bundle,
 * applies each `.hdiff` patch against the corresponding entry in the installed APK,
 * copies unchanged/new entries directly, zips the result into a target APK, and verifies
 * SHA-256 against `targetApkSha256`.
 *
 * @property fromVersionCode Installed `YYYYMMDDNN` version code this bundle applies to.
 * @property toVersionCode Target `YYYYMMDDNN` version code produced after patching.
 * @property abi Target Android ABI.
 * @property file Bundle filename (`.zip`) published as a release asset.
 * @property url Direct download URL for the entry-delta bundle.
 * @property size Expected byte size of the bundle.
 * @property bundleSha256 Lowercase hex SHA-256 digest of the bundle `.zip` itself.
 * @property targetApkSha256 Lowercase hex SHA-256 digest expected on the reconstructed full APK.
 */
@Serializable
data class EntryDeltaInfo(
    @SerialName("fromVersionCode") val fromVersionCode: Int = 0,
    @SerialName("toVersionCode") val toVersionCode: Int = 0,
    @SerialName("abi") val abi: String = "",
    @SerialName("file") val file: String = "",
    @SerialName("url") val url: String = "",
    @SerialName("size") val size: Long = 0L,
    @SerialName("bundleSha256") val bundleSha256: String = "",
    @SerialName("targetApkSha256") val targetApkSha256: String = "",
)

/**
 * GitHub release metadata, parsed from the release manifest.
 *
 * @property versionCode Latest release `versionCode` (`YYYYMMDDNN`).
 * @property versionName Human-readable version name.
 * @property apks Full APK artifacts keyed by ABI.
 * @property deltas Per-ABI whole-APK binary delta patches (legacy fallback).
 * @property entryDeltas Per-entry archive-aware delta bundles (preferred when available).
 */
@Serializable
data class ReleaseManifest(
    @SerialName("versionCode") val versionCode: Int = 0,
    @SerialName("versionName") val versionName: String = "",
    @SerialName("apks") val apks: Map<String, ApkAssetInfo> = emptyMap(),
    @SerialName("deltas") val deltas: List<DeltaPatchInfo> = emptyList(),
    @SerialName("entryDeltas") val entryDeltas: List<EntryDeltaInfo> = emptyList(),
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
 * Source of a staged install candidate — whether it came from an entry-delta bundle
 * or a full-APK download fallback. Used by the UI/coordinator to decide retry behavior
 * when installation fails (signature mismatch etc.).
 */
enum class PreparedApkSource {
    /** Staged APK was reconstructed from a per-entry delta bundle. */
    ENTRY_DELTA,
    /** Staged APK was downloaded as a complete full APK. */
    FULL_APK,
}

/**
 * Update preparation method that can be explicitly selected by the user from the updater
 * popup. When null (auto), the repository tries methods in order: entry-delta → hdiff
 * delta → full APK, falling back on each failure. When a value is supplied, only that
 * method is attempted and no fallback occurs.
 */
enum class UpdateMethod {
    /** Smallest download: archive-aware per-entry delta bundle. */
    ENTRY,
    /** Whole-APK binary `.hdiff` patch. */
    DELTA,
    /** Full APK download — guaranteed but largest. */
    FULL_APK,
}

/**
 * Candidate APK staged for installation, with metadata about how it was produced
 * and what SHA-256 it must match.
 */
data class StagedInstallCandidate(
    val apkFile: File,
    val source: PreparedApkSource,
    val targetVersionCode: Int,
    val abi: String,
    val expectedSha256: String,
)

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
            DOWNLOADING_ENTRY_BUNDLE,
            APPLYING_ENTRY_DELTA,
            REBUILDING_APK,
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

/**
 * UI-level update stage, observed by the Home screen's update status card.
 */
enum class UpdateStage {
    IDLE,
    PREPARING_ENTRY_DELTA,
    READY_TO_INSTALL,
    INSTALLING,
    FALLING_BACK_TO_FULL_APK,
    FAILED,
}

/**
 * One-shot UI events delivered via Channel (no replay on configuration change).
 */
sealed interface UpdateUiEvent {
    data class EntryDeltaFallbackStarted(val reason: String) : UpdateUiEvent
    data class InstallFailed(val message: String) : UpdateUiEvent
}

/**
 * Aggregated UI state for the update status card.
 */
data class UpdateUiState(
    val stage: UpdateStage = UpdateStage.IDLE,
    val source: PreparedApkSource? = null,
    val progress: Float = 0f,
    val stagedCandidate: StagedInstallCandidate? = null,
    val fallbackReason: String? = null,
    val errorMessage: String? = null,
)

/**
 * Cleanup modes for coordinating pruning across `update_entry_*`, `full_apk_downloads/`,
 * and `install_ready/` directories.
 */
enum class UpdateCacheCleanupMode {
    /**
     * Right after staging succeeds into `install_ready/`:
     * immediately wipes all `update_entry_*` and `full_apk_downloads/` artifacts,
     * while leaving `install_ready/` untouched for the upcoming installer launch.
     */
    POST_STAGE,

    /**
     * After installation completes or the update flow is dismissed:
     * clears `install_ready/` as well as any remaining `update_entry_*` or `full_apk_downloads/` files.
     */
    POST_INSTALL,

    /**
     * On repository startup:
     * prunes only entries older than [minAgeMs] across all three locations so active
     * downloads, patching, or pending installer reads are not interrupted.
     */
    STARTUP_STALE,
}

/**
 * Summary of a cache cleanup operation.
 */
data class UpdateCacheCleanupSummary(
    val prunedEntryCacheDirs: Int = 0,
    val clearedFullApkItems: Int = 0,
    val clearedInstallReadyItems: Int = 0,
) {
    val totalRemoved: Int
        get() = prunedEntryCacheDirs + clearedFullApkItems + clearedInstallReadyItems
}
