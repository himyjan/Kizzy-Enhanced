package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.feature_rpc_base.services.rocksky.RockskyScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.teal.TealScrobbleClient
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Provides AT Protocol scrobbler clients for the settings UI login flows. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ScrobblerClientsEntryPoint {
    fun tealScrobbleClient(): TealScrobbleClient
    fun rockskyScrobbleClient(): RockskyScrobbleClient
}
