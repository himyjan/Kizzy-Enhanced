/*
 *
 * ******************************************************************
 * *  *  * AssistantAction.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.action

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Typed, bounded command schema for non-presence app mutations requested by the local model.
 *
 * This is the sibling of `RpcCommand`: while RpcCommand mutates live Discord presence,
 * AssistantAction mutates app settings, feature flags, saved RPC profiles, and RPC instance
 * lifecycle. Authentication / scrobbling login & logout are deliberately NOT representable —
 * [AssistantActionValidator] rejects any such request before it reaches the sink.
 *
 * Every mutation is snapshot-guarded by [AssistantActionDispatcher] so a partially-applied
 * profile/settings change can be rolled back atomically.
 */
@Serializable
sealed interface AssistantAction {

    /** Updates a single allow-listed preference setting. */
    @Serializable
    @SerialName("update_setting")
    data class UpdateSetting(
        val key: String,
        val value: String,
    ) : AssistantAction

    /** Enables or disables an allow-listed app feature. */
    @Serializable
    @SerialName("set_feature_enabled")
    data class SetFeatureEnabled(
        val feature: AssistantFeature,
        val enabled: Boolean,
    ) : AssistantAction

    /** Creates a new saved RPC profile from a bounded draft. */
    @Serializable
    @SerialName("profile_create")
    data class ProfileCreate(
        val profile: ProfileDraft,
    ) : AssistantAction

    /** Updates selected fields of an existing saved RPC profile. */
    @Serializable
    @SerialName("profile_update")
    data class ProfileUpdate(
        val id: String,
        val patch: ProfilePatch,
    ) : AssistantAction

    /** Deletes a saved RPC profile by id. */
    @Serializable
    @SerialName("profile_delete")
    data class ProfileDelete(
        val id: String,
    ) : AssistantAction

    /** Reorders saved RPC profiles by explicit id list. */
    @Serializable
    @SerialName("profile_reorder")
    data class ProfileReorder(
        val orderedIds: List<String>,
    ) : AssistantAction

    /** Clones a saved RPC profile under a new display name. */
    @Serializable
    @SerialName("profile_clone")
    data class ProfileClone(
        val sourceId: String,
        val newName: String,
    ) : AssistantAction

    /** Starts, stops, or restarts a built-in/cloned RPC instance. */
    @Serializable
    @SerialName("control_instance")
    data class ControlRpcInstance(
        val instanceId: String,
        val operation: RpcInstanceOperation,
    ) : AssistantAction
}

/** App features the model is allowed to toggle. Auth/scrobbling are intentionally absent. */
@Serializable
enum class AssistantFeature {
    @SerialName("media_rpc") MEDIA_RPC,
    @SerialName("manual_rpc") MANUAL_RPC,
    @SerialName("custom_rpc") CUSTOM_RPC,
    @SerialName("app_detection_rpc") APP_DETECTION_RPC,
    @SerialName("voice_rpc") VOICE_RPC,
    @SerialName("cover_art") COVER_ART,
    @SerialName("timestamps") TIMESTAMPS,
}

/** Lifecycle operations for a single RPC instance. */
@Serializable
enum class RpcInstanceOperation {
    @SerialName("start") START,
    @SerialName("stop") STOP,
    @SerialName("restart") RESTART,
}

/** Bounded fields used when creating a saved RPC profile. */
@Serializable
data class ProfileDraft(
    val name: String,
    val type: String = "custom_rpc",
    val details: String = "",
    val state: String = "",
    val activityType: String = "PLAYING",
)

/** Partial patch for updating a saved RPC profile; null fields are ignored. */
@Serializable
data class ProfilePatch(
    val name: String? = null,
    val details: String? = null,
    val state: String? = null,
    val activityType: String? = null,
)
