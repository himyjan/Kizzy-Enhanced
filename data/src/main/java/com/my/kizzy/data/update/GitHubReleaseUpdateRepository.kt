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
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import com.my.kizzy.preference.Prefs
import kotlin.time.Duration.Companion.seconds

private const val UPDATE_CHECK_COOLDOWN_MS: Long = 6 * 60 * 1000 // 6 minutes

/**
 * Hilt-backed implementation of [ReleaseUpdateRepository] handling release manifest checks,
 * per-ABI `hdiffz`/`hpatchz` delta patching, SHA-256 verification, full-APK fallback,
 * and aggressive staging cache cleanup to prevent disk bloat.
 *
 * Pipeline:
 *   1. Fetch and decode `release.json` from GitHub Releases.
 *   2. Compare `manifest.versionCode` against the installed `currentVersionCode`.
 *   3. Select the best-matching ABI (`supportedAbis` -> `universal` -> first available).
 *   4. Attempt a matching delta patch (`fromVersionCode == currentVersionCode` and `toVersionCode == manifest.versionCode`):
 *        a. Download `.hdiff` patch and verify `patchSha256`.
 *        b. Patch currently installed APK into a temporary output file via [DeltaPatcher].
 *        c. Verify reconstructed APK SHA-256 against `targetApkSha256` and atomically promote.
 *        d. Delete intermediate `.hdiff` and temporary files immediately.
 *   5. Fall back to full APK download + SHA-256 verification if no delta applies or patching fails.
 *   6. Stage the verified APK in `cacheDir/ota_updates` (exposed via `FileProvider`) and purge stale files.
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
        const val STAGING_DIR_NAME = "ota_updates"
        const val PATCHER_CACHE_DIR_NAME = "hpatchz_bin"
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 60_000
    }

    /**
     * Directory inside app cache used to stage downloaded/patched APKs for `FileProvider` handoff.
     * Kept in `cacheDir` so Android can reclaim it under storage pressure and we can purge old builds.
     */
    private val stagingDir: File
        get() = File(context.cacheDir, STAGING_DIR_NAME).apply { mkdirs() }

    /**
     * Purges staged update files in `ota_updates` so outdated APKs and intermediate patch
     * artifacts do not linger and consume device disk space.
     *
     * @param keepFileName Optional file name inside `stagingDir` to keep (for example, an already
     *   verified target APK currently being prepared/installed). Pass `null` to delete everything.
     * @param includePatcherCache When `true`, also removes extracted `hpatchz` binaries from `codeCacheDir`.
     */
    fun purgeStagedArtifacts(
        keepFileName: String? = null,
        includePatcherCache: Boolean = false,
    ) {
        if (stagingDir.exists()) {
            stagingDir.listFiles()?.forEach { file ->
                if (file.name != keepFileName) {
                    file.deleteRecursively()
                }
            }
            if (keepFileName == null && stagingDir.listFiles()?.isEmpty() == true) {
                stagingDir.delete()
            }
        }
        if (includePatcherCache) {
            File(context.codeCacheDir, PATCHER_CACHE_DIR_NAME).deleteRecursively()
        }
    }

    override suspend fun checkForUpdate(
        currentVersionCode: Int,
        supportedAbis: List<String>,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        // Cooldown guard: skip network fetch if checked recently.
        val lastCheck = Prefs.getLastUpdateCheckMillis()
        val now = SystemClock.elapsedRealtime()
        if (lastCheck != 0L && (now - lastCheck) < UPDATE_CHECK_COOLDOWN_MS) {
            val cached = Prefs.getSavedLatestRelease()
            if (cached != null && cached.versionCode > currentVersionCode) {
                return@withContext UpdateCheckResult.UpdateAvailable(
                    manifest = ReleaseManifest(
                        versionCode = cached.versionCode,
                        versionName = cached.versionName,
                        apks = emptyMap(),
                        deltas = emptyList(),
                    ),
                    matchedAbi = supportedAbis.firstOrNull() ?: "universal",
                    delta = null,
                    fullApk = ApkAssetInfo(
                        file = "",
                        url = "",
                        size = 0L,
                        sha256 = "",
                    ),
                )
            }
            return@withContext UpdateCheckResult.UpToDate(
                latestVersionCode = cached?.versionCode ?: currentVersionCode,
                latestVersionName = cached?.versionName ?: "",
            )
        }

        try {
            val manifest = fetchReleaseManifest()
            if (manifest.versionCode <= currentVersionCode) {
                // Already on the latest release or newer: purge any leftover staged artifacts.
                purgeStagedArtifacts(keepFileName = null, includePatcherCache = true)
                UpdateCheckResult.UpToDate(
                    latestVersionCode = manifest.versionCode,
                    latestVersionName = manifest.versionName,
                ).also {
                    // Record successful check time.
                    Prefs.saveLastUpdateCheckMillis(SystemClock.elapsedRealtime())
                }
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
                ).also {
                    // Record successful check time.
                    Prefs.saveLastUpdateCheckMillis(SystemClock.elapsedRealtime())
                }
            }
        } catch (e: CancellationException) {
            throw e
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

        // Remove any prior or unrelated staged APKs, patches, or temp files before preparing this build.
        purgeStagedArtifacts(keepFileName = targetApkFile.name, includePatcherCache = false)

        // Reuse an already-verified target APK only when it matches the exact target SHA-256.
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

        // Attempt per-ABI delta patching first when a matching patch is available.
        if (delta != null) {
            val deltaSucceeded = tryApplyDelta(
                delta = delta,
                targetApkFile = targetApkFile,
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

        // Fallback to downloading and verifying the full APK when delta is absent or fails.
        val tempApkFile = File(stagingDir, "${targetApkFile.name}.download.tmp")
        try {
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

            promoteTempFile(tempApkFile, targetApkFile)

            emit(
                UpdateDownloadState.ReadyToInstall(
                    apkAbsolutePath = targetApkFile.absolutePath,
                    usedDelta = false,
                    versionCode = manifest.versionCode,
                    versionName = manifest.versionName,
                ),
            )
        } catch (e: CancellationException) {
            tempApkFile.delete()
            throw e
        } catch (e: Exception) {
            tempApkFile.delete()
            emit(
                UpdateDownloadState.Failed(
                    "Failed to download full APK: ${e.message}",
                    e,
                ),
            )
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Fetches and decodes `release.json` from the latest GitHub release.
     */
    private suspend fun fetchReleaseManifest(): ReleaseManifest {
        val rawJson = downloadText(RELEASE_JSON_URL)
        return json.decodeFromString<ReleaseManifest>(rawJson)
    }

    /**
     * Performs an HTTP GET request with explicit timeouts and redirect handling.
     */
    private suspend fun downloadText(urlString: String): String = withContext(Dispatchers.IO) {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IOException("HTTP ${conn.responseCode} fetching $urlString")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Downloads a delta patch, verifies its checksum, patches the currently installed APK into a
     * temporary file, verifies the resulting APK checksum, and promotes it to [targetApkFile].
     * Always cleans up intermediate patch and temporary files in `finally`.
     */
    private suspend fun tryApplyDelta(
        delta: DeltaPatchInfo,
        targetApkFile: File,
    ): Boolean {
        val patchFile = File(stagingDir, delta.file)
        val tempPatchedFile = File(stagingDir, "${targetApkFile.name}.patched.tmp")

        return try {
            // 1. Download delta patch and verify its SHA-256 before patching.
            downloader.download(
                url = delta.url,
                destination = patchFile,
                expectedSize = delta.size,
            )
            if (!verifier.verifySha256(patchFile, delta.patchSha256)) {
                return false
            }

            // 2. Patch against the currently installed APK source path.
            val installedApk = File(context.applicationInfo.sourceDir)
            if (!installedApk.exists() || !installedApk.isFile) {
                return false
            }
            deltaPatcher.applyPatch(
                oldApkFile = installedApk,
                patchFile = patchFile,
                outputApkFile = tempPatchedFile,
            )

            // 3. Verify the reconstructed target APK SHA-256 before exposing it for install.
            if (!verifier.verifySha256(tempPatchedFile, delta.targetApkSha256)) {
                return false
            }

            // 4. Atomically promote patched APK to the final staged target file.
            promoteTempFile(tempPatchedFile, targetApkFile)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } finally {
            // Always remove intermediate patch and temporary patched files so disk space is reclaimed.
            patchFile.delete()
            tempPatchedFile.delete()
        }
    }

    /**
     * Replaces [destination] with [tempFile] via atomic rename when possible,
     * falling back to overwrite copy + delete when needed across filesystems or OEMs.
     */
    private fun promoteTempFile(tempFile: File, destination: File) {
        if (destination.exists()) {
            destination.delete()
        }
        if (!tempFile.renameTo(destination)) {
            tempFile.copyTo(destination, overwrite = true)
            tempFile.delete()
        }
    }

    /**
     * Picks the first supported ABI present in [apks], falling back to `"universal"`
     * or the first available entry.
     */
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