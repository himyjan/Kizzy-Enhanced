/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * GitHubReleaseUpdateRepository.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.data.update

import android.content.Context
import android.os.Build
import com.my.kizzy.domain.model.update.ApkAssetInfo
import com.my.kizzy.domain.model.update.DeltaPatchInfo
import com.my.kizzy.domain.model.update.ReleaseManifest
import com.my.kizzy.domain.model.update.UpdateCheckResult
import com.my.kizzy.domain.model.update.UpdateDownloadState
import com.my.kizzy.domain.repository.ReleaseUpdateRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.coroutines.withContext

/**
 * Hilt-backed implementation of [ReleaseUpdateRepository].
 *
 * Pipeline:
 *   1. Fetch release manifest from GitHub.
 *   2. Compare `versionCode` against installed `currentVersionCode`.
 *   3. Select best-matching APK asset for device ABI.
 *   4. Try matching per-ABI `.hdiff` delta patch:
 *        a. Download patch, verify SHA-256 (`patchSha256`).
 *        b. Patch installed APK → temp file via `DeltaPatcher`.
 *        c. Verify reconstructed APK SHA-256 (`targetApkSha256`).
 *   5. On delta failure or absence, download full APK and verify SHA-256.
 *   6. Stage verified APK in cache for package installer.
 */
class GitHubReleaseUpdateRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val deltaPatcher: DeltaPatcher,
    private val downloader: ApkDownloader,
    private val verifier: ApkVerifier,
    private val json: Json,
) : ReleaseUpdateRepository {

    private companion object {
        const val RELEASE_JSON_URL =
            "https://github.com/himyjan/Kizzy-Enhanced/releases/latest/download/release.json"
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 60_000
    }

    private val stagingDir: File
        get() = File(context.cacheDir, "ota_updates").apply { mkdirs() }

    override suspend fun checkForUpdate(
        currentVersionCode: Int,
        supportedAbis: List<String>,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            val manifest = fetchReleaseManifest()
            if (manifest.versionCode <= currentVersionCode) {
                UpdateCheckResult.UpToDate(
                    latestVersionCode = manifest.versionCode,
                    latestVersionName = manifest.versionName,
                )
            } else {
                val matchedAbi = resolveMatchingAbi(supportedAbis, manifest.apks)
                    ?: return@withContext UpdateCheckResult.Failed(
                        "No compatible APK found in release for ABIs: $supportedAbis",
                    )

                val fullApk = manifest.apks[matchedAbi]
                    ?: manifest.apks["universal"]
                    ?: return@withContext UpdateCheckResult.Failed(
                        "Missing APK asset metadata for ABI '$matchedAbi'",
                    )

                val delta = manifest.deltas.firstOrNull {
                    it.fromVersionCode == currentVersionCode &&
                        it.toVersionCode == manifest.versionCode &&
                        it.abi.equals(matchedAbi, ignoreCase = true)
                }

                UpdateCheckResult.UpdateAvailable(
                    manifest = manifest,
                    matchedAbi = matchedAbi,
                    delta = delta,
                    fullApk = fullApk,
                )
            }
        } catch (e: Exception) {
            UpdateCheckResult.Failed("Failed to check release manifest: ${e.message}", e)
        }
    }

    override fun prepareUpdateApk(
        manifest: ReleaseManifest,
        matchedAbi: String,
        delta: DeltaPatchInfo?,
        fullApk: ApkAssetInfo,
    ): Flow<UpdateDownloadState> = flow {
        val targetApkFile = File(stagingDir, fullApk.file)

        // Reuse an already verified target APK if present on disk.
        if (targetApkFile.exists() && verifier.verifySha256(targetApkFile, fullApk.sha256)) {
            emit(
                UpdateDownloadState.ReadyToInstall(
                    apkAbsolutePath = targetApkFile.absolutePath,
                    usedDelta = false,
                    versionCode = manifest.versionCode,
                    versionName = manifest.versionName,
                )
            )
            return@flow
        }

        // Attempt delta patch first.
        if (delta != null) {
            val deltaSucceeded = tryApplyDelta(
                delta = delta,
                targetApkFile = targetApkFile,
                manifest = manifest,
            )
            if (deltaSucceeded) {
                emit(
                    UpdateDownloadState.ReadyToInstall(
                        apkAbsolutePath = targetApkFile.absolutePath,
                        usedDelta = true,
                        versionCode = manifest.versionCode,
                        versionName = manifest.versionName,
                    )
                )
                return@flow
            }
        }

        // Full-APK fallback when no delta matches or delta patching/verification fails.
        try {
            val tempApkFile = File(stagingDir, "${targetApkFile.name}.download.tmp")
            downloader.download(
                url = fullApk.url,
                destination = tempApkFile,
                expectedSize = fullApk.size,
            )
            if (!verifier.verifySha256(tempApkFile, fullApk.sha256)) {
                tempApkFile.delete()
                emit(
                    UpdateDownloadState.Failed(
                        "Downloaded APK SHA-256 checksum mismatch",
                    ),
                )
                return@flow
            }
            if (targetApkFile.exists()) {
                targetApkFile.delete()
            }
            if (!tempApkFile.renameTo(targetApkFile)) {
                tempApkFile.copyTo(targetApkFile, overwrite = true)
                tempApkFile.delete()
            }
            emit(
                UpdateDownloadState.ReadyToInstall(
                    apkAbsolutePath = targetApkFile.absolutePath,
                    usedDelta = false,
                    versionCode = manifest.versionCode,
                    versionName = manifest.versionName,
                ),
            )
        } catch (e: Exception) {
            emit(
                UpdateDownloadState.Failed(
                    "Failed to download full APK: ${e.message}",
                    e,
                ),
            )
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun fetchReleaseManifest(): ReleaseManifest {
        val rawJson = downloadText(RELEASE_JSON_URL)
        return json.decodeFromString(rawJson)
    }

    private suspend fun downloadText(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
        }
        return try {
            if (conn.responseCode !in 200..299) {
                throw IOException("HTTP ${conn.responseCode} fetching $urlString")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun tryApplyDelta(
        delta: DeltaPatchInfo,
        targetApkFile: File,
        manifest: ReleaseManifest,
    ): Boolean {
        val patchFile = File(stagingDir, delta.file)
        val tempPatchedFile = File(stagingDir, "${targetApkFile.name}.patched.tmp")

        return try {
            // 1. Download delta patch and verify its SHA-256.
            downloader.download(
                url = delta.url,
                destination = patchFile,
                expectedSize = delta.size,
            )
            if (!verifier.verifySha256(patchFile, delta.patchSha256)) {
                patchFile.delete()
                return false
            }

            // 2. Patch against the currently installed APK.
            val installedApk = File(context.applicationInfo.sourceDir)
            deltaPatcher.applyPatch(
                oldApkFile = installedApk,
                patchFile = patchFile,
                outputApkFile = tempPatchedFile,
            )

            // 3. Verify the reconstructed APK SHA-256.
            if (!verifier.verifySha256(tempPatchedFile, delta.targetApkSha256)) {
                tempPatchedFile.delete()
                return false
            }

            // 4. Promote temp file to final target.
            if (targetApkFile.exists()) {
                targetApkFile.delete()
            }
            if (!tempPatchedFile.renameTo(targetApkFile)) {
                tempPatchedFile.copyTo(targetApkFile, overwrite = true)
                tempPatchedFile.delete()
            }

            // Clean up intermediate patch file.
            patchFile.delete()
            true
        } catch (e: Exception) {
            tempPatchedFile.delete()
            patchFile.delete()
            false
        }
    }

    private fun resolveMatchingAbi(
        supportedAbis: List<String>,
        apks: Map<String, ApkAssetInfo>,
    ): String? {
        for (abi in supportedAbis) {
            if (apks.containsKey(abi)) return abi
        }
        return when {
            apks.containsKey("universal") -> "universal"
            else -> apks.keys.firstOrNull()
        }
    }
}
