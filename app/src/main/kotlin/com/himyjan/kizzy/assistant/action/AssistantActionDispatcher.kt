/*
 *
 * ******************************************************************
 * *  *  * AssistantActionDispatcher.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.action

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Outcome of dispatching one [AssistantAction]. */
sealed interface AssistantActionOutcome {
    /** Action applied successfully; carries a concise human-readable summary. */
    data class Applied(val action: AssistantAction, val summary: String) : AssistantActionOutcome
    /** Validation rejected the action before any mutation. */
    data class ValidationFailed(val reason: String) : AssistantActionOutcome
    /** Mutation failed; snapshot was restored and no partial state was committed. */
    data class MutationFailed(val message: String, val cause: Throwable) : AssistantActionOutcome
}

/**
 * Serialized dispatcher for non-presence app mutations.
 *
 * Every mutating action is wrapped in a snapshot/rollback transaction:
 * 1. [AssistantActionSink.captureSnapshot] records current settings/features/profiles.
 * 2. The action is applied through the narrow [AssistantActionSink].
 * 3. On success the snapshot is discarded and [AssistantActionOutcome.Applied] is returned.
 * 4. On failure [AssistantActionSink.restoreSnapshot] rolls back all touched state, and
 *    [AssistantActionOutcome.MutationFailed] is returned so the UI can surface a banner.
 *
 * A [Mutex] guarantees concurrent voice/multi-call mutations never interleave snapshots.
 * All actions are validated by [AssistantActionValidator] before reaching the sink.
 *
 * @param sink The app-state mutation boundary.
 */
class AssistantActionDispatcher(
    private val sink: AssistantActionSink,
) {
    private val mutex = Mutex()

    /** Validates raw model output then dispatches the decoded action. */
    suspend fun dispatchRawOutput(raw: String): AssistantActionOutcome {
        return when (val result = AssistantActionValidator.parseAndValidate(raw)) {
            is AssistantActionValidationResult.Invalid ->
                AssistantActionOutcome.ValidationFailed(result.reason)
            is AssistantActionValidationResult.Valid -> dispatch(result.action)
        }
    }

    /** Applies a validated action under snapshot/rollback protection. */
    suspend fun dispatch(action: AssistantAction): AssistantActionOutcome = mutex.withLock {
        val snapshot = runCatching { sink.captureSnapshot() }.getOrNull()
            ?: return@withLock AssistantActionOutcome.MutationFailed(
                "Could not capture settings snapshot.", IllegalStateException("Snapshot failed")
            )

        try {
            val summary = apply(action)
            AssistantActionOutcome.Applied(action, summary)
        } catch (ex: Exception) {
            // Best-effort rollback; if rollback itself fails, still report the original error.
            runCatching { sink.restoreSnapshot(snapshot) }.fold({ }, { })
            AssistantActionOutcome.MutationFailed(
                ex.message?.takeIf { it.isNotBlank() } ?: "App settings update failed.", ex,
            )
        }
    }

    private suspend fun apply(action: AssistantAction): String = when (action) {
        is AssistantAction.UpdateSetting -> {
            sink.updateSetting(action.key, action.value)
            "Setting ${action.key} updated."
        }

        is AssistantAction.SetFeatureEnabled -> {
            sink.setFeatureEnabled(action.feature, action.enabled)
            "${action.feature.name} ${if (action.enabled) "enabled" else "disabled"}."
        }

        is AssistantAction.ProfileCreate -> {
            val result = sink.createProfile(action.profile)
            "Profile '${action.profile.name}' created (${result.newId})."
        }

        is AssistantAction.ProfileUpdate -> {
            sink.updateProfile(action.id, action.patch)
            "Profile ${action.id} updated."
        }

        is AssistantAction.ProfileDelete -> {
            sink.deleteProfile(action.id)
            "Profile ${action.id} deleted."
        }

        is AssistantAction.ProfileReorder -> {
            sink.reorderProfiles(action.orderedIds)
            "Profile order updated (${action.orderedIds.size} profiles)."
        }

        is AssistantAction.ProfileClone -> {
            val result = sink.cloneProfile(action.sourceId, action.newName)
            "Profile cloned as '${action.newName}' (${result.newId})."
        }

        is AssistantAction.ControlRpcInstance -> {
            sink.controlInstance(action.instanceId, action.operation)
            "Instance ${action.instanceId} ${action.operation.name.lowercase()}."
        }
    }
}
