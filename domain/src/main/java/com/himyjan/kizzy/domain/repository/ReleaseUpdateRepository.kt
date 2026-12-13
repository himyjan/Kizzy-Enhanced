/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * ReleaseUpdateRepository.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.repository

import com.himyjan.kizzy.domain.model.update.ApkAssetInfo
import com.himyjan.kizzy.domain.model.update.DeltaPatchInfo
import com.himyjan.kizzy.domain.model.update.EntryDeltaInfo
import com.himyjan.kizzy.domain.model.update.ReleaseManifest
import com.himyjan.kizzy.domain.model.update.StagedInstallCandidate
import com.himyjan.kizzy.domain.model.update.UpdateMethod
import com.himyjan.kizzy.domain.model.update.UpdateCacheCleanupMode
import com.himyjan.kizzy.domain.model.update.UpdateCacheCleanupSummary
import com.himyjan.kizzy.domain.model.update.UpdateCheckResult
import com.himyjan.kizzy.domain.model.update.UpdateDownloadState
import kotlinx.coroutines.flow.Flow
import kotlin.Result

/**
 * Repository for over-the-air (OTA) update checks and delta/full APK preparation.
 *
 * Implementations handle:
 *   • Fetching the release manifest (`release.json`)
 *   • Selecting the correct APK asset for the device ABI
 *   • Downloading and applying per-ABI `.hdiff` delta patches (whole-APK legacy)
 *   • Downloading and applying per-entry archive-aware delta bundles (entry-level)
 *   • Falling back to full-APK download when deltas are unavailable
 *   • SHA-256 verification at every step
 *   • Staging the verified APK for the system package installer
 *
 * This interface is intentionally Android-free so it can be unit-tested on the JVM.
 */
interface ReleaseUpdateRepository {

    /**
     * Checks for a newer release and resolves the best ABI, delta, and full-APK fallbacks.
     *
     * @param currentVersionCode Installed app `versionCode` (`YYYYMMDDNN`).
     * @param supportedAbis Device ABIs in preference order (e.g. `["arm64-v8a", "armeabi-v7a"]`).
     * @param force When `true`, bypasses the update-check cooldown and always fetches from the network.
     *              Used for manual "Check for Update" taps and retry-after-missing-file scenarios.
     */
    suspend fun checkForUpdate(
        currentVersionCode: Int,
        supportedAbis: List<String>,
        force: Boolean = false,
    ): UpdateCheckResult

    /**
     * Prepares an update APK and emits progress states.
     *
     * When a matching `.hdiff` delta is available it is applied against the installed APK;
     * otherwise a full APK is downloaded and verified. Emits [UpdateDownloadState.ReadyToInstall]
     * with a verified APK path, or [UpdateDownloadState.Failed] on error.
     *
     * @param manifest Release metadata from [checkForUpdate].
     * @param matchedAbi ABI resolved by [checkForUpdate].
     * @param delta Optional whole-APK delta patch from [checkForUpdate].
     * @param fullApk Full APK asset from [checkForUpdate].
     */
    fun prepareUpdateApk(
        manifest: ReleaseManifest,
        matchedAbi: String,
        delta: DeltaPatchInfo?,
        fullApk: ApkAssetInfo,
        /**
         * When set, only this method is used with no fallback to the others. When null,
         * methods are tried in order: entry-delta → .hdiff delta → full APK.
         */
        forcedMethod: UpdateMethod? = null,
    ): Flow<UpdateDownloadState>

    /**
     * Prepares an update candidate staged for installation, preferring an entry-level
     * archive-aware delta bundle when available, falling back to full-APK download.
     *
     * Returns [Result.success] with a [StagedInstallCandidate] indicating how the APK
     * was produced ([PreparedApkSource.ENTRY_DELTA] or [PreparedApkSource.FULL_APK]).
     * Returns [Result.failure] when neither path can produce a verified APK.
     *
     * Every failure (network error, SHA-256 mismatch, missing base entry, HPatch error,
     * bundle size over cap) falls through to full-APK download automatically.
     *
     * @param manifest Release metadata from [checkForUpdate].
     * @param matchedAbi ABI resolved by [checkForUpdate].
     * @param entryDelta Optional per-entry delta bundle from the manifest.
     * @param fullApk Full APK asset from [checkForUpdate].
     * @param installedApkFile Currently installed APK (defaults to app source APK in impl).
     * @param onProgress Progress callback `0f..1f`.
     */
    suspend fun prepareUpdateCandidate(
        manifest: ReleaseManifest,
        matchedAbi: String,
        entryDelta: EntryDeltaInfo?,
        fullApk: ApkAssetInfo,
        installedApkFile: java.io.File,
        onProgress: (Float) -> Unit = {},
    ): Result<StagedInstallCandidate>

    /**
     * Coordinates cleanup across `update_entry_*`, `full_apk_downloads/`, and
     * `install_ready/` directories according to [mode].
     *
     * @param mode Cleanup mode determining which directories to prune.
     * @param minAgeMs Minimum age in milliseconds for entries to be pruned
     *   (used by [UpdateCacheCleanupMode.STARTUP_STALE]).
     */
    suspend fun cleanupUpdateCaches(
        mode: UpdateCacheCleanupMode,
        minAgeMs: Long = 0L,
    ): UpdateCacheCleanupSummary
}
