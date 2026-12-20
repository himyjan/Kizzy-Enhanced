/*
 *
 * ******************************************************************
 * *  *  * ModelManagerState.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.model

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator

/**
 * Install status of one model, derived from disk files, persisted version tags, and
 * WorkManager state.
 */
enum class ModelInstallStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    INSTALLED,
    UPDATE_AVAILABLE,
    ERROR,
}

/**
 * UI state for a single catalog entry rendered by `ModelManagerBottomSheet`.
 *
 * @param spec Immutable [GemmaModelSpec] metadata.
 * @param status Current derived install status.
 * @param isActive Whether this model is the active Engine model.
 * @param downloadedBytes Bytes on disk (final `.litertlm` or `.part`).
 * @param totalBytes Expected total bytes for progress rendering.
 * @param errorMessage Human-readable error text from a failed download.
 */
data class ModelItemUiState(
    val spec: GemmaModelSpec,
    val status: ModelInstallStatus,
    val isActive: Boolean,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = spec.expectedBytes,
    val errorMessage: String? = null,
) {
    /** Download fraction in `0f..1f`, safe for `LinearWavyProgressIndicator`. */
    val progressFraction: Float
        get() = if (totalBytes > 0L) {
            (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f)
        } else 0f
}

/**
 * Aggregate UI state for the model manager sheet and assistant screen.
 *
 * @param isSheetOpen Whether the ModalBottomSheet is expanded.
 * @param activeModelId ID of the currently loaded model.
 * @param models One [ModelItemUiState] per catalog entry.
 * @param pendingUninstallModel Model awaiting uninstall confirmation.
 * @param isSwitchingEngine Whether an Engine model swap is in flight.
 * @param bannerMessage Transient status/error message for Snackbar.
 * @param availableStorageBytes Free bytes in `filesDir`.
 * @param isEligible Whether the device meets local AI requirements.
 * @param eligibilitySummary Human-readable eligibility text.
 * @param backendLabel Active LiteRT-LM backend label.
 * @param appFunctionsAvailable Whether API 36 AppFunctions is available.
 * @param mlKitGenAiAvailable Whether ML Kit GenAI (Gemini Nano) is ready on device.
 * @param isVoiceRunning Whether a voice-to-RPC turn is in flight.
 */
data class ModelManagerUiState(
    val isSheetOpen: Boolean = false,
    val activeModelId: String? = null,
    val models: List<ModelItemUiState> = emptyList(),
    val pendingUninstallModel: GemmaModelSpec? = null,
    /** Large model whose install is waiting on a storage-folder choice. */
    val pendingFolderInstallModel: GemmaModelSpec? = null,
    /** Whether to show the first-install folder prompt dialog. */
    val showFolderPromptDialog: Boolean = false,
    val isSwitchingEngine: Boolean = false,
    val bannerMessage: String? = null,
    val availableStorageBytes: Long = 0L,
    val isEligible: Boolean = true,
    val eligibilitySummary: String = "6 GB+ RAM · 3.5 GB+ free · arm64-v8a",
    val backendLabel: String = "CPU",
    val appFunctionsAvailable: Boolean = false,
    val isVoiceRunning: Boolean = false,
    val mlKitGenAiAvailable: Boolean = false,
)
