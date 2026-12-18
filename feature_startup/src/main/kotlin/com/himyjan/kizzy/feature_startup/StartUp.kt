/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * StartUp.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_startup

import com.himyjan.kizzy.ui.theme.screenTopAppBarColors

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.SecretBytes
import com.himyjan.kizzy.preference.getLanguageDesc
import com.himyjan.kizzy.preference.languages
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.Subtitle
import java.net.HttpURLConnection
import java.net.URL
import kotlin.text.Charsets.UTF_8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_SETUP_CONTENT_WIDTH_DP = 680
private const val BOTTOM_BAR_HEIGHT_DP = 70
private const val DISCORD_API_TIMEOUT_MS = 10_000

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StartUp(
    usageAccessStatus: MutableState<Boolean>,
    mediaControlStatus: MutableState<Boolean>,
    batteryOptimizationStatus: MutableState<Boolean>,
    enableDirectApkInstall: Boolean = false,
    enableUsageAccess: Boolean = false,
    navigateToLanguages: () -> Unit = {},
    navigateToLogin: () -> Unit = {},
    navigateToHome: () -> Unit = {},
) {
    val prefsState by Prefs.prefsState.collectAsState()

    // Wait until DataStore finishes initial load so empty state isn't treated as unauthenticated.
    var prefsReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        Prefs.awaitInitialized()
        prefsReady = true
    }

    val context = LocalContext.current
    var backgroundDataStatus by remember {
        mutableStateOf(getBackgroundDataStatus(context))
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                backgroundDataStatus = getBackgroundDataStatus(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var notificationPostingPerm by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            },
        )
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { isGranted -> notificationPostingPerm = isGranted },
    )

    val activeToken = (prefsState[Prefs.GATEWAY_USER_TOKEN] as? String)?.takeIf { it.isNotBlank() }
        ?: (prefsState[Prefs.TOKEN] as? String)?.takeIf { it.isNotBlank() }
        ?: (prefsState[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] as? String)?.takeIf { it.isNotBlank() }

    LaunchedEffect(activeToken) {
        val existingUserId = prefsState[Prefs.USER_ID] as? String
        if (activeToken != null && existingUserId.isNullOrEmpty()) {
            val secret = SecretBytes.from(activeToken.toByteArray(UTF_8))
            try {
                fetchDiscordUserId(secret)?.let { fetchedUserId ->
                    Prefs[Prefs.USER_ID] = fetchedUserId
                }
            } finally {
                secret.close()
            }
        }
    }

    val allMandatoryComplete = prefsReady &&
            batteryOptimizationStatus.value &&
            notificationPostingPerm &&
            backgroundDataStatus == BackgroundDataStatus.ALLOWED &&
            (!enableUsageAccess || usageAccessStatus.value) &&
            mediaControlStatus.value

    Scaffold(
        topBar = {
            TopAppBar(
                colors = screenTopAppBarColors(),
                title = {
                    Text(
                        text = stringResource(id = R.string.app_name),
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.W600),
                        color = MaterialTheme.colorScheme.primary,
                    )
                },
            )
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentAlignment = Alignment.TopCenter,
        ) {
            // Cap content width on foldables/tablets so body text stays comfortable to scan.
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = MAX_SETUP_CONTENT_WIDTH_DP.dp),
                contentPadding = PaddingValues(
                    start = 12.dp,
                    top = 0.dp,
                    end = 12.dp,
                    bottom = (BOTTOM_BAR_HEIGHT_DP + 16).dp,
                ),
                verticalArrangement = Arrangement.spacedBy(17.dp),
            ) {
                item {
                    Text(
                        text = stringResource(id = R.string.setup),
                        style = MaterialTheme.typography.displayMedium,
                    )
                }
                item {
                    Spacer(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.4f)),
                    )
                }
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_warning),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = stringResource(id = R.string.user_data_policy),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                item {
                    Text(
                        text = stringResource(id = R.string.setup_desc),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                item {
                    DiscordSetupCard()
                }
                item {
                    Subtitle(
                        text = stringResource(R.string.mandatory),
                        modifier = Modifier,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                if (enableUsageAccess) {
                    item {
                        SetupCard(
                            title = stringResource(id = R.string.usage_access),
                            description = stringResource(id = R.string.usage_access_desc),
                            status = usageAccessStatus.value,
                        ) {
                            val appInfoIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            try {
                                context.startActivity(appInfoIntent)
                            } catch (_: ActivityNotFoundException) {
                                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                            }
                        }
                    }
                    item {
                        SetupCard(
                            title = stringResource(id = R.string.allow_usage_access),
                            description = stringResource(id = R.string.allow_usage_access_desc),
                            status = usageAccessStatus.value,
                        ) {
                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        }
                    }
                }

                item {
                    SetupCard(
                        title = stringResource(id = R.string.notification_access),
                        description = stringResource(id = R.string.request_for_notification_access),
                        status = mediaControlStatus.value,
                    ) {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }
                }

                item {
                    SetupCard(
                        title = stringResource(id = R.string.battery_optimization),
                        description = stringResource(id = R.string.battery_optimization_desc),
                        status = batteryOptimizationStatus.value,
                    ) {
                        openBatteryGuidanceSettings(context = context)
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    item {
                        val statusLabel = stringResource(
                            if (backgroundDataStatus == BackgroundDataStatus.ALLOWED) {
                                R.string.background_data_usage_allowed
                            } else {
                                R.string.background_data_usage_restricted
                            },
                        )
                        SetupCard(
                            title = stringResource(id = R.string.background_data_usage),
                            description = "${stringResource(id = R.string.background_data_usage_desc)}  •  $statusLabel",
                            status = backgroundDataStatus == BackgroundDataStatus.ALLOWED,
                        ) {
                            when (launchBackgroundDataSettingsSafely(context)) {
                                SettingsLaunchResult.OpenedAppDataUsage -> Unit
                                SettingsLaunchResult.OpenedAppDetailsFallback ->
                                    showBackgroundDataFallbackHint(context)
                                SettingsLaunchResult.Failed ->
                                    showBackgroundDataLaunchError(context)
                            }
                            backgroundDataStatus = getBackgroundDataStatus(context)
                        }
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    item {
                        SetupCard(
                            title = stringResource(id = R.string.post_notification),
                            description = stringResource(id = R.string.request_for_post_notification),
                            status = notificationPostingPerm,
                        ) {
                            notificationPermissionLauncher.launch(POST_NOTIFICATIONS)
                        }
                    }
                }

                item {
                    Subtitle(
                        text = stringResource(R.string.optional),
                        modifier = Modifier,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                item {
                    val accountDescription = if (activeToken != null) {
                        (prefsState[Prefs.USER_ID] as? String)
                            ?: extractUserIdFromToken(activeToken)
                            ?: stringResource(id = R.string.logged_in)
                    } else {
                        stringResource(id = R.string.login_with_discord_oauth2)
                    }
                    SetupCard(
                        title = stringResource(id = R.string.account),
                        description = accountDescription,
                        onClick = navigateToLogin,
                    )
                }

                item {
                    val languageSummary = buildList {
                        for (index in 0 until languages.size()) {
                            add(getLanguageDesc(languages.keyAt(index)))
                        }
                    }.joinToString(", ")

                    SetupCard(
                        title = stringResource(id = R.string.language),
                        description = languageSummary,
                        onClick = navigateToLanguages,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(BOTTOM_BAR_HEIGHT_DP.dp)
                    .align(Alignment.BottomCenter)
                    .background(MaterialTheme.colorScheme.background)
                    .padding(end = 15.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AnimatedVisibility(visible = allMandatoryComplete) {
                    TextButton(onClick = navigateToHome) {
                        Text(
                            text = stringResource(R.string.start_app_now),
                            maxLines = 1,
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Opens battery optimization settings safely across Android versions and OEM skins.
 */
private fun openBatteryGuidanceSettings(context: Context): Boolean {
    val isIgnoring = isIgnoringBatteryOptimizations(context)

    if (BuildConfig.ALLOW_ONE_CLICK_BATTERY_EXEMPTION && !isIgnoring) {
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(directIntent) }.isSuccess) {
            return true
        }
    }

    val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    if (runCatching { context.startActivity(appDetailsIntent) }.isSuccess) {
        return true
    }

    val batteryListIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { context.startActivity(batteryListIntent) }.isSuccess
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    return (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
        ?.isIgnoringBatteryOptimizations(context.packageName) ?: false
}

private fun extractUserIdFromToken(token: String?): String? {
    val firstPart = token?.split(".")?.firstOrNull() ?: return null
    return firstPart.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
}

private suspend fun fetchDiscordUserId(
    tokenSecret: SecretBytes,
): String? = withContext(Dispatchers.IO) {
    tokenSecret.use { bytes ->
        val headerValue = String(bytes, UTF_8)
        try {
            val connection = (URL("https://discord.com/api/v10/users/@me").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $headerValue")
                connectTimeout = DISCORD_API_TIMEOUT_MS
                readTimeout = DISCORD_API_TIMEOUT_MS
            }
            try {
                if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    Regex("\"id\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.getOrNull(1)
                } else {
                    null
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }
}

@Composable
fun DiscordSetupCard() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        with(MaterialTheme) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_info),
                    contentDescription = null,
                    tint = colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(id = R.string.discord_setup_title),
                    style = typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = colorScheme.onSecondaryContainer,
                )
            }
            Text(
                text = stringResource(id = R.string.discord_setup_desc),
                style = typography.bodyMedium,
                color = colorScheme.onSecondaryContainer,
            )
            DiscordSetupStep(
                number = "1",
                title = stringResource(id = R.string.discord_step1_title),
                content = stringResource(id = R.string.discord_step1_content),
            )
            DiscordSetupStep(
                number = "2",
                title = stringResource(id = R.string.discord_step2_title),
                content = stringResource(id = R.string.discord_step2_content),
            )
            DiscordSetupStep(
                number = "3",
                title = stringResource(id = R.string.discord_step3_title),
                content = stringResource(id = R.string.discord_step3_content),
            )
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_lightbulb),
                    contentDescription = null,
                    tint = colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(id = R.string.discord_tip_title),
                        style = typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = stringResource(id = R.string.discord_tip_content),
                        style = typography.bodySmall,
                        color = colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                        maxLines = 4,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscordSetupStep(
    number: String,
    title: String,
    content: String,
) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = number,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = content,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.9f),
                maxLines = 4,
            )
        }
    }
}
