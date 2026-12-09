package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.data.rpc.MultiRpcManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Allows the settings UI to reach the singleton [MultiRpcManager] so switching
 * the connection method to Local Discord App can tear down stale sessions and
 * establish a fresh Binder session immediately.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface LocalRpcEntryPoint {
    fun multiRpcManager(): MultiRpcManager
}
