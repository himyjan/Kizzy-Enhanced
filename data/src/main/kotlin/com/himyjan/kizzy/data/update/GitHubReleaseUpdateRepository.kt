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

package com.himyjan.kizzy.data.update

import android.content.Context
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.model.update.ApkAssetInfo
import com.himyjan.kizzy.domain.model.update.DeltaPatchInfo
import com.himyjan.kizzy.domain.model.update.EntryDeltaInfo
import com.himyjan.kizzy.domain.model.update.PreparedApkSource
import com.himyjan.kizzy.domain.model.update.ReleaseManifest
import com.himyjan.kizzy.domain.model.update.StagedInstallCandidate
import com.himyjan.kizzy.domain.model.update.UpdateCacheCleanupMode
import com.himyjan.kizzy.domain.model.update.UpdateCacheCleanupSummary
import com.himyjan.kizzy.domain.model.update.UpdateCheckResult
import com.himyjan.kizzy.domain.model.update.UpdateDownloadState
import com.himyjan.kizzy.domain.model.update.UpdateMethod
import com.himyjan.kizzy.domain.repository.ReleaseUpdateRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import com.himyjan.kizzy.data.di.ApplicationScope
import jakarta.inject.Inject
import android.os.Build
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import com.himyjan.kizzy.preference.Prefs
import kotlin.Result
import kotlin.time.Duration.Companion.seconds

private val UPDATE_CHECK_COOLDOWN_MS: Long = 6L * 60 * 60 * 1000 // 6 hours — prevents the update badge from reappearing on every cold open after a successful install
private const val DEFAULT_BUFFER_SIZE: Int = 8192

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
    private val logger: Logger,
    @ApplicationScope private val appScope: CoroutineScope,
) : ReleaseUpdateRepository {

    private companion object {
        private const val TAG = "GitHubReleaseUpdateRepository"
        const val RELEASE_JSON_URL =
            "https://github.com/himyjan/Kizzy-Enhanced/releases/latest/download/release.json"
        const val STAGING_DIR_NAME = "ota_updates"
        const val PATCHER_CACHE_DIR_NAME = "hpatchz_bin"
        const val ENTRY_CACHE_PREFIX = "update_entry_"
        const val INSTALL_STAGE_DIR_NAME = "install_ready"
        const val FULL_APK_CACHE_DIR_NAME = "full_apk_downloads"
        const val DEFAULT_STALE_CACHE_GRACE_MS = 5 * 60 * 1000L
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 60_000
    }

    init {
        // Prune stale update caches left by interrupted/canceled updates.
        appScope.launch(Dispatchers.IO) {
            try {
                cleanupUpdateCaches(mode = UpdateCacheCleanupMode.STARTUP_STALE)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
    }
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
        force: Boolean,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        // Cooldown guard: skip network fetch if checked recently (unless forced).
        // Uses LAST_OTA_CHECK_MILLIS (separate from LAST_UPDATE_CHECK_MILLIS used by
        // KizzyRepositoryImpl) so the settings-screen release check doesn't poison the
        // OTA cooldown with a cached GitHub Release that has empty APK data.
        val lastCheck = Prefs.getLastOtaCheckMillis()
        val now = System.currentTimeMillis()
        if (!force && lastCheck != 0L && (now - lastCheck) < UPDATE_CHECK_COOLDOWN_MS) {
            val cached = Prefs.getSavedLatestRelease()
            if (cached != null && cached.versionCode > currentVersionCode) {
                val matchedAbi = supportedAbis.firstOrNull { cached.apks.containsKey(it) }
                    ?: cached.apks.keys.firstOrNull()
                    ?: supportedAbis.firstOrNull()
                    ?: "universal"
                val cachedApk = cached.apks[matchedAbi] ?: cached.apks["universal"]
                val cachedDelta = cached.deltas.firstOrNull {
                    it.fromVersionCode == currentVersionCode &&
                        it.toVersionCode == cached.versionCode &&
                        it.abi.equals(matchedAbi, ignoreCase = true)
                }?.let { d ->
                    DeltaPatchInfo(
                        fromVersionCode = d.fromVersionCode,
                        toVersionCode = d.toVersionCode,
                        abi = d.abi,
                        file = d.file,
                        url = d.url,
                        size = d.size,
                        patchSha256 = d.patchSha256,
                        targetApkSha256 = d.targetApkSha256,
                    )
                }
                return@withContext UpdateCheckResult.UpdateAvailable(
                    manifest = ReleaseManifest(
                        versionCode = cached.versionCode,
                        versionName = cached.versionName,
                        apks = cached.apks.mapValues { (_, v) ->
                            ApkAssetInfo(file = v.file, url = v.url, size = v.size, sha256 = v.sha256)
                        },
                        deltas = cached.deltas.map { d ->
                            DeltaPatchInfo(
                                fromVersionCode = d.fromVersionCode,
                                toVersionCode = d.toVersionCode,
                                abi = d.abi,
                                file = d.file,
                                url = d.url,
                                size = d.size,
                                patchSha256 = d.patchSha256,
                                targetApkSha256 = d.targetApkSha256,
                            )
                        },
                    ),
                    matchedAbi = matchedAbi,
                    delta = cachedDelta,
                    fullApk = cachedApk?.let {
                        ApkAssetInfo(file = it.file, url = it.url, size = it.size, sha256 = it.sha256)
                    } ?: ApkAssetInfo(file = "", url = "", size = 0L, sha256 = ""),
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
                    Prefs.saveLastOtaCheckMillis(System.currentTimeMillis())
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
                    Prefs.saveLastOtaCheckMillis(System.currentTimeMillis())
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
        forcedMethod: UpdateMethod?,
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

        // 1. Try entry-level (archive-aware) delta bundle first — smallest download,
        //    patches only changed entries, lower peak memory than full-archive binary diff.
        //    Skipped when the user explicitly requested DELTA or FULL_APK.
        val installedVersionCode = runCatching {
            val pkgInfo = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                context.packageManager.getPackageInfo(context.packageName, 0)
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode
            }
        }.getOrDefault(0)
        val entryDelta = manifest.entryDeltas.firstOrNull {
            it.fromVersionCode == installedVersionCode &&
                it.toVersionCode == manifest.versionCode &&
                it.abi.equals(matchedAbi, ignoreCase = true)
        } ?: fullApk.entryDelta
        if (forcedMethod == UpdateMethod.ENTRY && entryDelta == null) {
            emit(UpdateDownloadState.Failed("Entry delta is not available for ABI $matchedAbi"))
            return@flow
        }
        val tryEntry = forcedMethod == null || forcedMethod == UpdateMethod.ENTRY
        if (tryEntry && entryDelta != null) {
            val installedApk = File(context.applicationInfo.sourceDir)
            if (installedApk.isFile) {
                emit(
                    UpdateDownloadState.Progress(
                        stage = UpdateDownloadState.Progress.Stage.DOWNLOADING_ENTRY_BUNDLE,
                        bytesRead = 0L,
                        totalBytes = entryDelta.size,
                    )
                )
                // Bridge entry-bundle fraction progress (0f..1f) into UpdateDownloadState.Progress.
                val patchedApk = try {
                    kotlinx.coroutines.coroutineScope {
                        val ch = kotlinx.coroutines.channels.Channel<UpdateDownloadState.Progress>(kotlinx.coroutines.channels.Channel.BUFFERED)
                        val job = this@coroutineScope.launch { for (st in ch) emit(st) }
                        try {
                            applyEntryDeltaBundle(
                                baseApk = installedApk,
                                bundleInfo = entryDelta,
                                onProgress = { fraction ->
                                    val total = entryDelta.size.takeIf { it > 0L } ?: 100L
                                    ch.trySend(
                                        UpdateDownloadState.Progress(
                                            stage = UpdateDownloadState.Progress.Stage.DOWNLOADING_ENTRY_BUNDLE,
                                            bytesRead = (fraction.coerceIn(0f, 1f) * total).toLong(),
                                            totalBytes = total,
                                        ),
                                    )
                                },
                            )
                        } finally {
                            ch.close()
                            job.cancel(); job.join()
                        }
                    }
                } catch (e: Exception) {
                    logger.w(TAG, "Entry delta patching failed: ${e.message}")
                    null
                }
                if (patchedApk != null) {
                    val stagedResult = stageApkForInstallAndPrune(
                        preparedApk = patchedApk,
                        targetVersionCode = manifest.versionCode,
                        abi = matchedAbi,
                        expectedSha256 = entryDelta.targetApkSha256,
                    )
                    if (stagedResult.isSuccess) {
                        val stagedFile = stagedResult.getOrThrow()
                        logger.d(TAG, "Update applied via entry_delta bundle")
                        emit(
                            UpdateDownloadState.ReadyToInstall(
                                apkAbsolutePath = stagedFile.absolutePath,
                                usedDelta = true,
                                versionCode = manifest.versionCode,
                                versionName = manifest.versionName,
                            )
                        )
                        return@flow
                    }
                }
                if (forcedMethod == UpdateMethod.ENTRY) {
                    emit(UpdateDownloadState.Failed("Entry delta failed for ABI $matchedAbi"))
                    return@flow
                }
            }
        } else if (forcedMethod == UpdateMethod.ENTRY) {
            emit(UpdateDownloadState.Failed("Installed APK not found for entry delta"))
            return@flow
        }

        // 2. Try per-ABI .hdiff binary diff second — handles structural changes better
        //    at the cost of a larger download and more CPU/memory. Skipped when the user
        //    explicitly requested ENTRY or FULL_APK.
        if (forcedMethod == UpdateMethod.DELTA && delta == null) {
            emit(UpdateDownloadState.Failed("Delta patch is not available for ABI $matchedAbi"))
            return@flow
        }
        val tryDelta = forcedMethod == null || forcedMethod == UpdateMethod.DELTA
        if (tryDelta && delta != null) {
            emit(
                UpdateDownloadState.Progress(
                    stage = UpdateDownloadState.Progress.Stage.DOWNLOADING_DELTA,
                    bytesRead = 0L,
                    totalBytes = delta.size,
                )
            )
            // Bridge delta download progress into UpdateDownloadState.Progress.
            val deltaSucceeded = kotlinx.coroutines.coroutineScope {
                val ch = kotlinx.coroutines.channels.Channel<UpdateDownloadState.Progress>(kotlinx.coroutines.channels.Channel.BUFFERED)
                val job = this@coroutineScope.launch { for (st in ch) emit(st) }
                try {
                    tryApplyDelta(
                        delta = delta,
                        targetApkFile = targetApkFile,
                        onProgress = { frac ->
                            val total = delta.size.takeIf { it > 0L } ?: 100L
                            ch.trySend(
                                UpdateDownloadState.Progress(
                                    stage = UpdateDownloadState.Progress.Stage.DOWNLOADING_DELTA,
                                    bytesRead = ((frac ?: 0f).coerceIn(0f, 1f) * total).toLong(),
                                    totalBytes = total,
                                ),
                            )
                        },
                    )
                } finally {
                    ch.close()
                    job.cancel(); job.join()
                }
            }
            if (deltaSucceeded) {
                logger.d(TAG, "Update applied via .hdiff delta")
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

        // 3. Fallback to downloading and verifying the full APK when both deltas are
        //    absent or fail — guaranteed to work but largest download.
        //    When the user forced ENTRY or DELTA, do NOT silently fall back: report the
        //    failure so the explicit method selection is honest.
        if (forcedMethod == UpdateMethod.ENTRY || forcedMethod == UpdateMethod.DELTA) {
            emit(
                UpdateDownloadState.Failed(
                    reason = "Selected ${forcedMethod.name} update method failed or is unavailable",
                ),
            )
            return@flow
        }
        emit(
            UpdateDownloadState.Progress(
                stage = UpdateDownloadState.Progress.Stage.DOWNLOADING_FULL_APK,
                bytesRead = 0L,
                totalBytes = fullApk.size,
            )
        )
        val tempApkFile = File(stagingDir, "${targetApkFile.name}.download.tmp")
        try {
            // Bridge full APK download progress into UpdateDownloadState.Progress.
            kotlinx.coroutines.coroutineScope {
                val ch = kotlinx.coroutines.channels.Channel<UpdateDownloadState.Progress>(kotlinx.coroutines.channels.Channel.BUFFERED)
                val job = this@coroutineScope.launch { for (st in ch) emit(st) }
                try {
                    downloader.downloadBytes(
                        url = fullApk.url,
                        destination = tempApkFile,
                        expectedSize = fullApk.size.takeIf { it > 0L },
                        onProgress = { byteProgress ->
                            val total = byteProgress.totalBytes ?: fullApk.size.takeIf { it > 0L }
                            ch.trySend(
                                UpdateDownloadState.Progress(
                                    stage = UpdateDownloadState.Progress.Stage.DOWNLOADING_FULL_APK,
                                    bytesRead = byteProgress.bytesRead,
                                    totalBytes = total,
                                ),
                            )
                        },
                    )
                } finally {
                    ch.close()
                    job.cancel(); job.join()
                }
            }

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

            logger.d(TAG, "Update applied via full_apk download")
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
        onProgress: ((Float?) -> Unit)? = null,
    ): Boolean {
        val patchFile = File(stagingDir, delta.file)
        val tempPatchedFile = File(stagingDir, "${targetApkFile.name}.patched.tmp")

        return try {
            // 1. Download delta patch and verify its SHA-256 before patching.
            downloader.download(
                url = delta.url,
                destination = patchFile,
                expectedSize = delta.size,
                onProgress = onProgress,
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

    // ============================================================================
    // Entry-level delta patching: prepareUpdateCandidate + helpers
    // ============================================================================

    /**
     * Prepares an update candidate staged for installation, preferring an entry-level
     * archive-aware delta bundle when available, falling back to full-APK download.
     *
     * Every failure falls through to full-APK download automatically.
     */
    override suspend fun prepareUpdateCandidate(
        manifest: ReleaseManifest,
        matchedAbi: String,
        entryDelta: EntryDeltaInfo?,
        fullApk: ApkAssetInfo,
        installedApkFile: File,
        onProgress: (Float) -> Unit,
    ): Result<StagedInstallCandidate> {
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val currentVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode
        }

        // 1. Try entry-level delta bundle first.
        if (entryDelta != null && installedApkFile.isFile) {
            val patchedApk = runCatching {
                applyEntryDeltaBundle(
                    baseApk = installedApkFile,
                    bundleInfo = entryDelta,
                    onProgress = onProgress,
                )
            }.getOrNull()

            if (patchedApk != null) {
                return stageApkForInstallAndPrune(
                    preparedApk = patchedApk,
                    targetVersionCode = manifest.versionCode,
                    abi = matchedAbi,
                    expectedSha256 = entryDelta.targetApkSha256,
                ).map { staged ->
                    StagedInstallCandidate(
                        apkFile = staged,
                        source = PreparedApkSource.ENTRY_DELTA,
                        targetVersionCode = manifest.versionCode,
                        abi = matchedAbi,
                        expectedSha256 = entryDelta.targetApkSha256,
                    )
                }
            }
            onProgress(0f)
        }

        // 2. Fall back to full-APK download + verify + stage.
        return downloadAndStageFullApkFallback(
            manifest = manifest,
            abi = matchedAbi,
            onProgress = onProgress,
        )
    }

    /**
     * Downloads and verifies the full APK, stages it into `install_ready`, and prunes
     * all `update_entry_*` staging folders immediately.
     */
    suspend fun downloadAndStageFullApkFallback(
        manifest: ReleaseManifest,
        abi: String,
        onProgress: (Float) -> Unit = {},
    ): Result<StagedInstallCandidate> {
        val fullApkInfo = manifest.apks[abi]
            ?: manifest.apks["universal"]
            ?: return Result.failure(
                IllegalStateException("No release APK found for ABI '$abi'"),
            )

        val fullApk = downloadFullApkVerified(
            apkInfo = fullApkInfo,
            onProgress = onProgress,
        ).getOrElse { return Result.failure(it) }

        val stagedApk = stageApkForInstallAndPrune(
            preparedApk = fullApk,
            targetVersionCode = manifest.versionCode,
            abi = abi,
            expectedSha256 = fullApkInfo.sha256,
        ).getOrElse { return Result.failure(it) }

        return Result.success(
            StagedInstallCandidate(
                apkFile = stagedApk,
                source = PreparedApkSource.FULL_APK,
                targetVersionCode = manifest.versionCode,
                abi = abi,
                expectedSha256 = fullApkInfo.sha256,
            ),
        )
    }

    /**
     * Downloads an entry-delta bundle, verifies its bundle SHA-256, reconstructs the
     * target APK by applying per-entry `.hdiff` patches and copying unchanged/new entries,
     * and returns the reconstructed APK file if valid.
     *
     * All failures (network, hash mismatch, missing base entry, HPatch error, rebuilt
     * APK hash mismatch) throw so the caller can fall back to full-APK download.
     */
    private suspend fun applyEntryDeltaBundle(
        baseApk: File,
        bundleInfo: EntryDeltaInfo,
        onProgress: (Float) -> Unit = {},
    ): File {
        val workRoot = File(
            context.cacheDir,
            "update_entry_${bundleInfo.fromVersionCode}_${bundleInfo.toVersionCode}_${bundleInfo.abi}",
        )
        val bundleZip = File(workRoot, bundleInfo.file)
        val baseUnpackDir = File(workRoot, "base")
        val patchUnpackDir = File(workRoot, "patches")
        val outApkDir = File(workRoot, "rebuilt_entries")
        val outApkFile = File(
            workRoot,
            "KizzyEnhanced-${bundleInfo.toVersionCode}-${bundleInfo.abi}-patched.apk",
        )

        cleanupDir(workRoot)
        baseUnpackDir.mkdirs()
        patchUnpackDir.mkdirs()
        outApkDir.mkdirs()

        return try {
            // 1. Download entry-delta bundle with progress reporting (0.0 -> 0.5).
            downloadFileWithProgress(
                url = bundleInfo.url,
                destination = bundleZip,
                expectedSize = bundleInfo.size,
                onProgress = { p -> p?.let { onProgress(it * 0.5f) } },
            )

            // 2. Verify downloaded bundle integrity before unpacking.
            val actualBundleSha = sha256Hex(bundleZip)
            if (!actualBundleSha.equals(bundleInfo.bundleSha256, ignoreCase = true)) {
                throw IOException(
                    "Entry bundle SHA-256 mismatch: expected=${bundleInfo.bundleSha256}, actual=$actualBundleSha",
                )
            }

            // 3. Unpack installed base APK and patch bundle (excluding META-INF signature entries
            //    from the patch bundle only — the base APK's META-INF is preserved so the rebuilt
            //    APK retains its signature structure).
            unzipSafe(zipFile = baseApk, targetDir = baseUnpackDir)
            unzipSafe(zipFile = bundleZip, targetDir = patchUnpackDir, skipPrefix = "META-INF/")
            onProgress(0.65f)

            // 4. Apply each patch / replacement entry from the bundle.
            val patchFiles = patchUnpackDir.walkTopDown().filter { it.isFile }.toList()
            val totalPatchSteps = patchFiles.size.coerceAtLeast(1)

            patchFiles.forEachIndexed { index, patchFile ->
                val relPatchPath = patchFile.toRelativeString(patchUnpackDir).replace('\\', '/')
                if (relPatchPath.endsWith(".hdiff", ignoreCase = true)) {
                    val targetRelPath = relPatchPath.removeSuffix(".hdiff")
                    val oldEntryFile = File(baseUnpackDir, targetRelPath)
                    val outEntryFile = File(outApkDir, targetRelPath)

                    if (!oldEntryFile.isFile) {
                        throw IOException("Missing base entry for hdiff patch: $targetRelPath")
                    }
                    outEntryFile.parentFile?.mkdirs()

                    val patchOk = HPatch(
                        oldEntryFile.absolutePath,
                        patchFile.absolutePath,
                        outEntryFile.absolutePath,
                    )
                    if (!patchOk || !outEntryFile.isFile) {
                        throw IOException("HPatch failed for entry: $targetRelPath")
                    }
                } else {
                    val outEntryFile = File(outApkDir, relPatchPath)
                    outEntryFile.parentFile?.mkdirs()
                    patchFile.copyTo(outEntryFile, overwrite = true)
                }

                val stepProgress = 0.65f + ((index + 1).toFloat() / totalPatchSteps) * 0.25f
                onProgress(stepProgress.coerceAtMost(0.90f))
            }

            // 5. Copy unchanged entries from base not produced in outApkDir.
            baseUnpackDir.walkTopDown().filter { it.isFile }.forEach { baseFile ->
                val relPath = baseFile.toRelativeString(baseUnpackDir).replace('\\', '/')
                val outEntryFile = File(outApkDir, relPath)
                if (!outEntryFile.exists()) {
                    outEntryFile.parentFile?.mkdirs()
                    baseFile.copyTo(outEntryFile, overwrite = true)
                }
            }

            // 6. Zip reconstructed entries into output APK and verify targetApkSha256.
            zipDirectory(sourceDir = outApkDir, zipFile = outApkFile)
            onProgress(0.98f)

            val actualTargetSha = sha256Hex(outApkFile)
            if (!actualTargetSha.equals(bundleInfo.targetApkSha256, ignoreCase = true)) {
                throw IOException(
                    "Rebuilt APK SHA-256 mismatch: expected=${bundleInfo.targetApkSha256}, actual=$actualTargetSha",
                )
            }

            onProgress(1.0f)
            outApkFile
        } catch (e: Exception) {
            cleanupDir(workRoot)
            throw e
        }
    }

    /**
     * Computes lowercase hex SHA-256 for [file] using a streaming buffer.
     */
    private fun sha256Hex(file: File): String {
        require(file.isFile) { "File does not exist for SHA-256: ${file.absolutePath}" }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        BufferedInputStream(FileInputStream(file), DEFAULT_BUFFER_SIZE).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Safely extracts [zipFile] into [targetDir], rejecting path-traversal ("Zip Slip")
     * entries and optionally skipping entries matching [skipPrefix].
     */
    private fun unzipSafe(
        zipFile: File,
        targetDir: File,
        skipPrefix: String? = null,
    ) {
        val canonicalRoot = targetDir.canonicalPath + File.separator
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)

        ZipInputStream(
            BufferedInputStream(FileInputStream(zipFile), DEFAULT_BUFFER_SIZE),
        ).use { zis ->
            while (true) {
                val entry: ZipEntry = zis.nextEntry ?: break
                val normalizedName = entry.name.replace('\\', '/')
                if (skipPrefix != null && normalizedName.startsWith(skipPrefix)) {
                    zis.closeEntry()
                    continue
                }

                val outFile = File(targetDir, normalizedName)
                val canonicalTarget = outFile.canonicalPath
                if (!canonicalTarget.startsWith(canonicalRoot)) {
                    throw SecurityException("Blocked Zip Slip entry: ${entry.name}")
                }

                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile), DEFAULT_BUFFER_SIZE).use { out ->
                        while (true) {
                            val read = zis.read(buffer)
                            if (read < 0) break
                            if (read > 0) out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                }
                zis.closeEntry()
            }
        }
    }

    /**
     * Compresses all files under [sourceDir] into [zipFile] preserving relative entry paths.
     */
    private fun zipDirectory(sourceDir: File, zipFile: File) {
        zipFile.parentFile?.mkdirs()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)

        ZipOutputStream(
            BufferedOutputStream(FileOutputStream(zipFile), DEFAULT_BUFFER_SIZE),
        ).use { zos ->
            sourceDir.walkTopDown().filter { it.isFile }.forEach { file ->
                val entryName = file.toRelativeString(sourceDir).replace('\\', '/')
                val entry = ZipEntry(entryName)
                zos.putNextEntry(entry)
                BufferedInputStream(FileInputStream(file), DEFAULT_BUFFER_SIZE).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read > 0) zos.write(buffer, 0, read)
                    }
                }
                zos.closeEntry()
            }
            zos.finish()
        }
    }

    /**
     * Copies the verified [preparedApk] into a dedicated install directory, verifies the
     * staged file's SHA-256 against [expectedSha256], and prunes all `update_entry_*`
     * cache folders immediately.
     */
    private suspend fun stageApkForInstallAndPrune(
        preparedApk: File,
        targetVersionCode: Int,
        abi: String,
        expectedSha256: String,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!preparedApk.isFile) {
            return@withContext Result.failure(
                IOException("Prepared APK does not exist: ${preparedApk.absolutePath}"),
            )
        }

        val stageDir = File(context.cacheDir, INSTALL_STAGE_DIR_NAME).apply { mkdirs() }
        val stagedApk = File(
            stageDir,
            "KizzyEnhanced-${targetVersionCode}-${abi}-ready.apk",
        )

        runCatching {
            stageDir.listFiles()?.forEach { existing ->
                if (existing.isFile && existing.absolutePath != stagedApk.absolutePath) {
                    existing.delete()
                }
            }

            preparedApk.copyTo(stagedApk, overwrite = true)

            val actualSha = sha256Hex(stagedApk)
            if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                stagedApk.delete()
                throw IOException(
                    "Staged APK SHA-256 mismatch: expected=$expectedSha256, actual=$actualSha",
                )
            }

            cleanupUpdateCaches(mode = UpdateCacheCleanupMode.POST_STAGE)

            stagedApk
        }
    }

    /**
     * Coordinates cleanup across `update_entry_*`, `full_apk_downloads/`, and
     * `install_ready/` directories according to [mode].
     */
    override suspend fun cleanupUpdateCaches(
        mode: UpdateCacheCleanupMode,
        minAgeMs: Long,
    ): UpdateCacheCleanupSummary = withContext(Dispatchers.IO) {
        val effectiveGraceMs = when (mode) {
            // Startup: preserve recently staged APKs (e.g. downloaded before a process
            // restart) so the user doesn't have to re-download after every crash/update.
            // minAgeMs defaults to 0L in the interface, so coerce up to the 5-minute grace.
            UpdateCacheCleanupMode.STARTUP_STALE -> minAgeMs.coerceAtLeast(DEFAULT_STALE_CACHE_GRACE_MS)
            UpdateCacheCleanupMode.POST_STAGE,
            UpdateCacheCleanupMode.POST_INSTALL -> 0L
        }

        val prunedEntries = runCatching {
            pruneStaleEntryCacheDirs(
                keepVersionCode = null,
                minAgeMs = effectiveGraceMs,
            )
        }.getOrElse { error ->
            logger.w(TAG, "Failed pruning update_entry_* caches ($mode): ${error.message}")
            0
        }

        val clearedFullApk = runCatching {
            clearFullApkDownloadsDir(minAgeMs = effectiveGraceMs)
        }.getOrElse { error ->
            logger.w(TAG, "Failed clearing $FULL_APK_CACHE_DIR_NAME ($mode): ${error.message}")
            0
        }

        val clearedInstallReady = if (mode == UpdateCacheCleanupMode.POST_STAGE) {
            0
        } else {
            runCatching {
                clearDirectoryEntries(
                    dir = File(context.cacheDir, INSTALL_STAGE_DIR_NAME),
                    minAgeMs = effectiveGraceMs,
                    label = INSTALL_STAGE_DIR_NAME,
                )
            }.getOrElse { error ->
                logger.w(TAG, "Failed clearing $INSTALL_STAGE_DIR_NAME ($mode): ${error.message}")
                0
            }
        }

        val summary = UpdateCacheCleanupSummary(
            prunedEntryCacheDirs = prunedEntries,
            clearedFullApkItems = clearedFullApk,
            clearedInstallReadyItems = clearedInstallReady,
        )

        if (summary.totalRemoved > 0) {
            logger.d(
                TAG,
                "Cache cleanup [$mode] removed ${summary.totalRemoved} item(s): " +
                    "entryDirs=${summary.prunedEntryCacheDirs}, " +
                    "fullApk=${summary.clearedFullApkItems}, " +
                    "installReady=${summary.clearedInstallReadyItems}",
            )
        }

        summary
    }

    /**
     * Deletes stale `update_entry_*` staging directories under `context.cacheDir`.
     *
     * - On startup: default args prune old folders while leaving any created within the
     *   last 5 minutes intact.
     * - After preparing an APK: `minAgeMs = 0L` clears all temporary folders immediately.
     */
    private suspend fun pruneStaleEntryCacheDirs(
        keepVersionCode: Int? = null,
        minAgeMs: Long = DEFAULT_STALE_CACHE_GRACE_MS,
    ): Int = withContext(Dispatchers.IO) {
        val cacheRoot = context.cacheDir ?: return@withContext 0
        val children = cacheRoot.listFiles() ?: return@withContext 0
        val nowMs = System.currentTimeMillis()
        var deletedCount = 0

        for (dir in children) {
            if (!dir.isDirectory || !dir.name.startsWith(ENTRY_CACHE_PREFIX)) {
                continue
            }

            if (keepVersionCode != null && matchesTargetVersion(dir.name, keepVersionCode)) {
                continue
            }

            val ageMs = (nowMs - dir.lastModified()).coerceAtLeast(0L)
            if (minAgeMs > 0L && ageMs < minAgeMs) {
                continue
            }

            val deleted = runCatching { dir.deleteRecursively() }.getOrDefault(false)
            if (deleted) {
                deletedCount++
            }
        }

        deletedCount
    }

    /**
     * Deletes files and temporary `.part` artifacts inside `cacheDir/full_apk_downloads`.
     *
     * - Pass `minAgeMs = 0L` after `stageApkForInstallAndPrune(...)` succeeds so the duplicate
     *   downloaded APK is removed right away.
     * - Pass a positive grace window (such as 5 minutes) on repository startup so an active
     *   download in another scope is never removed mid-stream.
     */
    private suspend fun clearFullApkDownloadsDir(
        minAgeMs: Long = 0L,
    ): Int = withContext(Dispatchers.IO) {
        val cacheRoot = context.cacheDir ?: return@withContext 0
        val downloadDir = File(cacheRoot, FULL_APK_CACHE_DIR_NAME)
        if (!downloadDir.isDirectory) return@withContext 0

        val nowMs = System.currentTimeMillis()
        var deletedCount = 0

        downloadDir.listFiles()?.forEach { entry ->
            val ageMs = (nowMs - entry.lastModified()).coerceAtLeast(0L)
            if (minAgeMs > 0L && ageMs < minAgeMs) {
                return@forEach
            }
            val removed = runCatching { entry.deleteRecursively() }.getOrDefault(false)
            if (removed) {
                deletedCount++
            } else {
                logger.w(TAG, "Failed to delete full APK cache entry: ${entry.name}")
            }
        }

        if (deletedCount > 0) {
            logger.d(TAG, "Cleared $deletedCount item(s) from $FULL_APK_CACHE_DIR_NAME")
        }
        deletedCount
    }

    /**
     * Deletes entries inside [dir] older than [minAgeMs].
     */
    private fun clearDirectoryEntries(
        dir: File,
        minAgeMs: Long,
        label: String,
    ): Int {
        if (!dir.isDirectory) return 0

        val nowMs = System.currentTimeMillis()
        var removedCount = 0

        dir.listFiles()?.forEach { entry ->
            val ageMs = (nowMs - entry.lastModified()).coerceAtLeast(0L)
            if (minAgeMs > 0L && ageMs < minAgeMs) {
                return@forEach
            }
            val deleted = runCatching { entry.deleteRecursively() }.getOrDefault(false)
            if (deleted) {
                removedCount++
            } else {
                logger.w(TAG, "Could not delete $label entry: ${entry.name}")
            }
        }

        return removedCount
    }

    /**
     * Returns `true` when [dirName] (format `update_entry_<from>_<to>_<abi>`) has
     * `toVersionCode == targetVersionCode`.
     */
    private fun matchesTargetVersion(dirName: String, targetVersionCode: Int): Boolean {
        val parts = dirName.removePrefix(ENTRY_CACHE_PREFIX).split('_')
        val toVersionCode = parts.getOrNull(1)?.toIntOrNull()
        return toVersionCode == targetVersionCode
    }

    private fun cleanupDir(dir: File) {
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    /**
     * Downloads [url] to [destination] with progress reporting, verifying size when
     * [expectedSize] > 0.
     */
    private suspend fun downloadFileWithProgress(
        url: String,
        destination: File,
        expectedSize: Long,
        onProgress: ((Float?) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        destination.parentFile?.mkdirs()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", "Kizzy-Enhanced-Updater")
            setRequestProperty("Cache-Control", "no-cache")
        }

        try {
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw IOException("HTTP $responseCode while downloading $url")
            }

            val totalBytes = connection.contentLengthLong.takeIf { it > 0L }
                ?: expectedSize.takeIf { it > 0L }
                ?: -1L

            var downloadedBytes = 0L
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)

            connection.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read

                        when {
                            totalBytes > 0L ->
                                onProgress?.invoke((downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            else -> onProgress?.invoke(null)
                        }
                    }
                    output.flush()
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Downloads [apkInfo] to a temp file in stagingDir and verifies its SHA-256.
     */
    private suspend fun downloadFullApkVerified(
        apkInfo: ApkAssetInfo,
        onProgress: (Float) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val tempApkFile = File(stagingDir, "${apkInfo.file}.download.tmp")
        return@withContext try {
            downloader.download(
                url = apkInfo.url,
                destination = tempApkFile,
                expectedSize = apkInfo.size,
                onProgress = { p -> p?.let { onProgress(it) } },
            )
            if (!verifier.verifySha256(tempApkFile, apkInfo.sha256)) {
                tempApkFile.delete()
                return@withContext Result.failure(
                    IOException("Downloaded APK SHA-256 checksum mismatch"),
                )
            }
            Result.success(tempApkFile)
        } catch (e: CancellationException) {
            tempApkFile.delete()
            throw e
        } catch (e: Exception) {
            tempApkFile.delete()
            Result.failure(e)
        }
    }

    /**
     * HPatch native binding entry point. Applies [patchFile] to [oldFile], writing
     * the reconstructed entry to [outFile]. Returns `true` on success.
     *
     * Replace this call with your project's exact HPatch JNI wrapper signature.
     */
    private fun HPatch(
        oldFile: String,
        patchFile: String,
        outFile: String,
    ): Boolean {
        // Attempt to resolve an hpatchz binary extracted from assets (same approach as DeltaPatcher).
        val binDir = File(context.codeCacheDir, "hpatchz").apply { mkdirs() }
        val extracted = File(binDir, "hpatchz")
        val binary = if (extracted.exists() && extracted.canExecute()) {
            extracted
        } else {
            val abis = android.os.Build.SUPPORTED_ABIS.orEmpty().toList()
            var resolved: File? = null
            for (abi in abis) {
                val assetPath = "hpatchz/$abi/hpatchz"
                val ok = runCatching {
                    context.assets.open(assetPath).use { input ->
                        FileOutputStream(extracted).use { output ->
                            input.copyTo(output)
                        }
                    }
                    extracted.setExecutable(true, false)
                }.getOrDefault(false)
                if (ok && extracted.canExecute()) {
                    resolved = extracted
                    break
                }
            }
            resolved ?: throw IOException("hpatchz binary not found for device ABI: ${android.os.Build.SUPPORTED_ABIS.joinToString()}")
        }

        val process = ProcessBuilder(
            binary.absolutePath, oldFile, patchFile, outFile,
        )
            .redirectErrorStream(true)
            .start()

        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            throw IOException("hpatchz failed (exitCode=$exitCode): ${output.trim()}")
        }
        return true
    }
}