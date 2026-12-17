/*
 *
 * ******************************************************************
 * *  *  * AssistantActionSink.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.action

/** Serialized snapshot of all mutable state an [AssistantAction] can touch. */
data class AssistantActionSnapshot(
    val settings: Map<String, String> = emptyMap(),
    val features: Map<AssistantFeature, Boolean> = emptyMap(),
    val profiles: List<RpcProfileSnapshot> = emptyList(),
)

/** Snapshot of one saved RPC profile. */
data class RpcProfileSnapshot(
    val id: String,
    val name: String,
    val type: String,
    val details: String,
    val state: String,
    val activityType: String,
)

/** Result of a create/clone operation carrying the new profile id. */
data class ProfileMutationResult(val newId: String)

/**
 * Narrow boundary through which [AssistantActionDispatcher] mutates app state.
 *
 * Implementations map actions to Kizzy's real settings/preferences, feature toggles,
 * profile repository, and RPC instance controller. Keeping this narrow makes the dispatcher
 * unit-testable with a fake sink and guarantees every mutation is snapshot-guarded.
 */
interface AssistantActionSink {

    /** Captures the current mutable state for rollback. */
    suspend fun captureSnapshot(): AssistantActionSnapshot

    /** Restores a previously captured snapshot verbatim. */
    suspend fun restoreSnapshot(snapshot: AssistantActionSnapshot)

    /** Writes a single allow-listed setting. */
    suspend fun updateSetting(key: String, value: String)

    /** Sets an allow-listed feature flag. */
    suspend fun setFeatureEnabled(feature: AssistantFeature, enabled: Boolean)

    /** Creates a profile from a validated draft; returns its new id. */
    suspend fun createProfile(draft: ProfileDraft): ProfileMutationResult

    /** Applies a validated patch to an existing profile. */
    suspend fun updateProfile(id: String, patch: ProfilePatch)

    /** Deletes a profile by id. */
    suspend fun deleteProfile(id: String)

    /** Reorders profiles by explicit id list. */
    suspend fun reorderProfiles(orderedIds: List<String>)

    /** Clones a profile under a new name; returns the new id. */
    suspend fun cloneProfile(sourceId: String, newName: String): ProfileMutationResult

    /** Starts/stops/restarts an RPC instance. */
    suspend fun controlInstance(instanceId: String, operation: RpcInstanceOperation)
}
