/*
 *
 * ******************************************************************
 * *  *  * RpcCommandDispatcher.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.rpc

import com.himyjan.kizzy.assistant.bridge.VoiceAssistantBridge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Immutable snapshot of the currently active Rich Presence state held by the dispatcher.
 *
 * Timestamps are epoch seconds resolved at dispatch time (not guessed by the model), and
 * [isPaused] is preserved across field updates and clear operations.
 */
data class ActivePresenceState(
    val activityType: RpcActivityType? = null,
    val name: String? = null,
    val details: String? = null,
    val state: String? = null,
    val largeImageKey: String? = null,
    val largeText: String? = null,
    val smallImageKey: String? = null,
    val smallText: String? = null,
    val partySize: Int? = null,
    val partyMax: Int? = null,
    val timerMode: TimerMode = TimerMode.NONE,
    val startTimestampEpochSec: Long? = null,
    val endTimestampEpochSec: Long? = null,
    val isPaused: Boolean = false,
)

/** Outcome of applying a single command. */
sealed interface RpcDispatchOutcome {
    /** Command applied successfully; carries the command and the new committed state. */
    data class Applied(val command: RpcCommand, val presenceState: ActivePresenceState) : RpcDispatchOutcome
    /** Model output failed validation; no state or bridge mutation occurred. */
    data class ValidationFailed(val reason: String) : RpcDispatchOutcome
    /** Bridge rejected the mutation; the previous state was rolled back. */
    data class BridgeFailed(val message: String, val cause: Throwable) : RpcDispatchOutcome
}

/**
 * Deterministic state machine that validates raw model output, computes the next
 * [ActivePresenceState], applies it through [VoiceAssistantBridge], and commits only on success.
 *
 * Guarantees:
 * - All dispatches are serialized under [mutex] so concurrent voice/timer updates never
 *   interleave stale snapshots or race on timestamps.
 * - `currentState` advances **only after** the bridge call succeeds; a bridge failure returns
 *   [RpcDispatchOutcome.BridgeFailed] and rolls back the candidate state.
 * - `ELAPSED_FROM_NOW` / `COUNTDOWN_SECONDS` timestamps are resolved from [clockEpochSeconds]
 *   at dispatch time rather than relying on the model.
 *
 * @param assistantBridge The presence mutation boundary.
 * @param clockEpochSeconds Injectable clock (epoch seconds) for deterministic tests.
 * @param initialState Starting presence snapshot.
 */
class RpcCommandDispatcher(
    private val assistantBridge: VoiceAssistantBridge,
    private val clockEpochSeconds: () -> Long = { System.currentTimeMillis() / 1_000L },
    initialState: ActivePresenceState = ActivePresenceState(),
) {
    private val mutex = Mutex()
    private var currentState: ActivePresenceState = initialState

    /** Returns the last successfully committed presence snapshot. */
    fun currentPresenceState(): ActivePresenceState = currentState

    /** Validates raw model output then dispatches the decoded command. */
    suspend fun dispatchRawOutput(rawModelOutput: String): RpcDispatchOutcome {
        return when (val result = RpcCommandValidator.parseAndValidate(rawModelOutput)) {
            is RpcValidationResult.Invalid -> RpcDispatchOutcome.ValidationFailed(result.reason)
            is RpcValidationResult.Valid -> dispatchCommand(result.command)
        }
    }

    /** Computes and applies a validated command atomically. */
    suspend fun dispatchCommand(command: RpcCommand): RpcDispatchOutcome = mutex.withLock {
        val nowSec = clockEpochSeconds()
        val nextState = computeNextState(previous = currentState, command = command, nowSec = nowSec)

        try {
            applyToBridge(command = command, nextState = nextState)
            currentState = nextState
            RpcDispatchOutcome.Applied(command = command, presenceState = nextState)
        } catch (ex: Exception) {
            RpcDispatchOutcome.BridgeFailed(
                message = ex.message?.takeIf { it.isNotBlank() }
                    ?: "Failed to apply Discord Rich Presence update.",
                cause = ex,
            )
        }
    }

    private fun computeNextState(
        previous: ActivePresenceState,
        command: RpcCommand,
        nowSec: Long,
    ): ActivePresenceState = when (command) {
        is RpcCommand.SetActivity -> {
            val merged = previous.mergeWith(command.patch)
            val pausedAfter = if (command.activateIfPaused) false else previous.isPaused
            val (startSec, endSec, timerMode) =
                if (command.resetTimer || previous.startTimestampEpochSec == null) {
                    Triple(nowSec, null, TimerMode.ELAPSED_FROM_NOW)
                } else {
                    Triple(previous.startTimestampEpochSec, previous.endTimestampEpochSec, previous.timerMode)
                }
            merged.copy(
                timerMode = timerMode,
                startTimestampEpochSec = startSec,
                endTimestampEpochSec = endSec,
                isPaused = pausedAfter,
            )
        }

        is RpcCommand.UpdateFields -> {
            val merged = previous.mergeWith(command.patch)
            if (command.preserveTimer) {
                merged
            } else {
                merged.copy(
                    timerMode = TimerMode.ELAPSED_FROM_NOW,
                    startTimestampEpochSec = nowSec,
                    endTimestampEpochSec = null,
                )
            }
        }

        is RpcCommand.SetTimerMode -> when (command.mode) {
            TimerMode.NONE -> previous.copy(
                timerMode = TimerMode.NONE,
                startTimestampEpochSec = null,
                endTimestampEpochSec = null,
            )
            TimerMode.ELAPSED_FROM_NOW -> previous.copy(
                timerMode = TimerMode.ELAPSED_FROM_NOW,
                startTimestampEpochSec = nowSec,
                endTimestampEpochSec = null,
            )
            TimerMode.COUNTDOWN_SECONDS -> {
                val duration = checkNotNull(command.durationSeconds)
                previous.copy(
                    timerMode = TimerMode.COUNTDOWN_SECONDS,
                    startTimestampEpochSec = nowSec,
                    endTimestampEpochSec = nowSec + duration,
                )
            }
        }

        is RpcCommand.ClearActivity -> ActivePresenceState(isPaused = previous.isPaused)
        is RpcCommand.SetPaused -> previous.copy(isPaused = command.paused)
    }

    private suspend fun applyToBridge(command: RpcCommand, nextState: ActivePresenceState) {
        when (command) {
            is RpcCommand.ClearActivity -> assistantBridge.clearPresence(command.reason)
            is RpcCommand.SetPaused -> assistantBridge.setPresencePaused(command.paused, command.source)
            is RpcCommand.SetActivity,
            is RpcCommand.UpdateFields,
            is RpcCommand.SetTimerMode,
            -> {
                if (nextState.isPaused) {
                    assistantBridge.setPresencePaused(true, "voice_assistant")
                } else {
                    assistantBridge.publishPresenceState(nextState)
                }
            }
        }
    }

    private fun ActivePresenceState.mergeWith(patch: PresencePatch): ActivePresenceState = copy(
        activityType = patch.activityType ?: activityType,
        name = patch.name ?: name,
        details = patch.details ?: details,
        state = patch.state ?: state,
        largeImageKey = patch.largeImageKey ?: largeImageKey,
        largeText = patch.largeText ?: largeText,
        smallImageKey = patch.smallImageKey ?: smallImageKey,
        smallText = patch.smallText ?: smallText,
        partySize = patch.partySize ?: partySize,
        partyMax = patch.partyMax ?: partyMax,
    )
}
