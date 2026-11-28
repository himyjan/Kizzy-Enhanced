package com.my.kizzy.feature_rpc_base.utils

import android.content.Context
import com.my.kizzy.feature_rpc_base.RpcManager

/**
 * Stops only Media RPC while leaving other active RPC modes running.
 *
 * Delegates state updates to [RpcManager.stopRpcTypes] so persisted active RPC
 * flags, UI switch states, and running background services stay synchronized.
 */
fun Context.stopMediaRpcService() {
    RpcManager.getInstance(this).stopRpcTypes(setOf(RpcManager.RpcType.MediaRpc))
}