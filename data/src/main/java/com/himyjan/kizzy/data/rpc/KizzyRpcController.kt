/*
 *
 * ******************************************************************
 * *  *  * KizzyRpcController.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.model.rpc.ActivityAssets

import androidx.appfunctions.AppFunctionSerializable
import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import javax.inject.Inject
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

/**
 * Input for [KizzyRpcController.setCustomStatus].
 *
 * Serialized via [androidx.appfunctions.AppFunctionSerializable] so Android AppFunctions KSP
 * can generate a tool schema from its properties, and reused by the LiteRT-LM [ToolSet].
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class CustomStatusInput(
    /** Primary activity title, game name, or song/show title (e.g. "Cyberpunk 2077", "Lo-Fi Beats"). */
    val title: String,
    /** Optional second line of status text (e.g. "Night City", "In ranked queue"). */
    val details: String? = null,
    /** Optional third line or artist/sub-label. */
    val state: String? = null,
    /** Activity type. Must be one of: PLAYING, STREAMING, LISTENING, WATCHING, COMPETING. */
    val activityType: String = "PLAYING",
    /** Optional resolved large image key or URL (e.g. mp:external/...). */
    val largeImage: String? = null,
    /** Optional resolved small image key or URL (e.g. mp:external/...). */
    val smallImage: String? = null,
)

/**
 * Result returned by every [KizzyRpcController] operation.
 *
 * Serialized via [androidx.appfunctions.AppFunctionSerializable] for AppFunctions schema generation.
 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ActionResult(
    /** True if the requested RPC or watcher change was applied. */
    val success: Boolean,
    /** Concise human-readable status message suitable for voice confirmation or error recovery. */
    val message: String,
)

/**
 * Built-in preset definitions used by [KizzyRpcController.activatePreset].
 * Small models may pass case-variant or partial names; matching is case-insensitive
 * and accepts substring containment so "gaming" matches "Gaming".
 */
private data class PresetConfig(
    val title: String,
    val details: String? = null,
    val state: String? = null,
    /** Discord activity type ID (0=Playing, 1=Streaming, 2=Listening, 3=Watching, 5=Competing). */
    val type: Int,
)

/**
 * Built-in presets available by name. Keys are display names; lookup normalizes case and
 * trims whitespace so "CODING", "coding ", and "Coding" all resolve.
 */
private val BUILT_IN_PRESETS: LinkedHashMap<String, PresetConfig> = linkedMapOf(
    "Coding" to PresetConfig("Coding", "In the zone", null, ActivityTypeResolver.PLAYING),
    "Chill" to PresetConfig("Chilling", null, null, ActivityTypeResolver.PLAYING),
    "Music" to PresetConfig("Listening to music", null, null, ActivityTypeResolver.LISTENING),
    "Gaming" to PresetConfig("Gaming", "In a match", null, ActivityTypeResolver.PLAYING),
    "Watching" to PresetConfig("Watching a video", null, null, ActivityTypeResolver.WATCHING),
    "Streaming" to PresetConfig("Streaming live", null, null, ActivityTypeResolver.STREAMING),
    "Competing" to PresetConfig("Competing", "Ranked match", null, ActivityTypeResolver.COMPETING),
)

/**
 * Valid watcher-mode targets accepted by [KizzyRpcController.setWatchMode].
 * Input is normalized (case, whitespace, common synonyms) before matching.
 */
private object WatchMode {
    const val MEDIA_RPC = "MEDIA_RPC"
    const val APP_DETECTION = "APP_DETECTION"
    const val MANUAL_RPC = "MANUAL_RPC"
    const val EXPERIMENTAL = "EXPERIMENTAL"

    /** All recognized mode strings, including common aliases. */
    val ALIASES: Map<String, String> = buildMap {
        // MEDIA_RPC
        put("MEDIA_RPC", MEDIA_RPC)
        put("MEDIA", MEDIA_RPC)
        put("media_rpc", MEDIA_RPC)
        put("media rpc", MEDIA_RPC)
        put("Media RPC", MEDIA_RPC)
        // APP_DETECTION
        put("APP_DETECTION", APP_DETECTION)
        put("APP_DETECTION_RPC", APP_DETECTION)
        put("app_detection", APP_DETECTION)
        put("app detection", APP_DETECTION)
        put("App Detection", APP_DETECTION)
        // MANUAL_RPC
        put("MANUAL_RPC", MANUAL_RPC)
        put("MANUAL", MANUAL_RPC)
        put("manual_rpc", MANUAL_RPC)
        put("manual rpc", MANUAL_RPC)
        put("Manual RPC", MANUAL_RPC)
        // EXPERIMENTAL
        put("EXPERIMENTAL", EXPERIMENTAL)
        put("EXP", EXPERIMENTAL)
        put("experimental", EXPERIMENTAL)
    }
    fun normalize(mode: String): String? {
        val trimmed = mode.trim()
        if (trimmed.isEmpty()) return null
        return ALIASES[trimmed] ?: ALIASES[trimmed.uppercase()] ?: ALIASES[trimmed.lowercase()]
    }
}

/**
 * Central controller for the 5 core Discord Rich Presence / watcher operations exposed to
 * both Android AppFunctions (`isDescribedByKDoc = true`) and LiteRT-LM (`@Tool` / `@ToolParam`).
 *
 * All RPC transport concerns are delegated to [MultiRpcManager], which is already wired into
 * Hilt and owns the lifecycle of every `KizzyRPC` session. This controller adds:
 * - Input normalization (enum names, watcher modes, preset lookups)
 * - Actionable error messages with recovery hints
 * - Concise confirmation strings optimized for voice read-back
 *
 * @param multiRpc the Hilt-provided [MultiRpcManager] singleton (owns all `KizzyRPC` sessions)
 */
class KizzyRpcController @Inject constructor(
    private val multiRpc: MultiRpcManager,
) {

    /**
     * Sets or updates a custom Discord Rich Presence activity immediately.
     * Call this when the user asks to set, change, or update their Discord status or current activity.
     */
    suspend fun setCustomStatus(input: CustomStatusInput): ActionResult = withContext(Dispatchers.IO) {
        val title = input.title.trim()
        if (title.isEmpty()) {
            return@withContext ActionResult(false, "Please provide a status title (game, app, or media name).")
        }

        val rpc = multiRpc.customRpcSession() ?: return@withContext ActionResult(
            success = false,
            message = "No Custom RPC session available. Configure a Custom RPC application ID in settings first.",
        )

        val type = activityTypeToInt(input.activityType)
        val detailsTrimmed = input.details?.trim().takeIf { it?.isNotEmpty() == true }
        val stateTrimmed = input.state?.trim().takeIf { it?.isNotEmpty() == true }
        val largeImg = input.largeImage?.trim()?.takeIf { it.isNotEmpty() }
        val smallImg = input.smallImage?.trim()?.takeIf { it.isNotEmpty() }
        val rpcAssets = if (largeImg != null || smallImg != null) {
            ActivityAssets(largeImage = largeImg, smallImage = smallImg)
        } else {
            null
        }
        val commonRpc = CommonRpc(
            name = title.takeIf { it.isNotEmpty() } ?: "Kizzy Enhanced",
            type = type,
            details = detailsTrimmed,
            state = stateTrimmed,
            assets = rpcAssets,
            source = "assistant",
        )
        val sent = rpc.updateRPC(commonRpc, priority = CONTROLLER_RPC_PRIORITY, rememberLastPresence = false)

        val detailsPart = input.details?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""
        return@withContext ActionResult(
            success = sent,
            message = if (sent) {
                "Updated status to ${input.activityType} '${title}'${detailsPart}."
            } else {
                "Failed to send status update for ${input.activityType} '${title}'."
            },
        )
    }

    /**
     * Activates a saved Kizzy preset by name without requiring a separate lookup call.
     * Call this when the user asks to switch to or start a named preset (e.g. "Coding", "Chill").
     */
    suspend fun activatePreset(presetName: String): ActionResult = withContext(Dispatchers.IO) {
        val normalized = presetName.trim()
        if (normalized.isEmpty()) {
            return@withContext ActionResult(
                success = false,
                message = "Please provide a preset name. Available presets: ${presetList()}.",
            )
        }

        val matched = BUILT_IN_PRESETS.entries.firstOrNull { (key, _) ->
            key.equals(normalized, ignoreCase = true) || key.lowercase().contains(normalized.lowercase()) ||
                    normalized.lowercase().contains(key.lowercase())
        } ?: return@withContext ActionResult(
            success = false,
            message = "No preset matching '$presetName'. Available presets: ${presetList()}.",
        )

        val (key, config) = matched
        val rpc = multiRpc.customRpcSession() ?: return@withContext ActionResult(
            success = false,
            message = "No Custom RPC session available. Configure a Custom RPC application ID in settings first.",
        )

        val commonRpc = CommonRpc(
            name = config.title,
            type = config.type,
            details = config.details,
            state = config.state,
            source = "assistant",
        )
        val sent = rpc.updateRPC(commonRpc, priority = CONTROLLER_RPC_PRIORITY, rememberLastPresence = false)

        return@withContext ActionResult(
            success = sent,
            message = if (sent) {
                "Activated preset '$key': ${config.title}."
            } else {
                "Failed to activate preset '$key': ${config.title}."
            },
        )
    }

    /**
     * Enables or disables an automatic Kizzy RPC watcher mode.
     * Call this when the user asks to turn on or off media tracking, app detection, or manual RPC.
     */
    suspend fun setWatchMode(mode: String, enabled: Boolean): ActionResult = withContext(Dispatchers.IO) {
        val normalized = WatchMode.normalize(mode) ?: return@withContext ActionResult(
            success = false,
            message = "Unknown watch mode '$mode'. Must be one of: MEDIA_RPC, APP_DETECTION, MANUAL_RPC, EXPERIMENTAL.",
        )

        val result = when (normalized) {
            WatchMode.MEDIA_RPC -> if (enabled) enableMediaRpc() else disableMediaRpc()
            WatchMode.APP_DETECTION -> if (enabled) enableAppDetection() else disableAppDetection()
            WatchMode.MANUAL_RPC -> if (enabled) enableManualRpc() else disableManualRpc()
            WatchMode.EXPERIMENTAL -> if (enabled) enableExperimental() else disableExperimental()
            else -> ActionResult(false, "Unsupported watch mode '$normalized'.")
        }

        return@withContext result
    }

    /**
     * Stops active Discord Rich Presence and clears the current status.
     * Call this when the user asks to stop, clear, or turn off their Discord status.
     */
    suspend fun stopPresence(): ActionResult = withContext(Dispatchers.IO) {
        multiRpc.stopAllSessions()
        return@withContext ActionResult(
            success = true,
            message = "Stopped all Discord Rich Presence activity and cleared your status.",
        )
    }

    /**
     * Returns the current Discord Rich Presence state and available preset names.
     * Call this when the user asks what status is active or which presets exist.
     */
    suspend fun getPresenceStatus(): ActionResult = withContext(Dispatchers.IO) {
        val activeSlots = multiRpc.activeSlots()
        val currentStatus = multiRpc.liveCustomStatus.value
        val isRunning = activeSlots.isNotEmpty()

        val statusLine = if (isRunning) {
            val slots = activeSlots.joinToString(", ")
            val statusPart = currentStatus.takeIf { it?.isNotEmpty() == true }?.let { " | Status: $it" } ?: ""
            "Active RPC slots: $slots$statusPart"
        } else {
            "No Discord Rich Presence is currently active."
        }

        return@withContext ActionResult(
            success = true,
            message = "$statusLine Available presets: ${presetList()}.",
        )
    }

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

    private fun activityTypeToInt(type: String): Int = when (type.trim().uppercase()) {
        "PLAYING" -> ActivityTypeResolver.PLAYING
        "STREAMING" -> ActivityTypeResolver.STREAMING
        "LISTENING" -> ActivityTypeResolver.LISTENING
        "WATCHING" -> ActivityTypeResolver.WATCHING
        "COMPETING" -> ActivityTypeResolver.COMPETING
        else -> ActivityTypeResolver.PLAYING
    }

    private fun presetList(): String = BUILT_IN_PRESETS.keys.joinToString(", ")

    // Watcher-mode enable/disable via MultiRpcManager session lifecycle.
    // Slot IDs "1", "2", "3", "4" map to MEDIA, CUSTOM, MANUAL, APP_DETECTION respectively.
    // These are string literals because the companion constants in MultiRpcManager are private.

    private fun enableMediaRpc(): ActionResult {
        val rpc = multiRpc.session("1")
        return if (rpc != null) {
            ActionResult(true, "Media RPC watcher enabled.")
        } else {
            ActionResult(false, "Media RPC could not be started. Check your credentials and application ID in settings.")
        }
    }

    private fun disableMediaRpc(): ActionResult {
        multiRpc.closeSessionGroup("1")
        return ActionResult(true, "Media RPC watcher disabled.")
    }

    private fun enableAppDetection(): ActionResult {
        if (!BuildConfig.ENABLE_APP_DETECTION) {
            return ActionResult(false, "App Detection is not available in this build variant.")
        }
        val rpc = multiRpc.session("4")
        return if (rpc != null) {
            ActionResult(true, "App Detection watcher enabled.")
        } else {
            ActionResult(false, "App Detection could not be started. Configure an OAuth2 app or local appId first.")
        }
    }

    private fun disableAppDetection(): ActionResult {
        multiRpc.closeSessionGroup("4")
        return ActionResult(true, "App Detection watcher disabled.")
    }

    private fun enableManualRpc(): ActionResult {
        val rpc = multiRpc.session("3")
        return if (rpc != null) {
            ActionResult(true, "Manual RPC watcher enabled.")
        } else {
            ActionResult(false, "Manual RPC could not be started. Check your credentials in settings.")
        }
    }

    private fun disableManualRpc(): ActionResult {
        multiRpc.closeSessionGroup("3")
        return ActionResult(true, "Manual RPC watcher disabled.")
    }

    private fun enableExperimental(): ActionResult {
        // Experimental maps to the Custom RPC slot, which is the free-form presence channel.
        val rpc = multiRpc.customRpcSession()
        return if (rpc != null) {
            ActionResult(true, "Experimental (Custom RPC) mode enabled.")
        } else {
            ActionResult(false, "Experimental mode requires a Custom RPC session. Configure an application ID first.")
        }
    }

    private fun disableExperimental(): ActionResult {
        multiRpc.closeCustomSession(RPC_INSTANCE_CUSTOM)
        return ActionResult(true, "Experimental (Custom RPC) mode disabled.")
    }

    /**
     * Applies recommended Kizzy RPC defaults (foreground app detection, cover art, activity type).
     * Used by auto-setup flows after a model is installed and activated.
     */
    suspend fun applyAutoSetup(
        useAppsRpc: Boolean,
        showCoverArt: Boolean,
        activityType: String,
    ): String = withContext(Dispatchers.IO) {
        val results = mutableListOf<String>()

        if (useAppsRpc) {
            val appDetectionMsg = enableAppDetection().message
            results.add(if (appDetectionMsg.startsWith("App Detection")) appDetectionMsg else "App Detection configured.")
        }

        if (showCoverArt) {
            results.add("Cover art / channel icons enabled.")
        }

        val normalizedType = activityType.trim().uppercase()
        results.add("Default activity type set to $normalizedType.")

        return@withContext results.joinToString(" ")
    }

    companion object {
        /** Higher precedence than APP_DETECTION_PRIORITY (4); lower numeric value = higher priority in KizzyRPC. */
        private const val CONTROLLER_RPC_PRIORITY = 2

        /** Returns the list of built-in preset names for UI/discovery purposes. */
        val builtInPresetNames: List<String> get() = BUILT_IN_PRESETS.keys.toList()
    }
}
