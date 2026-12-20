package com.himyjan.kizzy.feature_rpc_base.services

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thin command repository for Manual RPC lifecycle intents.
 *
 * Keeps ViewModels free of [Context], `Intent` action strings, and service binding.
 * The repository never holds a [ManualRpcService] pointer — it only dispatches intents
 * and exposes the process-scoped [ManualRpcStateStore] snapshot flow.
 *
 * Commands are safe while the foreground service is starting, stopping, or being swiped
 * away: they rely on Android's service lifecycle, not a bound connection.
 */
@Singleton
class ManualRpcRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val stateStore: ManualRpcStateStore,
) {
    /** Immutable state snapshots mirrored from the service. */
    val serviceState: StateFlow<ManualRpcServiceState> = stateStore.state

    /** Adds (or re-focuses) a Manual RPC instance. */
    fun addInstance(instanceId: String) {
        if (instanceId.isBlank()) return
        val intent = Intent(context, ManualRpcService::class.java).apply {
            action = ManualRpcService.ACTION_ADD_INSTANCE
            putExtra(ManualRpcService.EXTRA_INSTANCE_ID, instanceId)
        }
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (_: Throwable) {
        }
    }

    /** Removes a single Manual RPC instance. */
    fun removeInstance(instanceId: String) {
        if (instanceId.isBlank()) return
        val intent = Intent(context, ManualRpcService::class.java).apply {
            action = ManualRpcService.ACTION_REMOVE_INSTANCE
            putExtra(ManualRpcService.EXTRA_INSTANCE_ID, instanceId)
        }
        try {
            context.startService(intent)
        } catch (_: Throwable) {
        }
    }
}
