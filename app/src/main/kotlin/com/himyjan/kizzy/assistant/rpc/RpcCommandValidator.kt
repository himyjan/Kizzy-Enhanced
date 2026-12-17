/*
 *
 * ******************************************************************
 * *  *  * RpcCommandValidator.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.rpc

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Outcome of parsing and validating raw LiteRT-LM output.
 */
sealed interface RpcValidationResult {
    /** A well-formed, normalized command safe to dispatch. */
    data class Valid(val command: RpcCommand) : RpcValidationResult
    /** A rejected command with a human-readable reason suitable for a Snackbar. */
    data class Invalid(val reason: String) : RpcValidationResult
}

/**
 * Strict parser and normalizer for [`RpcCommand`] JSON produced by the local model.
 *
 * Provides two layers of safety:
 * 1. **Schema validation**: strict (non-lenient) kotlinx.serialization decoding rejects unknown keys,
 *    wrong types, and unsupported enum values.
 * 2. **Domain validation**: sanitizes control characters and clamps field lengths, requires paired
 *    party sizes within `1..10000`, requires `durationSeconds` in `1..86400` for countdown timers,
 *    and rejects empty activity/field patches.
 *
 * Model output is often wrapped in prose or ```json fences; [extractJsonObject] tolerantly
 * locates the first balanced `{...}` block before strict decoding.
 */
object RpcCommandValidator {

    private const val MAX_NAME_LENGTH = 128
    private const val MAX_DETAIL_LENGTH = 128
    private const val MAX_STATE_LENGTH = 128
    private const val MAX_IMAGE_TEXT_LENGTH = 128
    private const val MAX_IMAGE_KEY_LENGTH = 64
    private const val MAX_MP_KEY_LENGTH = 256
    private const val MAX_COUNTDOWN_SECONDS = 86_400L

    /** Strict JSON parser: unknown keys and wrong types are rejected. */
    val jsonParser: Json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        encodeDefaults = true
    }

    /**
     * Extracts a JSON object from possibly fenced/prose-wrapped model output, decodes it strictly,
     * and validates/normalizes it.
     */
    fun parseAndValidate(rawJson: String): RpcValidationResult {
        val cleanedJson = extractJsonObject(rawJson)
            ?: return RpcValidationResult.Invalid("Model output did not contain a JSON object.")

        val decoded = try {
            jsonParser.decodeFromString<RpcCommand>(cleanedJson)
        } catch (ex: SerializationException) {
            return RpcValidationResult.Invalid("Invalid RpcCommand JSON: ${ex.message}")
        } catch (ex: IllegalArgumentException) {
            return RpcValidationResult.Invalid("Unsupported command or enum value: ${ex.message}")
        }

        return validate(decoded)
    }

    /** Validates and normalizes an already-decoded command. */
    fun validate(command: RpcCommand): RpcValidationResult = when (command) {
        is RpcCommand.SetActivity -> {
            when (val normalized = normalizePatch(command.patch)) {
                is PatchValidation.Error -> RpcValidationResult.Invalid(normalized.reason)
                is PatchValidation.Ok -> {
                    val patch = normalized.patch
                    val hasContent = !patch.details.isNullOrBlank() ||
                        !patch.state.isNullOrBlank() ||
                        !patch.name.isNullOrBlank()
                    if (!hasContent) {
                        RpcValidationResult.Invalid("set_activity requires at least name, details, or state.")
                    } else {
                        RpcValidationResult.Valid(command.copy(patch = patch))
                    }
                }
            }
        }

        is RpcCommand.UpdateFields -> {
            when (val normalized = normalizePatch(command.patch)) {
                is PatchValidation.Error -> RpcValidationResult.Invalid(normalized.reason)
                is PatchValidation.Ok -> {
                    if (normalized.patch.isEmpty()) {
                        RpcValidationResult.Invalid("update_fields must include at least one non-empty field.")
                    } else {
                        RpcValidationResult.Valid(command.copy(patch = normalized.patch))
                    }
                }
            }
        }

        is RpcCommand.SetTimerMode -> when (command.mode) {
            TimerMode.COUNTDOWN_SECONDS -> {
                val seconds = command.durationSeconds
                if (seconds == null || seconds <= 0L || seconds > MAX_COUNTDOWN_SECONDS) {
                    RpcValidationResult.Invalid(
                        "countdown_seconds requires durationSeconds between 1 and $MAX_COUNTDOWN_SECONDS."
                    )
                } else {
                    RpcValidationResult.Valid(command)
                }
            }
            TimerMode.ELAPSED_FROM_NOW, TimerMode.NONE ->
                RpcValidationResult.Valid(command.copy(durationSeconds = null))
        }

        is RpcCommand.ClearActivity, is RpcCommand.SetPaused -> RpcValidationResult.Valid(command)
    }

    private sealed interface PatchValidation {
        data class Ok(val patch: PresencePatch) : PatchValidation
        data class Error(val reason: String) : PatchValidation
    }

    private fun normalizePatch(patch: PresencePatch): PatchValidation {
        val partySize = patch.partySize
        val partyMax = patch.partyMax
        if (partySize != null || partyMax != null) {
            if (partySize == null || partyMax == null) {
                return PatchValidation.Error("partySize and partyMax must both be provided together.")
            }
            if (partySize < 1 || partyMax < partySize || partyMax > 10_000) {
                return PatchValidation.Error("Invalid party range: partySize=$partySize, partyMax=$partyMax.")
            }
        }

        return PatchValidation.Ok(
            PresencePatch(
                activityType = patch.activityType,
                name = sanitizeText(patch.name, MAX_NAME_LENGTH),
                details = sanitizeText(patch.details, MAX_DETAIL_LENGTH),
                state = sanitizeText(patch.state, MAX_STATE_LENGTH),
                largeImageKey = sanitizeKey(patch.largeImageKey, MAX_IMAGE_KEY_LENGTH),
                largeText = sanitizeText(patch.largeText, MAX_IMAGE_TEXT_LENGTH),
                smallImageKey = sanitizeKey(patch.smallImageKey, MAX_IMAGE_KEY_LENGTH),
                smallText = sanitizeText(patch.smallText, MAX_IMAGE_TEXT_LENGTH),
                partySize = partySize,
                partyMax = partyMax,
            )
        )
    }

    /** Strips control characters (except tab), collapses whitespace, trims, and clamps length. */
    private fun sanitizeText(value: String?, maxLength: Int): String? {
        val trimmed = value
            ?.replace(Regex("[\\p{Cntrl}&&[^\\t]]"), " ")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
        if (trimmed.isNullOrEmpty()) return null
        return if (trimmed.length <= maxLength) trimmed else trimmed.take(maxLength).trimEnd()
    }

    /** Allows Discord-safe asset keys (`[A-Za-z0-9_-]`) or validated `mp:` asset paths without `test.png`. */
    private fun sanitizeKey(value: String?, maxLength: Int): String? {
        val trimmed = value?.trim()
        if (trimmed.isNullOrEmpty()) return null
        if (trimmed.startsWith("mp:")) {
            if (trimmed.length <= 3 || trimmed.length > MAX_MP_KEY_LENGTH) return null
            if (trimmed.contains("test.png", ignoreCase = true)) return null
            if (trimmed.any { it.isISOControl() || it.isWhitespace() }) return null
            return trimmed
        }
        if (!trimmed.matches(Regex("[a-zA-Z0-9_-]{1,$maxLength}"))) return null
        return trimmed
    }

    /** Unwraps ``` fences and returns the first balanced `{...}` substring, or null. */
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

    private fun PresencePatch.isEmpty(): Boolean =
        activityType == null && name == null && details == null && state == null &&
            largeImageKey == null && largeText == null && smallImageKey == null && smallText == null &&
            partySize == null && partyMax == null
}
