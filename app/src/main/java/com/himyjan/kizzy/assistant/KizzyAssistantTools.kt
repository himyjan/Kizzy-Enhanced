/*
 *
 * ******************************************************************
 * *  *  * KizzyAssistantTools.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant

import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import com.google.ai.edge.litertlm.ToolSet
import com.himyjan.kizzy.data.rpc.CustomStatusInput
import com.himyjan.kizzy.data.rpc.KizzyRpcController

/**
 * LiteRT-LM [`ToolSet`] mirroring the exact same 5 core functions exposed via
 * Android AppFunctions [`KizzyAssistantFunctions`].
 *
 * Both tool sets delegate to the same [`KizzyRpcController`] methods, so Gemma 4 E2B
 * (via LiteRT-LM) and system Gemini (via AppFunctions) get identical semantics,
 * valid-value constraints, and concise confirmation strings.
 *
 * Parameter names and descriptions are kept explicit so small on-device models
 * reliably pick the right tool and pass well-formed arguments.
 */
class KizzyAssistantTools(
    private val rpcController: KizzyRpcController,
) : ToolSet {

    /**
     * Sets or updates a custom Discord Rich Presence activity immediately.
     * Use when the user asks to set or change their status.
     */
    @Tool(
        description = "Sets or updates a custom Discord Rich Presence activity immediately. Use when the user asks to set or change their status."
    )
    suspend fun setCustomStatus(
        @ToolParam(description = "Activity, game, or media title (e.g. 'Cyberpunk 2077').")
        title: String,
        @ToolParam(description = "Optional second line of status text (e.g. 'Night City').")
        details: String? = null,
        @ToolParam(description = "Optional third line or sub-label.")
        state: String? = null,
        @ToolParam(description = "Must be one of: PLAYING, STREAMING, LISTENING, WATCHING, COMPETING.")
        activityType: String = "PLAYING",
    ): String = rpcController.setCustomStatus(
        CustomStatusInput(
            title = title,
            details = details,
            state = state,
            activityType = activityType,
        )
    ).message

    /**
     * Activates a saved Kizzy preset by name in one step.
     * Use when the user asks to switch to a named preset.
     */
    @Tool(
        description = "Activates a saved Kizzy preset by name in one step. Use when the user asks to switch to a named preset."
    )
    suspend fun activatePreset(
        @ToolParam(description = "Name of the preset to activate (case-insensitive).")
        presetName: String,
    ): String = rpcController.activatePreset(presetName).message

    /**
     * Enables or disables a Kizzy background watcher.
     * Use when toggling media RPC, app detection, or manual RPC.
     */
    @Tool(
        description = "Enables or disables a Kizzy background watcher. Use when toggling media RPC, app detection, or manual RPC."
    )
    suspend fun setWatchMode(
        @ToolParam(description = "Must be one of: MEDIA_RPC, APP_DETECTION, MANUAL_RPC, EXPERIMENTAL.")
        mode: String,
        @ToolParam(description = "True to turn on, false to turn off.")
        enabled: Boolean,
    ): String = rpcController.setWatchMode(mode, enabled).message

    /**
     * Stops active Discord Rich Presence and clears the current status.
     */
    @Tool(
        description = "Stops active Discord Rich Presence and clears the current status."
    )
    suspend fun stopPresence(): String = rpcController.stopPresence().message

    /**
     * Reads the current Discord Rich Presence status and lists available presets.
     */
    @Tool(
        description = "Reads the current Discord Rich Presence status and lists available presets."
    )
    suspend fun getPresenceStatus(): String = rpcController.getPresenceStatus().message
}
