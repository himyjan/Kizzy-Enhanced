/*
 *
 * ******************************************************************
 * *  *  * ModelManagerViewModel.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.ui

import android.content.Context
import android.os.StatFs
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.flowOn
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import com.himyjan.kizzy.assistant.action.AssistantActionDispatcher
import com.himyjan.kizzy.assistant.action.AssistantActionOutcome
import com.himyjan.kizzy.assistant.checkLocalAiEligibility
import com.himyjan.kizzy.assistant.bridge.VoiceAssistantBridge
import com.himyjan.kizzy.assistant.download.ModelDownloadWorker
import com.himyjan.kizzy.assistant.storage.ModelStoragePaths
import com.himyjan.kizzy.assistant.download.enqueueGemmaModelDownload
import com.himyjan.kizzy.assistant.model.GemmaModelSpec
import com.himyjan.kizzy.assistant.model.ModelCatalogRepository
import com.himyjan.kizzy.assistant.model.ModelInstallStatus
import com.himyjan.kizzy.assistant.model.ModelItemUiState
import com.himyjan.kizzy.assistant.model.ModelManagerUiState
import com.himyjan.kizzy.assistant.rpc.RpcCommandDispatcher
import com.himyjan.kizzy.assistant.rpc.RpcDispatchOutcome
import com.himyjan.kizzy.data.ai.MlKitGenAiEngineManager
import com.himyjan.kizzy.domain.idle.FullIdlePreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel for the Model Manager sheet. Combines WorkManager [WorkInfo] flows with
 * [ModelCatalogRepository] disk/version state to emit a single [ModelManagerUiState].
 *
 * All disk inspection and metadata persistence live in [ModelCatalogRepository]; this
 * ViewModel only combines flows, delegates downloads to WorkManager, and delegates Engine
 * swaps to [KizzyAssistantBridge]. Voice-to-RPC output is validated and applied through
 * [RpcCommandDispatcher] on [voiceBridge].
 *
 * @param appContext Application [Context] for eligibility + storage checks.
 * @param workManager WorkManager for enqueue/cancel of [ModelDownloadWorker].
 * @param repository Disk/catalog state owner.
 * @param assistantBridge Engine model switching boundary.
 * @param voiceBridge Validated presence-mutation boundary.
 * @param rpcDispatcher Parser/state-machine for model JSON output.
 */
@HiltViewModel
class ModelManagerViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val workManager: WorkManager,
    private val repository: ModelCatalogRepository,
    private val assistantBridge: KizzyAssistantBridge,
    private val voiceBridge: VoiceAssistantBridge,
    private val rpcDispatcher: RpcCommandDispatcher,
    private val actionDispatcher: AssistantActionDispatcher,
    private val mlKitGenAiEngineManager: MlKitGenAiEngineManager,
    private val fullIdlePreferences: FullIdlePreferences,
) : ViewModel() {

    private val mlKitAvailableFlow = MutableStateFlow(false)

    init {
        refreshMlKitGenAiStatus()
    }

    /** Refreshes ML Kit GenAI (Gemini Nano) availability without blocking UI state. */
    fun refreshMlKitGenAiStatus() {
        viewModelScope.launch {
            val ready = runCatching { mlKitGenAiEngineManager.ensureModelAvailable() }.getOrDefault(false)
            mlKitAvailableFlow.value = ready
        }
    }

    /** A folder choice is required before installing very large models. */
    private data class PendingFolderInstall(
        val spec: GemmaModelSpec,
        val requireUnmetered: Boolean,
    )

    /** Transient UI controls held separately from derived catalog/work state. */
    private data class Controls(
        val isSheetOpen: Boolean = false,
        val pendingUninstall: GemmaModelSpec? = null,
        val pendingInstall: GemmaModelSpec? = null,
        val isSwitchingEngine: Boolean = false,
        val bannerMessage: String? = null,
        val isVoiceRunning: Boolean = false,
        val pendingFolderInstall: PendingFolderInstall? = null,
        val showFolderPromptDialog: Boolean = false,
    )

    private val controls = MutableStateFlow(Controls())

    /** Single source of truth combining controls, repository state, and WorkManager progress. */
    val uiState: StateFlow<ModelManagerUiState> = combine(
        combine(controls, repository.activeModelId, repository.catalogVersion) { c, a, v -> Triple(c, a, v) },
        kotlinx.coroutines.flow.combine(
            repository.getAvailableSpecs().map { s ->
                workManager.getWorkInfosForUniqueWorkFlow("${ModelDownloadWorker.UNIQUE_WORK_NAME}_${s.id}")
            } + listOf(workManager.getWorkInfosForUniqueWorkFlow(ModelDownloadWorker.UNIQUE_WORK_NAME))
        ) { arrays -> arrays.flatMap { it.toList() } },
        mlKitAvailableFlow,
    ) { (ctrl, activeId, _), workInfos, mlKitReady ->
        val eligibility = checkLocalAiEligibility(appContext)
        val items = repository.getAvailableSpecs().map { spec ->
            val matchingWorks = workInfos.filter { info ->
                val fName = info.progress.getString(ModelDownloadWorker.KEY_FILE_NAME)
                    ?: info.outputData.getString(ModelDownloadWorker.KEY_FILE_NAME)
                val mId = info.progress.getString(ModelDownloadWorker.KEY_MODEL_ID)
                    ?: info.outputData.getString(ModelDownloadWorker.KEY_MODEL_ID)
                fName == spec.fileName || mId == spec.id
            }
            val modelWork = matchingWorks.firstOrNull { !it.state.isFinished } ?: matchingWorks.firstOrNull()
            buildItemState(spec, activeId, modelWork)
        }

        ModelManagerUiState(
            isSheetOpen = ctrl.isSheetOpen,
            activeModelId = activeId,
            models = items,
            pendingUninstallModel = ctrl.pendingUninstall,
            pendingFolderInstallModel = ctrl.pendingFolderInstall?.spec,
            showFolderPromptDialog = ctrl.showFolderPromptDialog,
            isSwitchingEngine = ctrl.isSwitchingEngine,
            bannerMessage = ctrl.bannerMessage,
            availableStorageBytes = queryAvailableStorageBytes(),
            isEligible = eligibility.isSupported,
            eligibilitySummary = if (eligibility.isSupported) {
                "6 GB+ RAM · 3.5 GB+ free · arm64-v8a"
            } else {
                eligibility.disableReason ?: "Device does not meet local AI requirements"
            },
            backendLabel = if (eligibility.supportsGpuHint) "GPU (OpenCL)" else "CPU",
            appFunctionsAvailable = eligibility.supportsAppFunctions,
            isVoiceRunning = ctrl.isVoiceRunning,
            mlKitGenAiAvailable = mlKitReady,
        )
    }.flowOn(kotlinx.coroutines.Dispatchers.IO)
    .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = ModelManagerUiState(),
    )

    /** Opens the model manager sheet and clears stale banners. */
    fun openManager() {
        controls.update { it.copy(isSheetOpen = true, bannerMessage = null) }
    }

    /** Closes the sheet and clears any pending uninstall confirmation. */
    fun dismissManager() {
        controls.update { it.copy(isSheetOpen = false, pendingUninstall = null) }
    }

    /** Consumes a banner after Snackbar display so it is never replayed. */
    fun clearBannerMessage() {
        controls.update { it.copy(bannerMessage = null) }
    }

    /** Re-reads disk state by bumping repository catalog version. */
    fun refreshCatalog() {
        repository.notifyDiskChanged()
        refreshMlKitGenAiStatus()
    }

    /**
     * Enqueues a resumable download for [spec]. Verifies eligibility first so low-spec devices
     * never start a multi-GB download.
     */
    // Prompt for a model folder on E2B/24B installs before starting multi-GB downloads.
    private fun requiresFolderPromptForModel(spec: GemmaModelSpec): Boolean =
        spec.id.contains("e2b", ignoreCase = true) ||
            spec.id.contains("24b", ignoreCase = true) ||
            spec.fileName.contains("e2b", ignoreCase = true) ||
            spec.fileName.contains("24b", ignoreCase = true)

    fun installOrResumeModel(spec: GemmaModelSpec, requireUnmetered: Boolean = false) {
        // Full Idle guardrail: never start a multi-GB download while background work is paused.
        if (fullIdlePreferences.isFullIdle.value) {
            controls.update {
                it.copy(bannerMessage = "Disable Full Idle Mode before installing a model.")
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val eligibility = checkLocalAiEligibility(appContext)
            if (!eligibility.isSupported) {
                controls.update {
                    it.copy(
                        bannerMessage = eligibility.disableReason ?: "Device does not meet requirements.",
                    )
                }
                return@launch
            }
            if (requiresFolderPromptForModel(spec)) {
                val preferredDir = ModelStoragePaths.preferredModelsDirectory(appContext)
                if (preferredDir == null) {
                    controls.update { it.copy(pendingFolderInstall = PendingFolderInstall(spec, requireUnmetered), showFolderPromptDialog = true, bannerMessage = "Choose a model folder for ${spec.displayName} before installing.") }
                    return@launch
                }
            }
            val modelFile = repository.modelFileFor(spec)
            if (modelFile.exists() && modelFile.length() > 0L) {
                controls.update { it.copy(pendingInstall = null) }
                runAutoSetupNow()
                return@launch
            }
            // Per-model storage check: E4B (~3.49 GB) needs more headroom than the generic
            // 3.5 GB eligibility gate. Reserve the remaining bytes after any existing .part.
            val partFile = repository.partFileFor(spec)
            val partBytes = if (partFile.exists()) partFile.length() else 0L
            val remainingNeeded = (spec.expectedBytes - partBytes).coerceAtLeast(0L)
            if (queryAvailableStorageBytes() < remainingNeeded) {
                controls.update {
                    it.copy(
                        bannerMessage = "Not enough free storage for ${spec.displayName}: " +
                            "need ~${remainingNeeded / (1024 * 1024)} MB more.",
                    )
                }
                return@launch
            }
            // Mark pending install immediately so the UI shows DOWNLOADING without
            // waiting for WorkManager state propagation (~0.5s gap that caused flicker).
            controls.update { it.copy(bannerMessage = null, pendingInstall = spec) }
            workManager.enqueueGemmaModelDownload(
                url = spec.downloadUrl,
                fileName = spec.fileName,
                modelId = spec.id,
                expectedBytes = spec.expectedBytes,
                expectedSha256 = spec.expectedSha256.takeIf { it.isNotBlank() },
                requireUnmetered = requireUnmetered,
            )
        }
    }

    /** Cancels unique download work; `.part` is preserved for HTTP Range resume. */
    fun pauseModelDownload() {
        workManager.cancelUniqueWork(ModelDownloadWorker.UNIQUE_WORK_NAME)
        repository.getAvailableSpecs().forEach { s ->
            workManager.cancelUniqueWork("${ModelDownloadWorker.UNIQUE_WORK_NAME}_${s.id}")
        }
        repository.notifyDiskChanged()
        controls.update { it.copy(bannerMessage = "Download paused. Partial data is preserved.", pendingInstall = null) }
    }

    /** Shows a transient message via the Snackbar-driven banner. */
    fun showMessage(message: String) {
        controls.update { it.copy(bannerMessage = message) }
    }

    /**
     * Handles a manually imported `.litertlm` file: refreshes catalog state from disk and
     * reports success so the user can switch to it from the sheet.
     */
    fun onModelFileImported(path: String, displayName: String) {
        repository.notifyDiskChanged()
        controls.update {
            it.copy(bannerMessage = "Imported $displayName. Select it from the model list to use it.")
        }
    }

    /** Hides the dialog while launching SAF, keeping the pending install for resume. */
    fun dismissFolderPromptButKeepPending() {
        controls.update { it.copy(showFolderPromptDialog = false) }
    }

    /** Cancels the first-install folder prompt entirely. */
    fun cancelFolderPrompt() {
        controls.update {
            it.copy(showFolderPromptDialog = false, pendingFolderInstall = null, bannerMessage = null)
        }
    }

    /** Accepts the default app-private folder and resumes the pending install. */
    fun useInternalFolderAndResume() {
        val pending = controls.value.pendingFolderInstall
        val defaultDir = File(appContext.filesDir, com.himyjan.kizzy.assistant.storage.ModelStoragePaths.MODELS_DIR_NAME)
        com.himyjan.kizzy.assistant.storage.ModelStoragePaths.setPreferredModelsDirectory(appContext, defaultDir)
        repository.notifyDiskChanged()
        controls.update {
            it.copy(showFolderPromptDialog = false, pendingFolderInstall = null, bannerMessage = null)
        }
        if (pending != null) installOrResumeModel(pending.spec, pending.requireUnmetered)
    }

    /** Handles a chosen custom directory URI (persisted by the SAF helper). */
    fun onCustomDirectorySelected(treeUri: android.net.Uri) {
        val ctx = appContext
        val resolvedDir = com.himyjan.kizzy.assistant.storage.ModelStoragePaths.resolveTreeUriToDirectory(ctx, treeUri)
        val pending = controls.value.pendingFolderInstall
        if (resolvedDir != null) {
            com.himyjan.kizzy.assistant.storage.ModelStoragePaths.setPreferredModelsDirectory(ctx, resolvedDir)
            repository.notifyDiskChanged()
            controls.update {
                it.copy(
                    bannerMessage = "Active model folder set to: ${resolvedDir.absolutePath}",
                    showFolderPromptDialog = false,
                    pendingFolderInstall = null,
                )
            }
            // Resume the install that was blocked on this folder choice.
            if (pending != null) installOrResumeModel(pending.spec, pending.requireUnmetered)
        } else {
            repository.notifyDiskChanged()
            controls.update {
                it.copy(
                    bannerMessage = "Folder URI persisted (${treeUri.lastPathSegment ?: treeUri}). Use Export/Import for SAF transfer.",
                    showFolderPromptDialog = false,
                    pendingFolderInstall = null,
                )
            }
        }
    }

    /** Persists and activates a mounted SD card model directory. */
    fun onSdCardSelected(sdDirPath: String) {
        com.himyjan.kizzy.assistant.storage.ModelStoragePaths.setPreferredModelsDirectory(
            appContext,
            java.io.File(sdDirPath),
        )
        repository.notifyDiskChanged()
        controls.update {
            it.copy(bannerMessage = "Active storage set to SD card: $sdDirPath")
        }
    }

    /** Deletes the existing final model before re-downloading an updated version. */
    fun updateModel(spec: GemmaModelSpec, requireUnmetered: Boolean = false) {
        repository.modelFileFor(spec).delete()
        repository.notifyDiskChanged()
        installOrResumeModel(spec, requireUnmetered)
    }

    /** Switches the active Engine model after verifying the file exists and is non-empty. */
    fun selectActiveModel(spec: GemmaModelSpec) {
        val modelFile = repository.modelFileFor(spec)
        if (!modelFile.exists() || modelFile.length() == 0L) {
            controls.update { it.copy(bannerMessage = "Model file is not installed yet.") }
            return
        }
        viewModelScope.launch {
            controls.update { it.copy(isSwitchingEngine = true, bannerMessage = null) }
            val result = assistantBridge.switchActiveModel(modelId = spec.id, modelPath = modelFile.absolutePath)
            result.onSuccess {
                repository.setActiveModelId(spec.id)
                controls.update {
                    it.copy(
                        isSwitchingEngine = false,
                        bannerMessage = "Active model: ${spec.displayName}",
                    )
                }
            }.onFailure { error ->
                controls.update {
                    it.copy(
                        isSwitchingEngine = false,
                        bannerMessage = error.message ?: "Failed to load LiteRT-LM model",
                    )
                }
            }
        }
    }

    /** Stages [spec] for uninstall confirmation. */
    fun requestUninstall(spec: GemmaModelSpec) {
        controls.update { it.copy(pendingUninstall = spec) }
    }

    /** Dismisses the uninstall dialog without touching files. */
    fun cancelUninstall() {
        controls.update { it.copy(pendingUninstall = null) }
    }

    /** Deletes both `.litertlm` and `.part` for the staged model and clears its metadata. */
    fun confirmUninstall() {
        val target = controls.value.pendingUninstall ?: return
        viewModelScope.launch(Dispatchers.IO) {
            workManager.cancelUniqueWork(ModelDownloadWorker.UNIQUE_WORK_NAME)
            workManager.cancelUniqueWork("${ModelDownloadWorker.UNIQUE_WORK_NAME}_${target.id}")
            repository.deleteModelFiles(target)
            kotlinx.coroutines.delay(250)
            repository.partFileFor(target).delete()
            repository.notifyDiskChanged()
            controls.update { it.copy(pendingUninstall = null, pendingInstall = null) }
        }
    }

    /** Applies recommended RPC defaults through the shared bridge. */
    fun runAutoSetupNow() {
        viewModelScope.launch {
            val result = runCatching {
                assistantBridge.applyAutoSetup(
                    useAppsRpc = true,
                    showCoverArt = true,
                    activityType = "LISTENING",
                )
            }.getOrElse { it.message ?: "Failed to apply auto-setup settings." }
            controls.update { it.copy(bannerMessage = result) }
        }
    }

    /**
     * Runs one voice-to-RPC command: invokes the active model, validates its output through
     * [rpcDispatcher], surfaces failures as banner messages, and resets [Controls.isVoiceRunning].
     */
    fun runVoiceToRpcCommand(modelId: String, modelPath: String) {
        if (controls.value.isVoiceRunning) return
        viewModelScope.launch {
            controls.update { it.copy(isVoiceRunning = true, bannerMessage = null) }
            try {
                val raw = voiceBridge.runVoiceToRpc(modelId, modelPath)
                // Try presence command first; if it is not an RpcCommand, try app-settings action.
                when (val outcome = rpcDispatcher.dispatchRawOutput(raw)) {
                    is RpcDispatchOutcome.Applied -> {
                        controls.update { it.copy(bannerMessage = "RPC updated.") }
                        return@launch
                    }
                    is RpcDispatchOutcome.BridgeFailed -> {
                        controls.update { it.copy(bannerMessage = outcome.message) }
                        return@launch
                    }
                    is RpcDispatchOutcome.ValidationFailed -> Unit // fall through to AssistantAction
                }
                when (val outcome = actionDispatcher.dispatchRawOutput(raw)) {
                    is AssistantActionOutcome.Applied ->
                        controls.update { it.copy(bannerMessage = outcome.summary) }
                    is AssistantActionOutcome.ValidationFailed ->
                        controls.update { it.copy(bannerMessage = outcome.reason) }
                    is AssistantActionOutcome.MutationFailed ->
                        controls.update { it.copy(bannerMessage = outcome.message) }
                }
            } catch (e: Exception) {
                controls.update { it.copy(bannerMessage = e.message ?: "Voice command failed.") }
            } finally {
                controls.update { it.copy(isVoiceRunning = false) }
            }
        }
    }

    /** Builds UI state for one spec by inspecting disk and the active WorkInfo. */
    private fun buildItemState(
        spec: GemmaModelSpec,
        activeModelId: String?,
        workInfo: WorkInfo?,
    ): ModelItemUiState {
        val finalFile = repository.modelFileFor(spec)
        val partFile = repository.partFileFor(spec)
        val isInstalled = finalFile.exists() && finalFile.length() > 0L

        val isWorkActive = workInfo?.state == WorkInfo.State.RUNNING || workInfo?.state == WorkInfo.State.ENQUEUED
        val hasPendingInstall = controls.value.pendingInstall?.id == spec.id

        // Record installed version and clear pendingInstall once work succeeds with a valid final file.
        if (workInfo?.state == WorkInfo.State.SUCCEEDED && isInstalled) {
            if (repository.installedVersionFor(spec.id) != spec.versionTag) {
                repository.recordInstalledVersion(spec.id, spec.versionTag)
            }
            if (hasPendingInstall) {
                controls.update { it.copy(pendingInstall = null) }
            }
        } else if (workInfo?.state == WorkInfo.State.FAILED && hasPendingInstall) {
            // Clear pendingInstall on terminal failure so ERROR state and errorMessage are displayed.
            controls.update { it.copy(pendingInstall = null) }
        } else if (isWorkActive && hasPendingInstall) {
            // Once a replacement worker is ENQUEUED/RUNNING, hand off from optimistic pendingInstall to live WorkInfo.
            controls.update { it.copy(pendingInstall = null) }
        }

        val installedVersion = repository.installedVersionFor(spec.id)
        val hasUpdate = isInstalled && installedVersion != null && installedVersion != spec.versionTag

        return when {
            // Hold DOWNLOADING immediately after tapping Install/Resume until the replacement worker becomes ENQUEUED/RUNNING.
            hasPendingInstall && !isInstalled && workInfo?.state != WorkInfo.State.FAILED ->
                ModelItemUiState(
                    spec = spec,
                    status = ModelInstallStatus.DOWNLOADING,
                    isActive = false,
                    downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
                    totalBytes = spec.expectedBytes,
                )

            workInfo?.state == WorkInfo.State.RUNNING || workInfo?.state == WorkInfo.State.ENQUEUED ->
                ModelItemUiState(
                    spec = spec,
                    status = ModelInstallStatus.DOWNLOADING,
                    isActive = activeModelId == spec.id,
                    downloadedBytes = if (partFile.exists()) {
                        workInfo.progress.getLong(ModelDownloadWorker.KEY_DOWNLOADED_BYTES, partFile.length())
                    } else {
                        0L
                    },
                    totalBytes = workInfo.progress.getLong(
                        ModelDownloadWorker.KEY_TOTAL_BYTES, spec.expectedBytes,
                    ),
                )

            isInstalled -> ModelItemUiState(
                spec = spec,
                status = if (hasUpdate) ModelInstallStatus.UPDATE_AVAILABLE else ModelInstallStatus.INSTALLED,
                isActive = activeModelId == spec.id,
                downloadedBytes = finalFile.length(),
                totalBytes = finalFile.length(),
            )

            workInfo?.state == WorkInfo.State.FAILED -> {
                // Clear pending install so UI shows ERROR instead of stuck DOWNLOADING.
                if (controls.value.pendingInstall?.id == spec.id) {
                    controls.update { it.copy(pendingInstall = null) }
                }
                ModelItemUiState(
                    spec = spec,
                    status = ModelInstallStatus.ERROR,
                    isActive = false,
                    downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
                    totalBytes = spec.expectedBytes,
                    errorMessage = workInfo.outputData.getString(ModelDownloadWorker.KEY_ERROR_MESSAGE)
                        ?: "Download failed",
                )
            }

            partFile.exists() && partFile.length() > 0L -> ModelItemUiState(
                spec = spec,
                status = ModelInstallStatus.PAUSED,
                isActive = false,
                downloadedBytes = partFile.length(),
                totalBytes = spec.expectedBytes,
            )

            else -> ModelItemUiState(
                spec = spec,
                status = ModelInstallStatus.NOT_INSTALLED,
                isActive = false,
                totalBytes = spec.expectedBytes,
            )
        }
    }

    private fun queryAvailableStorageBytes(): Long = runCatching {
        StatFs(ModelStoragePaths.modelsDirectory(appContext).absolutePath).availableBytes // Check target model volume.
    }.getOrDefault(0L)
}
