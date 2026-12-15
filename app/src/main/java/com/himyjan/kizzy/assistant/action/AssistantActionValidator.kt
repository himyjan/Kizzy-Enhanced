/*
 *
 * ******************************************************************
 * *  *  * AssistantActionValidator.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.action

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Outcome of parsing and validating raw model output as an [AssistantAction]. */
sealed interface AssistantActionValidationResult {
    /** A well-formed, normalized action safe to dispatch. */
    data class Valid(val action: AssistantAction) : AssistantActionValidationResult
    /** A rejected action with a user-facing reason. */
    data class Invalid(val reason: String) : AssistantActionValidationResult
}

/**
 * Strict validator for [AssistantAction] JSON emitted by the local model.
 *
 * Safety guarantees:
 * - **Out-of-scope rejection**: any text containing auth/scrobbling login/logout tokens is
 *   rejected before parsing, so credential or account mutations can never be requested.
 * - **Allow-listed settings/features/instances**: only keys in [ALLOWED_SETTING_KEYS], features
 *   in [AssistantFeature], and ids matching [SAFE_ID] may be mutated.
 * - **Bounded strings**: names/details/state are trimmed, control characters stripped, and
 *   clamped to 128 chars; ids are limited to `[A-Za-z0-9_.-]{1,64}`.
 * - **Strict decoding**: unknown keys, wrong types, and unsupported enums are rejected.
 */
object AssistantActionValidator {

    private const val MAX_TEXT = 128
    private const val MAX_VALUE = 256

    /** Preference keys the model may update. Auth/token/scrobble keys are intentionally absent. */
    val ALLOWED_SETTING_KEYS: Set<String> = setOf(
        "show_cover_art",
        "show_channel_icon",
        "enable_timestamps",
        "activity_type",
        "hide_on_pause",
        "large_text",
    )

    /** Built-in/cloned instance ids are restricted to a safe character set. */
    private val SAFE_ID = Regex("[A-Za-z0-9_.-]{1,64}")

    val jsonParser: Json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        encodeDefaults = true
    }

    /**
     * Extracts a JSON object from fenced/prose-wrapped output, rejects out-of-scope requests,
     * strictly decodes, then validates/normalizes.
     */
    fun parseAndValidate(raw: String): AssistantActionValidationResult {
        if (containsOutOfScopeToken(raw)) {
            return AssistantActionValidationResult.Invalid(
                "Authentication and scrobbling login/logout are not available to the assistant."
            )
        }
        val cleaned = extractJsonObject(raw)
            ?: return AssistantActionValidationResult.Invalid("Model output did not contain a JSON object.")

        val decoded = try {
            jsonParser.decodeFromString<AssistantAction>(cleaned)
        } catch (ex: SerializationException) {
            return AssistantActionValidationResult.Invalid("Invalid AssistantAction JSON: ${ex.message}")
        } catch (ex: IllegalArgumentException) {
            return AssistantActionValidationResult.Invalid("Unsupported action or enum value: ${ex.message}")
        }
        return validate(decoded)
    }

    /** Validates and normalizes an already-decoded action. */
    fun validate(action: AssistantAction): AssistantActionValidationResult = when (action) {
        is AssistantAction.UpdateSetting -> {
            if (action.key !in ALLOWED_SETTING_KEYS) {
                AssistantActionValidationResult.Invalid("Setting '${action.key}' is not assistant-editable.")
            } else {
                AssistantActionValidationResult.Valid(
                    action.copy(key = action.key, value = sanitize(action.value, MAX_VALUE) ?: "")
                )
            }
        }

        is AssistantAction.SetFeatureEnabled -> AssistantActionValidationResult.Valid(action)

        is AssistantAction.ProfileCreate -> {
            val name = sanitize(action.profile.name, MAX_TEXT)
            if (name.isNullOrEmpty()) {
                AssistantActionValidationResult.Invalid("Profile name must not be blank.")
            } else if (action.profile.type !in PROFILE_TYPES) {
                AssistantActionValidationResult.Invalid("Unsupported profile type '${action.profile.type}'.")
            } else {
                AssistantActionValidationResult.Valid(
                    action.copy(
                        profile = action.profile.copy(
                            name = name,
                            details = sanitize(action.profile.details, MAX_TEXT).orEmpty(),
                            state = sanitize(action.profile.state, MAX_TEXT).orEmpty(),
                            activityType = normalizeActivityType(action.profile.activityType),
                        )
                    )
                )
            }
        }

        is AssistantAction.ProfileUpdate -> {
            if (!SAFE_ID.matches(action.id)) {
                AssistantActionValidationResult.Invalid("Invalid profile id.")
            } else if (action.patch.name == null && action.patch.details == null &&
                action.patch.state == null && action.patch.activityType == null
            ) {
                AssistantActionValidationResult.Invalid("Profile update must include at least one field.")
            } else {
                AssistantActionValidationResult.Valid(
                    action.copy(
                        patch = ProfilePatch(
                            name = sanitize(action.patch.name, MAX_TEXT),
                            details = sanitize(action.patch.details, MAX_TEXT),
                            state = sanitize(action.patch.state, MAX_TEXT),
                            activityType = action.patch.activityType?.let(::normalizeActivityType),
                        )
                    )
                )
            }
        }

        is AssistantAction.ProfileDelete, is AssistantAction.ProfileClone -> {
            val id = when (action) {
                is AssistantAction.ProfileDelete -> action.id
                is AssistantAction.ProfileClone -> action.sourceId
                else -> ""
            }
            if (!SAFE_ID.matches(id)) {
                AssistantActionValidationResult.Invalid("Invalid profile id.")
            } else if (action is AssistantAction.ProfileClone) {
                val name = sanitize(action.newName, MAX_TEXT)
                if (name.isNullOrEmpty()) {
                    AssistantActionValidationResult.Invalid("Clone name must not be blank.")
                } else {
                    AssistantActionValidationResult.Valid(action.copy(newName = name))
                }
            } else {
                AssistantActionValidationResult.Valid(action)
            }
        }

        is AssistantAction.ProfileReorder -> {
            if (action.orderedIds.isEmpty() || action.orderedIds.any { !SAFE_ID.matches(it) }) {
                AssistantActionValidationResult.Invalid("Reorder requires a non-empty list of valid ids.")
            } else {
                AssistantActionValidationResult.Valid(action)
            }
        }

        is AssistantAction.ControlRpcInstance -> {
            if (!SAFE_ID.matches(action.instanceId)) {
                AssistantActionValidationResult.Invalid("Invalid RPC instance id.")
            } else {
                AssistantActionValidationResult.Valid(action)
            }
        }
    }

    private fun containsOutOfScopeToken(raw: String): Boolean {
        val lower = raw.lowercase()
        return OUT_OF_SCOPE_TOKENS.any { lower.contains(it) }
    }

    private fun sanitize(value: String?, max: Int): String? {
        val cleaned = value
            ?.replace(Regex("[\\p{Cntrl}&&[^\\t]]"), " ")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
        if (cleaned.isNullOrEmpty()) return null
        return if (cleaned.length <= max) cleaned else cleaned.take(max).trimEnd()
    }

    private fun normalizeActivityType(value: String): String {
        val normalized = sanitize(value, 32)?.uppercase() ?: "PLAYING"
        return if (normalized in ACTIVITY_TYPES) normalized else "PLAYING"
    }

    private fun extractJsonObject(raw: String): String? {
        val unwrapped = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = unwrapped.indexOf('{')
        val end = unwrapped.lastIndexOf('}')
        if (start == -1 || end == -1 || end <= start) return null
        return unwrapped.substring(start, end + 1)
    }

    private val PROFILE_TYPES = setOf("custom_rpc", "manual_rpc", "media_rpc")
    private val ACTIVITY_TYPES = setOf("PLAYING", "STREAMING", "LISTENING", "WATCHING", "COMPETING")
    private val OUT_OF_SCOPE_TOKENS = listOf(
        "login", "logout", "log in", "log out", "sign in", "sign out", "signin", "signout",
        "authenticate", "oauth", "token", "scrobble", "scrobbling", "lastfm", "last.fm",
        "listenbrainz", "credential", "password",
    )
}
