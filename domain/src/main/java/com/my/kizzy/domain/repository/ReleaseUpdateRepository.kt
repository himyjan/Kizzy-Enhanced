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

package com.my.kizzy.domain.repository

import com.my.kizzy.domain.model.update.ApkAssetInfo
import com.my.kizzy.domain.model.update.DeltaPatchInfo
import com.my.kizzy.domain.model.update.ReleaseManifest
import com.my.kizzy.domain.model.update.UpdateCheckResult
import com.my.kizzy.domain.model.update.UpdateDownloadState
import kotlinx.coroutines.flow.Flow

/**
 * Repository for over-the-air (OTA) update checks and delta/full APK preparation.
 *
 * Implementations handle:
 *   • Fetching the release manifest (`release.json`)
 *   • Selecting the correct APK asset for the device ABI
 *   • Downloading and applying per-ABI `.hdiff` delta patches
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
     */
    suspend fun checkForUpdate(
        currentVersionCode: Int,
        supportedAbis: List<String>,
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
     * @param delta Optional delta patch from [checkForUpdate].
     * @param fullApk Full APK asset from [checkForUpdate].
     */
    fun prepareUpdateApk(
        manifest: ReleaseManifest,
        matchedAbi: String,
        delta: DeltaPatchInfo?,
        fullApk: ApkAssetInfo,
    ): Flow<UpdateDownloadState>
}
