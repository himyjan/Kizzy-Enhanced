/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ApkInstallLauncher.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  * ******************************************************************
 *
 */

package com.my.kizzy.feature_home

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import java.io.File

/**
 * Result of attempting to launch the Android installer for a verified APK file.
 */
sealed interface InstallLaunchResult {

    /** System installer intent was started successfully. */
    data object Launched : InstallLaunchResult

    /**
     * Android 8.0+ (API 26+) requires the user to enable "Install unknown apps" for this app
     * before an APK can be installed. The settings screen was opened; retry once granted.
     */
    data object PermissionSettingsOpened : InstallLaunchResult

    /** Failed to build a `FileProvider` URI or start the installer intent. */
    data class Failed(val reason: String) : InstallLaunchResult
}

/**
 * Launches Android's package installer for a verified local APK using a
 * [FileProvider] URI.
 */
class ApkInstallLauncher @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val authority: String
        get() = "${context.packageName}.fileprovider"

    /**
     * Checks unknown-source permission on API 26+ and launches the installer for [apkFile].
     *
     * @param apkFile    Verified APK file ready to install.
     * @param hostActivity Optional host [Activity]; if `null`, `FLAG_ACTIVITY_NEW_TASK` is added.
     */
    fun launchInstall(apkFile: File, hostActivity: Activity? = null): InstallLaunchResult {
        if (!apkFile.exists() || !apkFile.canRead() || apkFile.length() <= 0L) {
            return InstallLaunchResult.Failed("APK file is missing or unreadable: ${apkFile.name}")
        }

        // On Android 8.0+ (API 26+), verify REQUEST_INSTALL_PACKAGES is granted by the user.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            return try {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).apply {
                    if (hostActivity == null) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                (hostActivity ?: context).startActivity(settingsIntent)
                InstallLaunchResult.PermissionSettingsOpened
            } catch (e: Exception) {
                InstallLaunchResult.Failed(
                    e.message?.takeIf { it.isNotBlank() }
                        ?: "Unable to open Unknown App Sources settings",
                )
            }
        }

        return try {
            val apkUri: Uri = FileProvider.getUriForFile(context, authority, apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (hostActivity == null) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            (hostActivity ?: context).startActivity(installIntent)
            InstallLaunchResult.Launched
        } catch (e: IllegalArgumentException) {
            // Usually indicates file_paths.xml does not cover apkFile's directory or authority mismatch.
            InstallLaunchResult.Failed("FileProvider path error: ${e.message ?: "invalid path"}")
        } catch (_: ActivityNotFoundException) {
            InstallLaunchResult.Failed("No Android package installer available on this device")
        } catch (e: Exception) {
            InstallLaunchResult.Failed(
                e.message?.takeIf { it.isNotBlank() }
                    ?: "Failed to launch APK installer",
            )
        }
    }

    companion object {
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    }
}