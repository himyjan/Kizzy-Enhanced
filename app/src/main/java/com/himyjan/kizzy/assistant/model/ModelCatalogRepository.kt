/*
 *
 * ******************************************************************
 * *  *  * ModelCatalogRepository.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.model

import android.content.Context
import android.content.SharedPreferences
import com.himyjan.kizzy.assistant.download.ModelDownloadWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Immutable metadata for one local AI model available in the catalog.
 *
 * Adding a future model (Gemma 4 E4B, a quantized variant, or a custom fine-tuned `.litertlm`)
 * requires only appending to [DEFAULT_SPECS] — no UI or ViewModel changes.
 */
data class GemmaModelSpec(
    val id: String,
    val displayName: String,
    val versionTag: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedBytes: Long,
    val expectedSha256: String,
    val summary: String,
    /** Minimum recommended device RAM in GB; used for hardware guidance in the sheet. */
    val minRamGb: Int = 6,
)

/**
 * Single source of truth for on-disk model files and persisted catalog metadata.
 *
 * Owns file paths (`.litertlm` / `.part` inside `filesDir/litertlm_models/`), installed version
 * tags, and the active model id. Emits [catalogVersion] whenever disk state changes so the
 * ViewModel's `combine(...)` recomputes UI state without manual progress loops.
 *
 * @param appContext Hilt-injected Application [Context].
 */
@Singleton
class ModelCatalogRepository @Inject constructor(
    @ApplicationContext private val appContext: Context,
) {
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val modelsDir: File
        get() = File(appContext.filesDir, ModelDownloadWorker.MODELS_DIR_NAME).apply { mkdirs() }

    private val _activeModelId = MutableStateFlow(prefs.getString(KEY_ACTIVE_MODEL_ID, null))
    /** Currently active model id, or null when no model is loaded. */
    val activeModelId: StateFlow<String?> = _activeModelId.asStateFlow()

    private val _catalogVersion = MutableStateFlow(0)
    /** Monotonic counter bumped on every disk/metadata change; drives UI recomposition. */
    val catalogVersion: StateFlow<Int> = _catalogVersion.asStateFlow()

    /** Returns the immutable default model catalog. */
    fun getAvailableSpecs(): List<GemmaModelSpec> = DEFAULT_SPECS

    /** Final `.litertlm` path for [spec]. */
    fun modelFileFor(spec: GemmaModelSpec): File = File(modelsDir, spec.fileName)

    /** Resumable `.part` path for [spec]. */
    fun partFileFor(spec: GemmaModelSpec): File = File(modelsDir, "${spec.fileName}.part")

    /** Persisted version tag written at install time. */
    fun installedVersionFor(modelId: String): String? =
        prefs.getString("$KEY_INSTALLED_VERSION_PREFIX$modelId", null)

    /** Records the installed version tag after a verified download. */
    fun recordInstalledVersion(modelId: String, versionTag: String) {
        prefs.edit().putString("$KEY_INSTALLED_VERSION_PREFIX$modelId", versionTag).apply()
        notifyDiskChanged()
    }

    /** Clears the persisted version tag for [modelId]. */
    fun clearInstalledVersion(modelId: String) {
        prefs.edit().remove("$KEY_INSTALLED_VERSION_PREFIX$modelId").apply()
        notifyDiskChanged()
    }

    /** Sets (or clears with null) the active model id and persists it. */
    fun setActiveModelId(modelId: String?) {
        prefs.edit().putString(KEY_ACTIVE_MODEL_ID, modelId).apply()
        _activeModelId.value = modelId
    }

    /** Bumps [catalogVersion] to notify observers of a disk/metadata change. */
    fun notifyDiskChanged() {
        _catalogVersion.value += 1
    }

    /** Deletes both `.litertlm` and `.part` for [spec] and clears its metadata. */
    suspend fun deleteModelFiles(spec: GemmaModelSpec) = withContext(Dispatchers.IO) {
        modelFileFor(spec).delete()
        partFileFor(spec).delete()
        clearInstalledVersion(spec.id)
        if (_activeModelId.value == spec.id) setActiveModelId(null)
        notifyDiskChanged()
    }

    companion object {
        private const val PREFS_NAME = "kizzy_litertlm_catalog_prefs"
        private const val KEY_ACTIVE_MODEL_ID = "active_model_id"
        private const val KEY_INSTALLED_VERSION_PREFIX = "installed_version_"

        /** Default catalog: E2B (light/fast) and E4B (higher capability/heavier). */
        val DEFAULT_SPECS = listOf(
            GemmaModelSpec(
                id = GEMMA_4_E2B_ID,
                displayName = "Gemma 4 E2B (Multimodal)",
                versionTag = "v1.0.0-litertlm",
                fileName = "gemma-4-E2B-it.litertlm",
                downloadUrl =
                    "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
                expectedBytes = 2_481_831_936L,
                expectedSha256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
                summary = "Faster & lighter — recommended for mid-range/tablet devices (~2.48 GB).",
                minRamGb = 6,
            ),
            GemmaModelSpec(
                id = GEMMA_4_E4B_ID,
                displayName = "Gemma 4 E4B (Multimodal)",
                versionTag = "v1.0.0-litertlm",
                fileName = "gemma-4-E4B-it.litertlm",
                downloadUrl =
                    "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
                expectedBytes = 3_486_040_064L,
                expectedSha256 = "5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d",
                summary = "Higher accuracy & reasoning — larger download, more RAM/thermal load (~3.49 GB).",
                minRamGb = 8,
            ),
        )

        /** Stable IDs used as prefs keys, file-name roots, and active-model selectors. */
        const val GEMMA_4_E2B_ID = "gemma-4-e2b-it"
        const val GEMMA_4_E4B_ID = "gemma-4-e4b-it"
    }
}
