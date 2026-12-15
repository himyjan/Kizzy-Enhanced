/*
 *
 * ******************************************************************
 * *  *  * KizzyAssistantFunctions.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionSerializable
import androidx.appfunctions.AppFunctionServiceEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Android AppFunctions entry point for Kizzy Enhanced.
 *
 * Exposed to the system Gemini assistant (and any AppFunctions-compatible agent) via KSP
 * with `isDescribedByKDoc = true`. KSP reads KDoc from this class, its functions, parameters,
 * and the `@AppFunctionSerializable` data classes to generate the tool schema.
 *
 * All 5 functions delegate to [KizzyRpcController], so behavior is identical whether invoked
 * through AppFunctions, LiteRT-LM, or a direct Kotlin call.
 *
 * Hilt-injected: [KizzyRpcController] is provided by [AppModule].
 */
@AppFunctionServiceEntryPoint(
    serviceName = "KizzyAssistantFunctionsService",
    appFunctionXmlFileName = "app_functions",
)
class KizzyAssistantFunctions(
    private val rpcController: KizzyRpcController,
) {

    /**
     * Sets or updates a custom Discord Rich Presence activity immediately.
     * Call this when the user asks to set, change, or update their Discord status or current activity.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun setCustomStatus(
        input: CustomStatusInput,
    ): ActionResult = rpcController.setCustomStatus(input)

    /**
     * Activates a saved Kizzy preset by name without requiring a separate lookup call.
     * Call this when the user asks to switch to or start a named preset (e.g. "Coding", "Chill").
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun activatePreset(
        /** Exact or partial name of a configured preset (case-insensitive). */
        presetName: String,
    ): ActionResult = rpcController.activatePreset(presetName)

    /**
     * Enables or disables an automatic Kizzy RPC watcher mode.
     * Call this when the user asks to turn on or off media tracking, app detection, or experimental RPC.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun setWatchMode(
        /** Watcher target. Must be one of: MEDIA_RPC, APP_DETECTION, MANUAL_RPC, EXPERIMENTAL. */
        mode: String,
        /** True to enable the watcher, false to disable it. */
        enabled: Boolean,
    ): ActionResult = rpcController.setWatchMode(mode, enabled)

    /**
     * Stops active Discord Rich Presence and clears the current status.
     * Call this when the user asks to stop, clear, or turn off their Discord status.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun stopPresence(): ActionResult = rpcController.stopPresence()

    /**
     * Returns the current Discord Rich Presence state and available preset names.
     * Call this when the user asks what status is active or which presets exist.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getPresenceStatus(): ActionResult = rpcController.getPresenceStatus()
}
