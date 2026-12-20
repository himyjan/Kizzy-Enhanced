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
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.himyjan.kizzy.assistant.di.ModelCatalogDataStore
import com.himyjan.kizzy.assistant.storage.ModelStoragePaths
import com.himyjan.kizzy.assistant.download.ModelDownloadWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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
    @ModelCatalogDataStore private val catalogDataStore: DataStore<Preferences>,
) {
    // Application-lifetime IO scope so async DataStore writes are not cancelled by short-lived callers.
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val modelsDir: File
        get() = ModelStoragePaths.modelsDirectory(appContext) // Respect preferred/SD model folder.

    // Collect DataStore asynchronously on repoScope so init and recomposition never block on runBlocking.
    private val _activeModelId = MutableStateFlow<String?>(null)
    /** Currently active model id, or null when no model is loaded. */
    val activeModelId: StateFlow<String?> = _activeModelId.asStateFlow()

    private val _installedVersions = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Map of model id to persisted version tag; updated reactively from Preferences DataStore. */
    val installedVersions: StateFlow<Map<String, String>> = _installedVersions.asStateFlow()

    private val _catalogVersion = MutableStateFlow(0)
    /** Monotonic counter bumped on every disk/metadata change; drives UI recomposition. */
    val catalogVersion: StateFlow<Int> = _catalogVersion.asStateFlow()

    init {
        repoScope.launch {
            catalogDataStore.data
                .map { prefs -> prefs[ACTIVE_MODEL_ID_KEY] }
                .distinctUntilChanged()
                .collect { activeId ->
                    _activeModelId.value = activeId
                    _catalogVersion.value += 1
                }
        }
        repoScope.launch {
            catalogDataStore.data
                .map { prefs ->
                    prefs.asMap().entries
                        .mapNotNull { (key, value) ->
                            val name = key.name
                            val tag = value as? String
                            if (name.startsWith(KEY_INSTALLED_VERSION_PREFIX) && tag != null) {
                                name.removePrefix(KEY_INSTALLED_VERSION_PREFIX) to tag
                            } else {
                                null
                            }
                        }
                        .toMap()
                }
                .distinctUntilChanged()
                .collect { versions ->
                    _installedVersions.value = versions
                    _catalogVersion.value += 1
                }
        }
    }

    /** Returns the immutable default model catalog. */
    fun getAvailableSpecs(): List<GemmaModelSpec> = DEFAULT_SPECS

    /** Final `.litertlm` path for [spec]. */
    fun modelFileFor(spec: GemmaModelSpec): File = File(modelsDir, spec.fileName)

    /** Resumable `.part` path for [spec]. */
    fun partFileFor(spec: GemmaModelSpec): File = File(modelsDir, "${spec.fileName}.part")

    /**
     * Returns the cached persisted version tag for [modelId] without blocking the calling thread.
     */
    fun installedVersionFor(modelId: String): String? = _installedVersions.value[modelId]

    /**
     * Persists [versionTag] for [modelId] in Preferences DataStore and notifies catalog observers.
     */
    fun recordInstalledVersion(modelId: String, versionTag: String) {
        val key = installedVersionKey(modelId)
        repoScope.launch {
            catalogDataStore.edit { prefs -> prefs[key] = versionTag }
            _installedVersions.value = _installedVersions.value + (modelId to versionTag)
            notifyDiskChanged()
        }
    }

    /**
     * Clears any persisted version tag for [modelId] in Preferences DataStore and notifies observers.
     */
    fun clearInstalledVersion(modelId: String) {
        val key = installedVersionKey(modelId)
        repoScope.launch {
            catalogDataStore.edit { prefs -> prefs.remove(key) }
            _installedVersions.value = _installedVersions.value - modelId
            notifyDiskChanged()
        }
    }

    /**
     * Persists [modelId] (or clears it when `null`) as the active model and updates [activeModelId].
     */
    fun setActiveModelId(modelId: String?) {
        _activeModelId.value = modelId
        repoScope.launch {
            catalogDataStore.edit { prefs ->
                if (modelId != null) {
                    prefs[ACTIVE_MODEL_ID_KEY] = modelId
                } else {
                    prefs.remove(ACTIVE_MODEL_ID_KEY)
                }
            }
        }
    }

    private fun installedVersionKey(modelId: String) =
        stringPreferencesKey("$KEY_INSTALLED_VERSION_PREFIX$modelId")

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
        private const val KEY_ACTIVE_MODEL_ID = "active_model_id"
        private const val KEY_INSTALLED_VERSION_PREFIX = "installed_version_"
        private val ACTIVE_MODEL_ID_KEY = stringPreferencesKey(KEY_ACTIVE_MODEL_ID)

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
