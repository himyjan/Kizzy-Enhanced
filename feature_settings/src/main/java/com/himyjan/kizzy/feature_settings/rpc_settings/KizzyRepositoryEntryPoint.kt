package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.domain.repository.KizzyRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Exposes the singleton [KizzyRepository] to the settings UI so default cover art
 * images picked from the gallery can be uploaded to the Kizzy Cloudflare worker
 * (Discord v9 / Cloudflare external-assets pipeline) and stored as resolved
 * `mp:external/...` asset keys instead of raw `content://` URIs that Discord
 * cannot render.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface KizzyRepositoryEntryPoint {
    fun repository(): KizzyRepository
}
