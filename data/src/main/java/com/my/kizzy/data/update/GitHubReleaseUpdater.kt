/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * GitHubReleaseUpdater.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.data.update

import android.content.Context
import android.os.Build
import com.my.kizzy.domain.model.release.Release
import com.my.kizzy.domain.model.release.ReleaseApkAsset
import com.my.kizzy.domain.model.release.ReleaseDeltaAsset
import com.my.kizzy.domain.model.release.UpdatePreparationResult
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Prepares an Android update from a domain [Release]:
 * 1. Compares `release.versionCode` (`YYYYMMDDNN`) against [currentVersionCode].
 * 2. Attempts a matching per-ABI `.hdiff` delta patch with SHA-256 verification on both the
 *    downloaded patch (`patchSha256`) and the reconstructed APK (`targetApkSha256`).
 * 3. Automatically falls back to downloading and SHA-256-verifying the full ABI/universal APK
 *    if no delta applies or if delta download/patching/verification fails.
 */
class GitHubReleaseUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hdiffPatcher: HdiffPatcher,
) {
    private val stagingDir: File
        get() = File(context.cacheDir, "ota_updates").apply { mkdirs() }

    /**
     * Prepares the update APK for [release] relative to [currentVersionCode].
     *
     * @param release Latest parsed release manifest.
     * @param currentVersionCode Installed app `versionCode` (`YYYYMMDDNN` integer).
     * @param onProgress Optional progress callback (`0f..1f` when byte size is known, or `null` for indeterminate).
     */
    suspend fun prepareUpdate(
        release: Release,
        currentVersionCode: Int,
        onProgress: ((Float?) -> Unit)? = null,
    ): UpdatePreparationResult = withContext(Dispatchers.IO) {
        if (release.versionCode <= currentVersionCode) {
            return@withContext UpdatePreparationResult.UpToDate(
                latestVersionCode = release.versionCode,
                latestVersionName = release.versionName,
            )
        }

        val deviceAbis = Build.SUPPORTED_ABIS.orEmpty().toList()
        val selectedAbi = resolveMatchingAbi(release, deviceAbis)
        val fullApkAsset = release.findApkForAbis(deviceAbis)
            ?: throw IOException("No compatible APK asset found in release ${release.versionName}")

        val targetApkFile = File(
            stagingDir,
            "KizzyEnhanced-${release.versionCode}-${selectedAbi}.apk",
        )

        // Reuse an already verified target APK if present on disk.
        if (targetApkFile.exists() && verifySha256(targetApkFile, fullApkAsset.sha256)) {
            onProgress?.invoke(1f)
            return@withContext UpdatePreparationResult.ReadyToInstall(
                apkFile = targetApkFile,
                versionCode = release.versionCode,
                versionName = release.versionName,
                appliedDelta = false,
            )
        }

        val deltaAsset = release.findDelta(currentVersionCode = currentVersionCode, abi = selectedAbi)
        if (deltaAsset != null) {
            val deltaSuccess = tryApplyDelta(
                delta = deltaAsset,
                targetApkFile = targetApkFile,
                onProgress = onProgress,
            )
            if (deltaSuccess) {
                onProgress?.invoke(1f)
                return@withContext UpdatePreparationResult.ReadyToInstall(
                    apkFile = targetApkFile,
                    versionCode = release.versionCode,
                    versionName = release.versionName,
                    appliedDelta = true,
                )
            }
        }

        // Full-APK fallback when no delta matches or delta patching/verification fails.
        downloadAndVerifyFullApk(
            asset = fullApkAsset,
            destinationFile = targetApkFile,
            onProgress = onProgress,
        )
        onProgress?.invoke(1f)

        UpdatePreparationResult.ReadyToInstall(
            apkFile = targetApkFile,
            versionCode = release.versionCode,
            versionName = release.versionName,
            appliedDelta = false,
        )
    }

    private fun resolveMatchingAbi(release: Release, deviceAbis: List<String>): String {
        for (abi in deviceAbis) {
            if (release.apks.containsKey(abi)) {
                return abi
            }
        }
        return if (release.apks.containsKey("universal")) {
            "universal"
        } else {
            deviceAbis.firstOrNull() ?: "universal"
        }
    }

    private suspend fun tryApplyDelta(
        delta: ReleaseDeltaAsset,
        targetApkFile: File,
        onProgress: ((Float?) -> Unit)?,
    ): Boolean {
        val patchFile = File(stagingDir, delta.file)
        val tempPatchedFile = File(stagingDir, "${targetApkFile.name}.patched.tmp")

        return try {
            // 1. Download delta patch (.hdiff) and verify its SHA-256.
            downloadFile(
                url = delta.url,
                destination = patchFile,
                expectedSize = delta.size,
                onProgress = onProgress,
            )
            if (!verifySha256(patchFile, delta.patchSha256)) {
                patchFile.delete()
                return false
            }

            // 2. Patch against the currently installed APK and verify the resulting APK SHA-256.
            val installedApk = File(context.applicationInfo.sourceDir)
            hdiffPatcher.applyPatch(
                oldApkFile = installedApk,
                patchFile = patchFile,
                outputApkFile = tempPatchedFile,
            )

            if (!verifySha256(tempPatchedFile, delta.targetApkSha256)) {
                tempPatchedFile.delete()
                return false
            }

            if (targetApkFile.exists()) {
                targetApkFile.delete()
            }
            if (!tempPatchedFile.renameTo(targetApkFile)) {
                tempPatchedFile.copyTo(targetApkFile, overwrite = true)
                tempPatchedFile.delete()
            }

            // Clean up intermediate patch file once target APK is verified.
            patchFile.delete()
            true
        } catch (e: CancellationException) {
            tempPatchedFile.delete()
            throw e
        } catch (_: Exception) {
            tempPatchedFile.delete()
            patchFile.delete()
            false
        }
    }

    private suspend fun downloadAndVerifyFullApk(
        asset: ReleaseApkAsset,
        destinationFile: File,
        onProgress: ((Float?) -> Unit)?,
    ) {
        val tempApkFile = File(stagingDir, "${destinationFile.name}.download.tmp")
        try {
            downloadFile(
                url = asset.url,
                destination = tempApkFile,
                expectedSize = asset.size,
                onProgress = onProgress,
            )
            if (!verifySha256(tempApkFile, asset.sha256)) {
                tempApkFile.delete()
                throw IOException("SHA-256 mismatch for downloaded APK ${asset.file}")
            }
            if (destinationFile.exists()) {
                destinationFile.delete()
            }
            if (!tempApkFile.renameTo(destinationFile)) {
                tempApkFile.copyTo(destinationFile, overwrite = true)
                tempApkFile.delete()
            }
        } catch (e: CancellationException) {
            tempApkFile.delete()
            throw e
        } catch (e: Exception) {
            tempApkFile.delete()
            throw e
        }
    }

    private suspend fun downloadFile(
        url: String,
        destination: File,
        expectedSize: Long,
        onProgress: ((Float?) -> Unit)?,
    ) {
        destination.parentFile?.mkdirs()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "Kizzy-Enhanced-Updater")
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
            val buffer = ByteArray(8192)

            connection.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read

                        if (totalBytes > 0L) {
                            onProgress?.invoke((downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                        } else {
                            onProgress?.invoke(null)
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
     * Streams [file] through SHA-256 and compares the lowercase hex digest with [expectedHexSha256].
     */
    internal fun verifySha256(file: File, expectedHexSha256: String): Boolean {
        if (!file.exists() || !file.canRead() || expectedHexSha256.isBlank()) {
            return false
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)

        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }

        val actualHex = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        return actualHex.equals(expectedHexSha256.trim(), ignoreCase = true)
    }
}