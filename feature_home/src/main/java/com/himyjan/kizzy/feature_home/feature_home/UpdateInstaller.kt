package com.himyjan.kizzy.feature_home

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlin.Result
import java.io.File

private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

/**
 * Outcome of building an installer launch plan — either open unknown-app sources settings
 * or proceed directly to APK installation.
 */
sealed class InstallerLaunchPlan {
    data class OpenUnknownSourcesSettings(val intent: Intent) : InstallerLaunchPlan()
    data class InstallApk(val intent: Intent) : InstallerLaunchPlan()
}

/**
 * Builds an installer launch plan for [stagedApk] without starting any activity.
 * Callers can launch the returned intent via `ActivityResultLauncher` or `startActivity`.
 *
 * On Android 8.0+ (API 26+), if the app lacks "Install unknown apps" permission, returns
 * [InstallerLaunchPlan.OpenUnknownSourcesSettings] instead.
 */
fun buildInstallerLaunchPlan(
    context: Context,
    stagedApk: File,
): Result<InstallerLaunchPlan> = runCatching {
    require(stagedApk.isFile) { "Staged APK missing: ${stagedApk.absolutePath}" }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        !context.packageManager.canRequestPackageInstalls()
    ) {
        val settingsIntent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        )
        return@runCatching InstallerLaunchPlan.OpenUnknownSourcesSettings(settingsIntent)
    }

    val authority = "${context.packageName}.fileprovider"
    val apkUri: Uri = FileProvider.getUriForFile(context, authority, stagedApk)

    val installIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(apkUri, APK_MIME_TYPE)
        // Android 18 (API 38): explicitly grant read URI permission so the package
        // installer can open the content:// APK URI.
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    InstallerLaunchPlan.InstallApk(installIntent)
}
