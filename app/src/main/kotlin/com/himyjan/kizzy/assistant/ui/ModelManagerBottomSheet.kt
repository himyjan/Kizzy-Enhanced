/*
 *
 * ******************************************************************
 * *  *  * ModelManagerBottomSheet.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.TextButton
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import com.himyjan.kizzy.ui.frosted.components.FrostedModalBottomSheet
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.assistant.model.GemmaModelSpec
import com.himyjan.kizzy.assistant.model.ModelInstallStatus
import com.himyjan.kizzy.assistant.model.ModelItemUiState
import com.himyjan.kizzy.assistant.model.ModelManagerUiState
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.himyjan.kizzy.assistant.storage.ModelStoragePaths
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ModelManagerBottomSheet(
    state: ModelManagerUiState,
    onDismiss: () -> Unit,
    onInstallOrResume: (GemmaModelSpec) -> Unit,
    onPause: () -> Unit,
    onUpdate: (GemmaModelSpec) -> Unit,
    onSelectActive: (GemmaModelSpec) -> Unit,
    onRequestUninstall: (GemmaModelSpec) -> Unit,
    onConfirmUninstall: (GemmaModelSpec) -> Unit,
    onCancelUninstall: () -> Unit,
    onPickModelFile: () -> Unit = {},
    onPickCustomFolder: () -> Unit = {},
    onSelectSdCard: () -> Unit = {},
    onShareModel: (GemmaModelSpec) -> Unit = {},
    onExportModel: (GemmaModelSpec) -> Unit = {},
    onCancelFolderPrompt: () -> Unit = {},
    onUseInternalFolder: () -> Unit = {},
) {
    if (!state.isSheetOpen) return

    @Suppress("DEPRECATION")
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    FrostedModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
            // Header row: title + free storage indicator
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Local AI Model Manager",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Free: ${formatGb(state.availableStorageBytes)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Eligibility banner
            if (!state.isEligible) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "\u26A0 ${state.eligibilitySummary}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }

            state.bannerMessage?.let { msg ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Spacer(Modifier.height(12.dp))

            // Model list
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            ) {
                items(state.models, key = { it.spec.id }) { item ->
                    val sheetContext = LocalContext.current
                    ManagedModelCard(
                        item = item,
                        onInstallOrResume = { onInstallOrResume(item.spec) },
                        onPause = onPause,
                        onUpdate = { onUpdate(item.spec) },
                        onSelectActive = { onSelectActive(item.spec) },
                        onRequestUninstall = { onRequestUninstall(item.spec) },
                        onCopyUri = {
                            val file = ModelStoragePaths.modelFile(sheetContext.applicationContext, item.spec.fileName)
                            if (file.exists() && file.length() > 0L) {
                                val uri = ModelStoragePaths.contentUriForModel(sheetContext.applicationContext, file)
                                val clipboard = sheetContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText(item.spec.fileName, uri.toString()))
                            }
                        },
                        onShareModel = { onShareModel(item.spec) },
                        onExportModel = { onExportModel(item.spec) },
                    )
                }

                // Import / custom-folder actions (SAF) + clear text storage & sharing guide.
                item(key = "storage_actions") {
                    val context = LocalContext.current
                    val activeModelsDir = remember(context, state) { ModelStoragePaths.modelsDirectory(context).absolutePath }
                    val sdModelDirs = remember(context) { ModelStoragePaths.mountedSdModelDirectories(context).map { it.absolutePath } }
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Storage & Cross-App Access",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Active model folder: $activeModelsDir",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = if (sdModelDirs.isNotEmpty()) {
                                    "SD storage detected: ${sdModelDirs.joinToString(", ")}"
                                } else {
                                    "SD storage: None mounted (models stay in app-private storage)"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Export saves a standalone copy to a public/chosen folder (such as Downloads). Share URI and Copy URI let other apps read via FileProvider with temporary read permission (FLAG_GRANT_READ_URI_PERMISSION) rather than a permanent raw path.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = onPickModelFile, modifier = Modifier.weight(1.2f)) {
                            Text("Import file", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelLarge)
                        }
                        OutlinedButton(onClick = onPickCustomFolder, modifier = Modifier.weight(1.1f)) {
                            Text("Folder", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelLarge)
                        }
                        OutlinedButton(onClick = onSelectSdCard, modifier = Modifier.weight(1f)) {
                            Text("SD card", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.aicore&hl=en"),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(intent)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Android AICore (ML / GenAI)")
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
    }

    // Pending uninstall confirmation dialog
    state.pendingUninstallModel?.let { target ->
        FrostedAlertDialog(
            onDismissRequest = onCancelUninstall,
            title = { Text("Uninstall ${target.displayName}?") },
            text = {
                Text(
                    "This removes ${formatGb(target.expectedBytes)} from local storage. " +
                            "You can re-download it anytime.",
                )
            },
            confirmButton = {
                TextButton(onClick = { onConfirmUninstall(target) }) {
                    Text("Uninstall", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelUninstall) {
                    Text("Cancel")
                }
            },
        )
    }

    // First-install folder prompt for large (E2B/24B) models.
    val folderTarget = state.pendingFolderInstallModel
    if (state.showFolderPromptDialog && folderTarget != null) {
        FrostedAlertDialog(
            onDismissRequest = onCancelFolderPrompt,
            title = { Text("Choose a model folder") },
            text = {
                Text(
                    "${folderTarget.displayName} (${formatGb(folderTarget.expectedBytes)}) is a large model. " +
                        "Pick a folder before downloading, or use the default app-private storage.",
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onPickCustomFolder) {
                        Text("Choose folder")
                    }
                    TextButton(onClick = onUseInternalFolder) {
                        Text("Internal storage")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelFolderPrompt) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun ManagedModelCard(
    item: ModelItemUiState,
    onInstallOrResume: () -> Unit,
    onPause: () -> Unit,
    onUpdate: () -> Unit,
    onSelectActive: () -> Unit,
    onRequestUninstall: () -> Unit,
    onCopyUri: () -> Unit = {},
    onShareModel: () -> Unit = {},
    onExportModel: () -> Unit = {},
) {
    val isUsable = item.status == ModelInstallStatus.INSTALLED ||
        item.status == ModelInstallStatus.UPDATE_AVAILABLE

    val border = if (item.isActive) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        CardDefaults.outlinedCardBorder()
    }

    OutlinedCard(
        border = border,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            // Row 1: radio + name + active chip
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                RadioButton(
                    selected = item.isActive,
                    onClick = onSelectActive,
                    enabled = isUsable && !item.isActive,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.spec.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text =
                            "${item.spec.versionTag} · ${formatGb(item.spec.expectedBytes)} · " +
                                "${item.spec.minRamGb} GB+ RAM · ${item.spec.summary}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (item.isActive) {
                    AssistChip(
                        onClick = {},
                        label = { Text("Active") },
                    )
                }
            }

            // Description
            Text(
                text = item.spec.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 12.dp, top = 4.dp),
            )

            // Progress bar for downloading/paused states
            if (item.status == ModelInstallStatus.DOWNLOADING ||
                item.status == ModelInstallStatus.PAUSED
            ) {
                val progress = if (item.totalBytes > 0L) {
                    (item.downloadedBytes.toFloat() / item.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                Spacer(Modifier.height(10.dp))
                val animatedProgress by animateFloatAsState(
                    targetValue = progress,
                    animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
                    label = "model_download_progress",
                )
                LinearWavyProgressIndicator(
                    progress = { animatedProgress },
                    waveSpeed = if (item.status == ModelInstallStatus.DOWNLOADING) WavyProgressIndicatorDefaults.LinearDeterminateWavelength else 0.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text =
                        "${formatGb(item.downloadedBytes)} / ${formatGb(item.totalBytes)} " +
                                "(${ (progress * 100).toInt() }%)",
                    style = MaterialTheme.typography.labelSmall,
                )
            }

            Spacer(Modifier.height(10.dp))

            // Action buttons
            androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                when (item.status) {
                    ModelInstallStatus.ERROR -> {
                        if (!item.errorMessage.isNullOrBlank()) {
                            Text(
                                text = item.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            )
                        }
                        Button(onClick = onInstallOrResume) {
                            Text("Install", maxLines = 1, softWrap = false)
                        }
                    }

                    ModelInstallStatus.NOT_INSTALLED -> {
                        Button(onClick = onInstallOrResume) {
                            Text("Install", maxLines = 1, softWrap = false)
                        }
                    }

                    ModelInstallStatus.DOWNLOADING -> {
                        OutlinedButton(onClick = onPause) {
                            Text("Pause", maxLines = 1, softWrap = false)
                        }
                    }

                    ModelInstallStatus.PAUSED -> {
                        FilledTonalButton(onClick = onInstallOrResume) {
                            Text("Resume", maxLines = 1, softWrap = false)
                        }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = onRequestUninstall) {
                            Text("Delete", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                    }

                    ModelInstallStatus.VERIFYING -> {
                        Text("Verifying SHA-256...", style = MaterialTheme.typography.labelMedium)
                    }

                    ModelInstallStatus.UPDATE_AVAILABLE -> {
                        FilledTonalButton(onClick = onUpdate) {
                            Text("Update", maxLines = 1, softWrap = false)
                        }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = onRequestUninstall) {
                            Text("Uninstall", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                    }

                    ModelInstallStatus.INSTALLED -> {
                        TextButton(onClick = onCopyUri) {
                            Text("Copy URI", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                        TextButton(onClick = onShareModel) {
                            Text("Share URI", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                        TextButton(onClick = onExportModel) {
                            Text("Export", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                        if (!item.isActive) {
                            OutlinedButton(onClick = onSelectActive) {
                                Text("Use Model", maxLines = 1, softWrap = false)
                            }
                            Spacer(Modifier.width(8.dp))
                        }
                        TextButton(onClick = onRequestUninstall) {
                            Text("Uninstall", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

private fun formatGb(bytes: Long): String =
    String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))

