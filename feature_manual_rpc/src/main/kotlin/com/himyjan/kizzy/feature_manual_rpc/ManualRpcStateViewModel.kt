package com.himyjan.kizzy.feature_manual_rpc

import androidx.lifecycle.ViewModel
import com.himyjan.kizzy.feature_rpc_base.services.ManualRpcRepository
import com.himyjan.kizzy.feature_rpc_base.services.ManualRpcServiceState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/**
 * ViewModel exposing the process-scoped Manual RPC state store to Compose.
 *
 * Holds no [Context], no service pointer, and no live `KizzyRPC` sessions — it only reads
 * immutable [ManualRpcServiceState] snapshots and forwards commands to [ManualRpcRepository].
 * Because the repository/store are `@Singleton` in `SingletonComponent`, this ViewModel
 * and [com.himyjan.kizzy.feature_rpc_base.services.ManualRpcService] observe the exact
 * same flow without service binding.
 */
@HiltViewModel
class ManualRpcStateViewModel @Inject constructor(
    private val repository: ManualRpcRepository,
) : ViewModel() {

    /** Immutable snapshots mirrored from the service lifecycle. */
    val serviceState: StateFlow<ManualRpcServiceState> = repository.serviceState

    fun onAddInstance(instanceId: String) = repository.addInstance(instanceId)
    fun onRemoveInstance(instanceId: String) = repository.removeInstance(instanceId)
}
