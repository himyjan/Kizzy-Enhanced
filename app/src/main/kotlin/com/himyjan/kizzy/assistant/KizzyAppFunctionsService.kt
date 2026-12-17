/*
 *
 * ******************************************************************
 * *  *  * KizzyAppFunctionsService.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant

import android.content.Context
import androidx.annotation.RequiresApi
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import com.himyjan.kizzy.data.rpc.CustomStatusInput
import com.himyjan.kizzy.data.rpc.KizzyRpcController
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.assistant.action.AssistantAction
import com.himyjan.kizzy.assistant.action.AssistantActionDispatcher
import com.himyjan.kizzy.assistant.action.PrefsAssistantActionSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android AppFunctions service for Kizzy Enhanced.
 *
 * KSP generates a concrete subclass from this class via [AppFunctionServiceEntryPoint].
 * The generated class is registered in AndroidManifest.xml with
 * android.permission.BIND_APP_FUNCTION_SERVICE.
 *
 * Exposes the on-device system Gemini agent functions that let device AI control:
 * - Discord Rich Presence (set status, activate preset, stop presence, read status)
 * - RPC watchers (enable/disable media, manual, custom, app detection)
 * - Saved RPC profiles (create, update, delete, clone, reorder)
 * - RPC instance lifecycle (start, stop, restart instances)
 * - Allow-listed settings and feature flags
 *
 * Both this AppFunctions entry point and the LiteRT-LM [KizzyAssistantTools] delegate
 * to the same underlying controllers so Gemma 4 E2B and system Gemini have identical
 * semantics, valid-value constraints, and confirmation messages.
 */
@RequiresApi(36)
@AppFunctionServiceEntryPoint(
    serviceName = "KizzyAppFunctions",
    appFunctionXmlFileName = "kizzy_assistant_functions",
)
abstract class KizzyAppFunctionsService : AppFunctionService() {

    /** Lazily-initialized RPC controller (set by Application.onCreate via MultiRpcManagerHolder). */
    private val rpcController: KizzyRpcController by lazy {
        KizzyRpcController(
            requireNotNull(MultiRpcManagerHolder.instance) {
                "MultiRpcManager not initialized. App must set MultiRpcManagerHolder.instance in Application.onCreate()."
            }
        )
    }

    /** Lazily-initialized action sink backed by real preferences. */
    private val sink: PrefsAssistantActionSink by lazy {
        PrefsAssistantActionSink(
            applicationContext,
            requireNotNull(RpcManagerHolder.instance) {
                "RpcManager not initialized. App must set RpcManagerHolder.instance in Application.onCreate()."
            },
        )
    }

    /** Lazily-initialized action dispatcher with snapshot/rollback protection. */
    private val dispatcher: AssistantActionDispatcher by lazy {
        AssistantActionDispatcher(sink)
    }

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Discord Rich Presence control                                           │
    // └─────────────────────────────────────────────────────────────────────────┘

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun setCustomStatus(
        title: String,
        details: String?,
        state: String?,
        activityType: String,
        largeImage: String?,
        smallImage: String?,
    ): String = withContext(Dispatchers.IO) {
        val result = rpcController.setCustomStatus(
            CustomStatusInput(
                title = title,
                details = details,
                state = state,
                activityType = activityType,
                largeImage = largeImage,
                smallImage = smallImage,
            )
        )
        result.message
    }

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun activatePreset(presetName: String): String = withContext(Dispatchers.IO) {
        rpcController.activatePreset(presetName).message
    }

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun stopPresence(): String = withContext(Dispatchers.IO) {
        rpcController.stopPresence().message
    }

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getPresenceStatus(): String = withContext(Dispatchers.IO) {
        rpcController.getPresenceStatus().message
    }

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ RPC watcher control                                                     │
    // └─────────────────────────────────────────────────────────────────────────┘

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun setWatchMode(mode: String, enabled: Boolean): String = withContext(Dispatchers.IO) {
        rpcController.setWatchMode(mode, enabled).message
    }

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Settings and feature flags                                              │
    // └─────────────────────────────────────────────────────────────────────────┘

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun updateSetting(key: String, value: String): String = withContext(Dispatchers.IO) {
        dispatcher.dispatchRawOutput("""{"type":"update_setting","key":"$key","value":"$value"}""")
            .let { outcome ->
                when (outcome) {
                    is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.Applied -> outcome.summary
                    is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.ValidationFailed -> "Rejected: ${outcome.reason}"
                    is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.MutationFailed -> "Failed: ${outcome.message}"
                }
            }
    }

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun setFeatureEnabled(feature: String, enabled: Boolean): String = withContext(Dispatchers.IO) {
        val featureEnum = com.himyjan.kizzy.assistant.action.AssistantFeature.valueOf(feature.uppercase())
        dispatcher.dispatch(
            com.himyjan.kizzy.assistant.action.AssistantAction.SetFeatureEnabled(featureEnum, enabled)
        ).let { outcome ->
            when (outcome) {
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.Applied -> outcome.summary
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.ValidationFailed -> "Rejected: ${outcome.reason}"
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.MutationFailed -> "Failed: ${outcome.message}"
            }
        }
    }

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ Saved RPC profiles                                                      │
    // └─────────────────────────────────────────────────────────────────────────┘

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun createProfile(
        name: String,
        type: String?,
        details: String?,
        state: String?,
        activityType: String?,
    ): String = withContext(Dispatchers.IO) {
        val draft = com.himyjan.kizzy.assistant.action.ProfileDraft(
            name = name,
            type = type ?: "custom_rpc",
            details = details ?: "",
            state = state ?: "",
            activityType = activityType ?: "PLAYING",
        )
        dispatcher.dispatch(
            com.himyjan.kizzy.assistant.action.AssistantAction.ProfileCreate(draft)
        ).let { outcome ->
            when (outcome) {
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.Applied -> outcome.summary
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.ValidationFailed -> "Rejected: ${outcome.reason}"
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.MutationFailed -> "Failed: ${outcome.message}"
            }
        }
    }

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun updateProfile(
        id: String,
        name: String?,
        details: String?,
        state: String?,
        activityType: String?,
    ): String = withContext(Dispatchers.IO) {
        val patch = com.himyjan.kizzy.assistant.action.ProfilePatch(
            name = name,
            details = details,
            state = state,
            activityType = activityType,
        )
        dispatcher.dispatch(
            com.himyjan.kizzy.assistant.action.AssistantAction.ProfileUpdate(id, patch)
        ).let { outcome ->
            when (outcome) {
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.Applied -> outcome.summary
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.ValidationFailed -> "Rejected: ${outcome.reason}"
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.MutationFailed -> "Failed: ${outcome.message}"
            }
        }
    }

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun deleteProfile(id: String): String = withContext(Dispatchers.IO) {
        dispatcher.dispatch(
            com.himyjan.kizzy.assistant.action.AssistantAction.ProfileDelete(id)
        ).let { outcome ->
            when (outcome) {
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.Applied -> outcome.summary
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.ValidationFailed -> "Rejected: ${outcome.reason}"
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.MutationFailed -> "Failed: ${outcome.message}"
            }
        }
    }

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun cloneProfile(sourceId: String, newName: String): String = withContext(Dispatchers.IO) {
        dispatcher.dispatch(
            com.himyjan.kizzy.assistant.action.AssistantAction.ProfileClone(sourceId, newName)
        ).let { outcome ->
            when (outcome) {
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.Applied -> outcome.summary
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.ValidationFailed -> "Rejected: ${outcome.reason}"
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.MutationFailed -> "Failed: ${outcome.message}"
            }
        }
    }

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun reorderProfiles(orderedIds: List<String>): String = withContext(Dispatchers.IO) {
        dispatcher.dispatch(
            com.himyjan.kizzy.assistant.action.AssistantAction.ProfileReorder(orderedIds)
        ).let { outcome ->
            when (outcome) {
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.Applied -> outcome.summary
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.ValidationFailed -> "Rejected: ${outcome.reason}"
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.MutationFailed -> "Failed: ${outcome.message}"
            }
        }
    }

    // ┌─────────────────────────────────────────────────────────────────────────┐
    // │ RPC instance lifecycle                                                  │
    // └─────────────────────────────────────────────────────────────────────────┘

    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun controlRpcInstance(instanceId: String, operation: String): String = withContext(Dispatchers.IO) {
        val op = com.himyjan.kizzy.assistant.action.RpcInstanceOperation.valueOf(operation.uppercase())
        dispatcher.dispatch(
            com.himyjan.kizzy.assistant.action.AssistantAction.ControlRpcInstance(instanceId, op)
        ).let { outcome ->
            when (outcome) {
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.Applied -> outcome.summary
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.ValidationFailed -> "Rejected: ${outcome.reason}"
                is com.himyjan.kizzy.assistant.action.AssistantActionOutcome.MutationFailed -> "Failed: ${outcome.message}"
            }
        }
    }
}

/**
 * Holds a reference to the Hilt-injected [MultiRpcManager] so the AppFunctions service
 * (which is KSP-generated and not Hilt-injected) can access it.
 */
object MultiRpcManagerHolder {
    @Volatile
    var instance: com.himyjan.kizzy.data.rpc.MultiRpcManager? = null
}

/**
 * Holds a reference to the Hilt-injected [RpcManager] so the AppFunctions service
 * (which is KSP-generated and not Hilt-injected) can access it.
 */
object RpcManagerHolder {
    @Volatile
    var instance: RpcManager? = null
}
