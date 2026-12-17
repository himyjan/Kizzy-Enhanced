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

package com.himyjan.kizzy.feature_home

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.himyjan.kizzy.resources.R
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import java.io.File

/**
 * Outcome of attempting to start Android's package installer for a staged APK.
 */
sealed interface InstallLaunchResult {

    /** The package installer intent was dispatched successfully. */
    data object Launched : InstallLaunchResult

    /**
     * On Android 8.0+ (API 26+), the app lacked permission to install unknown apps.
     * The system settings screen was opened so the user can grant access and retry.
     */
    data object PermissionSettingsOpened : InstallLaunchResult

    /** The APK could not be validated, mapped via [FileProvider], or launched. */
    data class Failed(val reason: String) : InstallLaunchResult
}

/**
 * Launches Android's package installer for a verified local APK using a [FileProvider] URI.
 */
class ApkInstallLauncher @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val authority: String
        get() = "${context.packageName}.fileprovider"

    /**
     * Validates [apkFile], ensures unknown-source install permission on API 26+, and launches
     * the system package installer.
     *
     * @param apkFile Staged and verified APK file to install.
     * @param hostActivity Optional active [Activity]; falls back to application context with
     * `FLAG_ACTIVITY_NEW_TASK` when `null`, finishing, or destroyed.
     */
    fun launchInstall(apkFile: File, hostActivity: Activity? = null): InstallLaunchResult {
        if (!apkFile.exists() || !apkFile.isFile || !apkFile.canRead() || apkFile.length() <= 0L) {
            return InstallLaunchResult.Failed(context.getString(R.string.apk_missing_or_unreadable, apkFile.name))
        }

        // Prefer a live host Activity when available; otherwise use app context with NEW_TASK.
        val validActivity = hostActivity?.takeIf { !it.isFinishing && !it.isDestroyed }
        val launchContext: Context = validActivity ?: context
        val needsNewTaskFlag = validActivity == null

        // Android 8.0+ (API 26+) requires explicit "Install unknown apps" permission per app.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            return openUnknownAppSourcesSettings(
                targetContext = launchContext,
                needsNewTaskFlag = needsNewTaskFlag,
            )
        }

        return try {
            // Expose the cached APK through FileProvider rather than a raw file:// URI.
            val apkUri: Uri = FileProvider.getUriForFile(context, authority, apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, APK_MIME_TYPE)
                // Android 18 (API 38): explicitly grant read URI permission so the package
                // installer can open the content:// APK URI. Implicit grants are no longer added
                // automatically for file-view intents.
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (needsNewTaskFlag) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            launchContext.startActivity(installIntent)
            InstallLaunchResult.Launched
        } catch (e: IllegalArgumentException) {
            // Usually caused by file_paths.xml not covering apkFile's directory or authority mismatch.
            InstallLaunchResult.Failed(context.getString(R.string.apk_fileprovider_error, e.message ?: "invalid path"))
        } catch (_: ActivityNotFoundException) {
            InstallLaunchResult.Failed(context.getString(R.string.apk_no_installer))
        } catch (e: SecurityException) {
            InstallLaunchResult.Failed(
                e.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.apk_permission_denied),
            )
        } catch (e: Exception) {
            InstallLaunchResult.Failed(
                e.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.apk_installer_launch_failed),
            )
        }
    }

    /**
     * Opens the system "Install unknown apps" settings page for this package.
     */
    private fun openUnknownAppSourcesSettings(
        targetContext: Context,
        needsNewTaskFlag: Boolean,
    ): InstallLaunchResult {
        return try {
            val packageUri = Uri.fromParts("package", context.packageName, null)
            val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri).apply {
                if (needsNewTaskFlag) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            targetContext.startActivity(settingsIntent)
            InstallLaunchResult.PermissionSettingsOpened
        } catch (e: Exception) {
            InstallLaunchResult.Failed(
                e.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.apk_unknown_sources_error),
            )
        }
    }

    companion object {
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    }
}