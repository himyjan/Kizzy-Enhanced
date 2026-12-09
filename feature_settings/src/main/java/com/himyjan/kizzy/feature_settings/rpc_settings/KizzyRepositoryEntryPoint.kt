package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.domain.repository.KizzyRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Hilt entry point exposing [KizzyRepository] to settings UI for uploading
 * default cover art assets into resolved external asset keys.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface KizzyRepositoryEntryPoint {
    fun repository(): KizzyRepository
}