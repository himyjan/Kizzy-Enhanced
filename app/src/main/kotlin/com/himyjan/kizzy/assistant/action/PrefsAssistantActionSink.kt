/*
 *
 * ******************************************************************
 * *  *  * PrefsAssistantActionSink.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.action

import android.content.Context
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_APP_DETECTION
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.RPC_INSTANCE_MANUAL
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import com.himyjan.kizzy.preference.RpcInstance
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Concrete [AssistantActionSink] backed by Kizzy's real preference store and [RpcManager].
 *
 * Maps allow-listed settings to their [Prefs] keys, feature flags to matching preferences,
 * RPC profile CRUD to [RpcInstance] persistence, and instance control to
 * [RpcManager.switchToInstance] / [RpcManager.stopInstance]. Snapshots capture the full mutable
 * preference surface so [AssistantActionDispatcher] can roll back any partial mutation.
 *
 * Authentication/scrobbling keys are never read or written here — the validator rejects such
 * actions before they reach this sink.
 *
 * @param appContext Hilt-injected Application [Context] for [RpcManager.getInstance].
 */
class PrefsAssistantActionSink @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val rpcManager: RpcManager,
) : AssistantActionSink {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override suspend fun captureSnapshot(): AssistantActionSnapshot = withContext(Dispatchers.IO) {
        AssistantActionSnapshot(
            settings = SETTING_PREFS_KEYS.keys.associateWith { key -> Prefs[key, ""] },
            features = FEATURE_PREFS_KEYS.mapValues { (_, key) -> Prefs[key, false] },
            profiles = Prefs.getHomeRpcInstances()
                .filterNot { it.id in BUILT_IN_IDS }
                .map { it.toSnapshot() },
        )
    }

    override suspend fun restoreSnapshot(snapshot: AssistantActionSnapshot) = withContext(Dispatchers.IO) {
        snapshot.settings.forEach { (key, value) -> Prefs[key] = value }
        snapshot.features.forEach { (feature, enabled) ->
            FEATURE_PREFS_KEYS[feature]?.let { Prefs[it] = enabled }
        }
        Prefs.saveHomeRpcInstances(snapshot.profiles.map { it.toInstance() })
    }

    override suspend fun updateSetting(key: String, value: String) = withContext(Dispatchers.IO) {
        SETTING_PREFS_KEYS[key]?.let { Prefs[it] = value }
            ?: throw IllegalArgumentException("Setting '$key' is not assistant-editable.")
    }

    override suspend fun setFeatureEnabled(feature: AssistantFeature, enabled: Boolean) =
        withContext(Dispatchers.IO) {
            val key = FEATURE_PREFS_KEYS[feature]
                ?: throw IllegalArgumentException("Feature '$feature' is not assistant-editable.")
            Prefs[key] = enabled

            // Also start/stop the backing foreground service so the toggle takes effect immediately.
            when (feature) {
                AssistantFeature.MEDIA_RPC -> if (enabled) {
                    rpcManager.switchToInstance(RPC_INSTANCE_MEDIA, RpcType.MediaRpc)
                } else {
                    rpcManager.stopInstance(RPC_INSTANCE_MEDIA, RpcType.MediaRpc)
                }
                AssistantFeature.VOICE_RPC -> {
                    // Voice RPC is a pref-only flag; no backing service to start/stop.
                }
                AssistantFeature.COVER_ART, AssistantFeature.TIMESTAMPS -> {
                    // Preference-only flags; no backing service to start/stop.
                }
                else -> {
                    // Other features don't have backing services.
                }
            }
        }

    override suspend fun createProfile(draft: ProfileDraft): ProfileMutationResult =
        withContext(Dispatchers.IO) {
            val instance = RpcInstance(
                id = RpcInstance.newId(draft.type),
                type = draft.type,
                label = draft.name,
                config = "",
            )
            Prefs.addHomeRpcInstance(instance)
            ProfileMutationResult(instance.id)
        }

    override suspend fun updateProfile(id: String, patch: ProfilePatch) = withContext(Dispatchers.IO) {
        val current = Prefs.getHomeRpcInstances().firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("Profile '$id' not found.")
        val updated = current.copy(
            label = patch.name ?: current.label,
            config = applyConfigPatch(current.config, patch),
        )
        val list = Prefs.getHomeRpcInstances().toMutableList()
        val index = list.indexOfFirst { it.id == id }
        if (index >= 0) list[index] = updated
        Prefs.saveHomeRpcInstances(list)
    }

    override suspend fun deleteProfile(id: String) = withContext(Dispatchers.IO) {
        Prefs.deleteHomeRpcInstance(id)
    }

    override suspend fun reorderProfiles(orderedIds: List<String>) = withContext(Dispatchers.IO) {
        val current = Prefs.getHomeRpcInstances()
        val byId = current.associateBy { it.id }
        val ordered = orderedIds.mapNotNull { byId[it] }
        val remainder = current.filterNot { it.id in orderedIds }
        Prefs.saveHomeRpcInstances(ordered + remainder)
    }

    override suspend fun cloneProfile(sourceId: String, newName: String): ProfileMutationResult =
        withContext(Dispatchers.IO) {
            val source = Prefs.getHomeRpcInstances().firstOrNull { it.id == sourceId }
                ?: throw IllegalArgumentException("Profile '$sourceId' not found.")
            val clone = source.copy(id = RpcInstance.newId(source.type), label = newName)
            Prefs.addHomeRpcInstance(clone)
            Prefs.cloneInstanceSettings(sourceId = sourceId, targetId = clone.id, type = source.type)
            ProfileMutationResult(clone.id)
        }

    override suspend fun controlInstance(instanceId: String, operation: RpcInstanceOperation) =
        withContext(Dispatchers.IO) {
            val manager = RpcManager.getInstance(appContext)
            val type = RpcManager.RpcType.CustomRpc
            when (operation) {
                RpcInstanceOperation.START -> manager.switchToInstance(instanceId, type)
                RpcInstanceOperation.STOP -> manager.stopInstance(instanceId, type)
                RpcInstanceOperation.RESTART -> {
                    manager.stopInstance(instanceId, type)
                    manager.switchToInstance(instanceId, type)
                }
            }
        }

    /** Applies a profile patch to the serialized config JSON, preserving unknown fields. */
    private fun applyConfigPatch(configJson: String, patch: ProfilePatch): String {
        if (configJson.isBlank()) return configJson
        return runCatching {
            val config = json.decodeFromString<com.himyjan.kizzy.domain.model.rpc.RpcConfig>(configJson)
            val updated = config.copy(
                name = patch.name ?: config.name,
                details = patch.details ?: config.details,
                state = patch.state ?: config.state,
            )
            json.encodeToString(updated)
        }.getOrDefault(configJson)
    }

    private fun RpcInstance.toSnapshot() = RpcProfileSnapshot(
        id = id, name = label, type = type,
        details = "", state = "", activityType = "PLAYING",
    )

    private fun RpcProfileSnapshot.toInstance() = RpcInstance(id = id, type = type, label = name)

    companion object {
        private val BUILT_IN_IDS = setOf(
            RPC_INSTANCE_MEDIA, RPC_INSTANCE_MANUAL, RPC_INSTANCE_CUSTOM, RPC_INSTANCE_APP_DETECTION,
        )

        private val SETTING_PREFS_KEYS = mapOf(
            "show_cover_art" to Prefs.MEDIA_RPC_SHOW_COVER_ART,
            "show_channel_icon" to Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON,
            "enable_timestamps" to Prefs.MEDIA_RPC_ENABLE_TIMESTAMPS,
            "activity_type" to Prefs.CUSTOM_ACTIVITY_TYPE,
            "large_text" to Prefs.MEDIA_RPC_ALBUM_NAME,
        )

        private val FEATURE_PREFS_KEYS = mapOf(
            AssistantFeature.MEDIA_RPC to Prefs.MEDIA_RPC_ENABLED,
            AssistantFeature.VOICE_RPC to Prefs.VOICE_RPC_ENABLED,
            AssistantFeature.COVER_ART to Prefs.MEDIA_RPC_SHOW_COVER_ART,
            AssistantFeature.TIMESTAMPS to Prefs.MEDIA_RPC_ENABLE_TIMESTAMPS,
        )
    }
}
