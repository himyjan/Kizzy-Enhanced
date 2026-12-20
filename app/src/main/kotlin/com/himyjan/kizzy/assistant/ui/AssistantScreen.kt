/*
 *
 * ******************************************************************
 * *  *  * AssistantScreen.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.himyjan.kizzy.R
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import com.himyjan.kizzy.assistant.audio.WavAudioRecorder
import com.himyjan.kizzy.assistant.model.GemmaModelSpec
import com.himyjan.kizzy.assistant.model.ModelInstallStatus
import com.himyjan.kizzy.assistant.rpc.RpcCommandDispatcher
import androidx.compose.runtime.rememberCoroutineScope
import com.himyjan.kizzy.assistant.storage.ModelStoragePaths
import com.himyjan.kizzy.assistant.storage.ModelStoragePickerHelper
import kotlinx.coroutines.launch
import com.himyjan.kizzy.assistant.storage.ModelPickerOutcome
import com.himyjan.kizzy.assistant.storage.rememberModelPickerLaunchers
import com.himyjan.kizzy.assistant.voice.VoiceToRpcController

/**
 * Top-level local AI assistant screen.
 *
 * Wires [ModelManagerViewModel] state to a model-status top-bar chip, a [VoiceRpcControlCard]
 * for push-to-talk voice-to-RPC, and [ModelManagerBottomSheet] for model install/update/switch.
 * Android 13+ POST_NOTIFICATIONS is requested before any download/update action; the queued
 * action still runs on denial because [ModelDownloadWorker] skips progress notifications safely.
 *
 * Snackbar messages are consumed via [ModelManagerViewModel.clearBannerMessage] after display so
 * status text is never replayed across recompositions.
 *
 * @param modifier Optional [Modifier].
 * @param modelManagerViewModel Hilt-provided model manager ViewModel.
 * @param engineBridge Hilt-provided model/streaming bridge.
 * @param rpcDispatcher Hilt-provided validated command dispatcher.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssistantScreen(
    modifier: Modifier = Modifier,
    modelManagerViewModel: ModelManagerViewModel = hiltViewModel(),
    engineBridge: KizzyAssistantBridge = hiltViewModel<AssistantBridgeViewModel>().bridge,
    rpcDispatcher: RpcCommandDispatcher = hiltViewModel<AssistantBridgeViewModel>().dispatcher,
) {
    val context = LocalContext.current
    val managerUiState by modelManagerViewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // Holds a download/update action until the POST_NOTIFICATIONS result callback fires.
    var pendingDownloadAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showEngineDetails by remember { mutableStateOf(false) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Always run the queued action; the worker handles denied notification permission.
        pendingDownloadAction?.invoke()
        pendingDownloadAction = null
    }

    val exportScope = rememberCoroutineScope()
    val storageHelper = remember(context) { ModelStoragePickerHelper(context.applicationContext) }
    var pendingExportSpec by remember { mutableStateOf<GemmaModelSpec?>(null) }

    // SAF pickers for importing a pre-downloaded .litertlm file, choosing a save folder, or exporting.
    val pickerLaunchers = rememberModelPickerLaunchers { outcome ->
        when (outcome) {
            is ModelPickerOutcome.ImportedModelFile -> {
                pendingExportSpec = null
                modelManagerViewModel.onModelFileImported(
                    path = outcome.localModelPath,
                    displayName = outcome.displayName,
                )
            }
            is ModelPickerOutcome.CustomDirectorySelected -> {
                val exportSpec = pendingExportSpec
                pendingExportSpec = null
                if (exportSpec != null) {
                    val sourceFile = ModelStoragePaths.modelFile(context.applicationContext, exportSpec.fileName)
                    exportScope.launch {
                        storageHelper.exportModelFileToUri(sourceFile, outcome.treeUri)
                            .onSuccess { writtenBytes ->
                                modelManagerViewModel.showMessage(
                                    "Exported ${exportSpec.fileName} (${writtenBytes / (1024 * 1024)} MB)",
                                )
                            }
                            .onFailure { err ->
                                modelManagerViewModel.showMessage(
                                    err.message ?: "Failed to export ${exportSpec.fileName}",
                                )
                            }
                    }
                } else {
                    modelManagerViewModel.onCustomDirectorySelected(outcome.treeUri)
                }
            }
            ModelPickerOutcome.Cancelled -> {
                pendingExportSpec = null
            }
            is ModelPickerOutcome.Error -> {
                pendingExportSpec = null
                modelManagerViewModel.showMessage(outcome.message)
            }
        }
    }

    fun launchWithNotificationPermission(action: () -> Unit) {
        val needsPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED

        if (needsPermission) {
            pendingDownloadAction = action
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }

    LaunchedEffect(managerUiState.bannerMessage) {
        val message = managerUiState.bannerMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        modelManagerViewModel.clearBannerMessage()
    }

    val voiceController = remember(engineBridge, rpcDispatcher) {
        VoiceToRpcController(
            bridge = engineBridge,
            dispatcher = rpcDispatcher,
            recorder = WavAudioRecorder(sampleRateHz = 16_000),
        )
    }

    val activeModelLabel = managerUiState.models
        .firstOrNull { it.spec.id == managerUiState.activeModelId }
        ?.spec?.displayName ?: stringResource(R.string.voice_assistant_no_model_active)
    val downloadingItem = managerUiState.models.firstOrNull {
        it.status == ModelInstallStatus.DOWNLOADING
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.voice_assistant_title)) },
                navigationIcon = {
                    IconButton(onClick = { /* handled by NavHost */ }) {
                        Text(
                            text = "←",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                },
                actions = {
                    AssistChip(
                        onClick = { modelManagerViewModel.openManager() },
                        label = {
                            Text(
                                if (downloadingItem != null) {
                                    stringResource(R.string.voice_assistant_downloading, 
                                        if (downloadingItem.totalBytes > 0L) {
                                            ((downloadingItem.downloadedBytes.toDouble() / downloadingItem.totalBytes) * 100).toInt()
                                        } else 0
                                    )
                                } else {
                                    activeModelLabel
                                },
                            )
                        },
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (managerUiState.appFunctionsAvailable) {
                        "Active model: $activeModelLabel"
                    } else {
                        "Active model: $activeModelLabel · no AppFunctions"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                // Surface ML Kit GenAI (Gemini Nano) vs LiteRT-LM fallback readiness in the UI.
                AssistChip(
                    onClick = { modelManagerViewModel.refreshMlKitGenAiStatus() },
                    label = {
                        Text(
                            if (managerUiState.mlKitGenAiAvailable) "GenAI: Gemini Nano"
                            else "GenAI: LiteRT-LM",
                        )
                    },
                )
            }

            VoiceRpcControlCard(
                voiceController = voiceController,
                modelManagerViewModel = modelManagerViewModel,
            )
        }
    }

    ModelManagerBottomSheet(
        state = managerUiState,
        onDismiss = { modelManagerViewModel.dismissManager() },
        onInstallOrResume = { spec: GemmaModelSpec ->
            launchWithNotificationPermission { modelManagerViewModel.installOrResumeModel(spec) }
        },
        onPause = { modelManagerViewModel.pauseModelDownload() },
        onUpdate = { spec: GemmaModelSpec ->
            launchWithNotificationPermission { modelManagerViewModel.updateModel(spec) }
        },
        onSelectActive = { spec: GemmaModelSpec -> modelManagerViewModel.selectActiveModel(spec) },
        onRequestUninstall = { spec: GemmaModelSpec -> modelManagerViewModel.requestUninstall(spec) },
        onConfirmUninstall = { _: GemmaModelSpec -> modelManagerViewModel.confirmUninstall() },
        onCancelUninstall = { modelManagerViewModel.cancelUninstall() },
        onPickModelFile = { pickerLaunchers.launchModelFilePicker() },
        onPickCustomFolder = {
            // Keep the pending install so it resumes once a folder is selected.
            modelManagerViewModel.dismissFolderPromptButKeepPending()
            pickerLaunchers.launchCustomDirectoryPicker()
        },
        onCancelFolderPrompt = { modelManagerViewModel.cancelFolderPrompt() },
        onUseInternalFolder = { modelManagerViewModel.useInternalFolderAndResume() },
        onSelectSdCard = {
            val sdDir = ModelStoragePaths.mountedSdModelDirectories(context.applicationContext).firstOrNull()
            if (sdDir != null) {
                if (!sdDir.exists()) sdDir.mkdirs()
                modelManagerViewModel.onSdCardSelected(sdDir.absolutePath)
            } else {
                modelManagerViewModel.showMessage("No SD card mounted; opening folder picker.")
                pickerLaunchers.launchCustomDirectoryPicker()
            }
        },
    )
}
