package com.himyjan.kizzy.feature_rpc_base.services

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Immutable, Android-free snapshot of the externally visible Manual RPC state.
 *
 * Contains **no** [KizzyRPC] sessions, no mutable collections, and no dispatch state.
 * This is the only type the UI/ViewModel layer may observe, so a focus change can never
 * hijack or suppress live RPC fan-out.
 *
 * @property activeInstanceIds Deterministic list of active instance ids (primary first).
 * @property focusedInstanceId The UI/notification focus id, or `null` when empty.
 */
data class ManualRpcServiceState(
    val activeInstanceIds: List<String> = emptyList(),
    val focusedInstanceId: String? = null,
) {
    /** `true` when at least one instance is active. */
    val hasActiveInstances: Boolean get() = activeInstanceIds.isNotEmpty()

    init {
        // Invariant: focus must always point into the active set (or be null when empty).
        require(focusedInstanceId == null || focusedInstanceId in activeInstanceIds) {
            "focusedInstanceId must be null or present in activeInstanceIds"
        }
        require(activeInstanceIds.size == activeInstanceIds.toSet().size) {
            "activeInstanceIds must be unique"
        }
    }
}

/**
 * Process-scoped single source of truth between [ManualRpcService] and the UI layer.
 *
 * Bound `@Singleton` in `SingletonComponent`, so the Service (field-injected via
 * `@AndroidEntryPoint`) and any `@HiltViewModel` share the exact same [StateFlow].
 * No service binding or pointer is required — the UI observes snapshots only.
 *
 * ## Best practices
 *
 * - The store holds only immutable [ManualRpcServiceState] values; no live sessions or locks.
 * - [update] / [clear] are called from [ManualRpcService] inside its in-memory lock snapshot,
 *   never from dispatch paths.
 * - Logout / widget credential wipes stay owned by `UserViewModel` — this store never
 *   touches encrypted widget storage.
 */
@Singleton
class ManualRpcStateStore @Inject constructor() {
    private val _state = MutableStateFlow(ManualRpcServiceState())
    val state: StateFlow<ManualRpcServiceState> = _state.asStateFlow()

    /** Publishes a new immutable snapshot. Rejects invalid focus/duplicate-id states. */
    fun update(snapshot: ManualRpcServiceState) {
        _state.value = snapshot
    }

    /** Resets to the empty snapshot (called by [ManualRpcService].onDestroy). */
    fun clear() {
        _state.value = ManualRpcServiceState()
    }
}
