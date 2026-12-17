/*
 *
 * ******************************************************************
 * *  *  * RpcCommand.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.rpc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Typed, bounded command schema for translating local LiteRT-LM voice output into
 * Discord Rich Presence mutations.
 *
 * Using a sealed hierarchy (rather than raw strings or untyped maps) guarantees that only
 * explicitly supported actions can reach the RPC bridge. Every field is optional-safe and
 * every enum uses a lowercase [SerialName] so the model can emit natural JSON values.
 *
 * The companion [RpcCommandValidator] validates and normalizes instances before dispatch,
 * so ungrounded image keys, out-of-range party sizes, or invalid countdown durations never
 * corrupt live presence state.
 */
@Serializable
sealed interface RpcCommand {

    /**
     * Starts or replaces the current activity.
     *
     * @property patch The bounded presence field changes to apply.
     * @property resetTimer Whether to anchor a fresh elapsed timer at dispatch time.
     * @property activateIfPaused Whether an active presence should be unpaused by this command.
     */
    @Serializable
    @SerialName("set_activity")
    data class SetActivity(
        val patch: PresencePatch,
        val resetTimer: Boolean = false,
        val activateIfPaused: Boolean = true,
    ) : RpcCommand

    /**
     * Merges selected fields into the current activity without replacing it wholesale.
     *
     * @property patch Only the fields that should change; null fields are ignored during merge.
     * @property preserveTimer Whether the existing start/end timestamps are retained.
     */
    @Serializable
    @SerialName("update_fields")
    data class UpdateFields(
        val patch: PresencePatch,
        val preserveTimer: Boolean = true,
    ) : RpcCommand

    /**
     * Selects a timer mode for the active presence.
     *
     * @property mode The desired [TimerMode].
     * @property durationSeconds Required only for [TimerMode.COUNTDOWN_SECONDS]; validated to `1..86400`.
     */
    @Serializable
    @SerialName("set_timer_mode")
    data class SetTimerMode(
        val mode: TimerMode,
        val durationSeconds: Long? = null,
    ) : RpcCommand

    /**
     * Clears the current activity while preserving any pause flag.
     *
     * @property reason Why the activity was cleared (audit / UI messaging).
     */
    @Serializable
    @SerialName("clear_activity")
    data class ClearActivity(
        val reason: ClearReason = ClearReason.USER_REQUEST,
    ) : RpcCommand

    /**
     * Pauses/hides or resumes/unhides presence without discarding activity metadata.
     *
     * @property paused True to pause/hide, false to resume/unhide.
     * @property source Identifier of the requester (e.g. "voice_assistant").
     */
    @Serializable
    @SerialName("set_paused")
    data class SetPaused(
        val paused: Boolean,
        val source: String = "voice_assistant",
    ) : RpcCommand
}

/**
 * A bounded set of Rich Presence field updates. All fields are nullable so partial patches
 * can be merged safely. Strings are sanitized/clamped by [RpcCommandValidator], and party
 * sizes must be provided as a valid pair.
 */
@Serializable
data class PresencePatch(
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
)

/** Discord activity type values the model is allowed to emit. */
@Serializable
enum class RpcActivityType {
    @SerialName("playing") PLAYING,
    @SerialName("listening") LISTENING,
    @SerialName("watching") WATCHING,
    @SerialName("competing") COMPETING,
    @SerialName("custom") CUSTOM,
}

/** Timer behavior for the active presence. */
@Serializable
enum class TimerMode {
    @SerialName("elapsed_from_now") ELAPSED_FROM_NOW,
    @SerialName("countdown_seconds") COUNTDOWN_SECONDS,
    @SerialName("none") NONE,
}

/** Reasons an activity may be cleared, used for UI confirmation and pause coordination. */
@Serializable
enum class ClearReason {
    @SerialName("user_request") USER_REQUEST,
    @SerialName("session_ended") SESSION_ENDED,
    @SerialName("media_paused") MEDIA_PAUSED,
}
