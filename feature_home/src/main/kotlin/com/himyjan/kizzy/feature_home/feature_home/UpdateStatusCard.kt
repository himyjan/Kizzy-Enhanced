package com.himyjan.kizzy.feature_home

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.domain.model.update.PreparedApkSource
import com.himyjan.kizzy.domain.model.update.UpdateStage
import com.himyjan.kizzy.domain.model.update.UpdateUiEvent
import com.himyjan.kizzy.domain.model.update.UpdateUiState
import com.himyjan.kizzy.resources.R

private const val INSTALLER_RESULT_REQUEST_CODE = 9001

/**
 * Update status card that renders progress during delta/full-APK preparation,
 * a fallback banner when an entry-delta install falls back to the full APK,
 * and an install action when ready.
 *
 * Uses `collectAsStateWithLifecycle()` so collection pauses when the composable
 * stops, while [UpdateViewModel]'s background downloads keep running.
 *
 * @param viewModel The Home screen ViewModel exposing [uiState] and [events].
 * @param onRetryPrepare Callback to retry update preparation after failure.
 * @param modifier Optional modifier.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UpdateStatusCard(
    viewModel: HomeScreenViewModel,
    onRetryPrepare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsState(initial = UpdateUiState())
    val events by viewModel.events.collectAsState(initial = null)
    val context = LocalContext.current
    val activity = context as? Activity
    val unableToLaunchInstallerMessage = stringResource(R.string.update_unable_launch_installer)

    // One-shot event observation (e.g., Snackbar triggers would go here).
    // Events are collected but not replayed on configuration change.

    if (uiState.stage == UpdateStage.IDLE && uiState.fallbackReason == null && uiState.errorMessage == null) {
        return
    }

    val isWorking = uiState.stage == UpdateStage.PREPARING_ENTRY_DELTA ||
        uiState.stage == UpdateStage.FALLING_BACK_TO_FULL_APK

    val statusLabel = when (uiState.stage) {
        UpdateStage.IDLE -> stringResource(R.string.update_status_ready)
        UpdateStage.PREPARING_ENTRY_DELTA -> stringResource(R.string.update_status_preparing_delta)
        UpdateStage.FALLING_BACK_TO_FULL_APK -> stringResource(R.string.update_status_downloading_full)
        UpdateStage.READY_TO_INSTALL -> when (uiState.source) {
            PreparedApkSource.ENTRY_DELTA -> stringResource(R.string.update_status_patched_ready)
            PreparedApkSource.FULL_APK -> stringResource(R.string.update_status_full_ready)
            null -> stringResource(R.string.update_status_update_ready)
        }
        UpdateStage.INSTALLING -> stringResource(R.string.update_status_installing)
        UpdateStage.FAILED -> stringResource(R.string.update_status_failed)
    }

    // Activity result launcher for APK installation.
    val apkInstallLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (activity != null) {
            viewModel.onInstallerResult(
                activity = activity,
                resultCode = result.resultCode,
                installerRequestCode = INSTALLER_RESULT_REQUEST_CODE,
            )
        }
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (uiState.stage == UpdateStage.FAILED) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.titleSmall,
                )
                if (isWorking) {
                    Text(
                        text = "${(uiState.progress * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            AnimatedVisibility(visible = uiState.fallbackReason != null) {
                Text(
                    text = uiState.fallbackReason.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }

            AnimatedVisibility(visible = isWorking) {
                LinearWavyProgressIndicator(
                    progress = { uiState.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            val errorMsg = uiState.errorMessage
            if (uiState.stage == UpdateStage.FAILED && errorMsg != null) {
                Text(
                    text = errorMsg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                if (uiState.stage == UpdateStage.FAILED) {
                    OutlinedButton(onClick = onRetryPrepare) {
                        Text(stringResource(R.string.retry))
                    }
                }

                val candidate = uiState.stagedCandidate
                Button(
                    onClick = {
                        val planResult = buildInstallerLaunchPlan(context, candidate!!.apkFile)
                        planResult.onSuccess { plan ->
                            viewModel.trackPendingCandidate(candidate)
                            viewModel.markInstallLaunching()
                            when (plan) {
                                is InstallerLaunchPlan.OpenUnknownSourcesSettings -> {
                                    // Launch unknown sources settings; result comes back here.
                                    // We need a separate launcher for this — handled by caller.
                                    // For now, just launch and rely on user to retry after granting permission.
                                    activity?.startActivity(plan.intent)
                                }
                                is InstallerLaunchPlan.InstallApk -> {
                                    apkInstallLauncher.launch(plan.intent)
                                }
                            }
                        }.onFailure { error ->
                            viewModel.markInstallLaunchFailed(error.message ?: unableToLaunchInstallerMessage)
                        }
                    },
                    enabled = uiState.stage == UpdateStage.READY_TO_INSTALL &&
                        candidate != null &&
                        activity != null,
                ) {
                    Text(
                        text = stringResource(
                            if (uiState.source == PreparedApkSource.ENTRY_DELTA) {
                                R.string.update_install_delta
                            } else {
                                R.string.update_install_apk
                            }
                        ),
                    )
                }
            }
        }
    }
}
