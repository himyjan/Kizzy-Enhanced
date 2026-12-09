package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.data.rpc.MultiRpcManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Hilt entry point giving settings UI access to [MultiRpcManager] so switching
 * to Local RPC can stop stale sessions and establish a fresh Binder connection.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface LocalRpcEntryPoint {
    fun multiRpcManager(): MultiRpcManager
}