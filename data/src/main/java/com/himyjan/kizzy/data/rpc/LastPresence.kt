package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.preference.Prefs
import kotlinx.serialization.json.Json

/**
 * Persists and restores the latest [RpcConfig] snapshots for Media RPC and Manual RPC
 * so UI previews can display recent presence data after service stops.
 */
object LastPresence {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Saves the latest Media RPC [rpcConfig] snapshot to preferences.
     */
    fun rememberMedia(rpcConfig: RpcConfig) {
        try {
            Prefs[Prefs.LAST_RUN_MEDIA_RPC] = json.encodeToString(RpcConfig.serializer(), rpcConfig)
        } catch (_: Exception) {
            // Preview cache persistence is best-effort and must not disrupt RPC delivery.
        }
    }

    /**
     * Saves the latest Manual/Experimental RPC [rpcConfig] snapshot to preferences.
     */
    fun rememberExperimental(rpcConfig: RpcConfig) {
        try {
            Prefs[Prefs.LAST_RUN_MANUAL_RPC] = json.encodeToString(RpcConfig.serializer(), rpcConfig)
        } catch (_: Exception) {
            // Preview cache persistence is best-effort and must not disrupt RPC delivery.
        }
    }

    /**
     * Returns the last persisted Media RPC configuration, or `null` if unavailable or malformed.
     */
    fun media(): RpcConfig? = read(Prefs.LAST_RUN_MEDIA_RPC)

    /**
     * Returns the last persisted Manual/Experimental RPC configuration, or `null` if unavailable.
     */
    fun experimental(): RpcConfig? = read(Prefs.LAST_RUN_MANUAL_RPC)

    private fun read(key: String): RpcConfig? {
        val raw = Prefs[key, ""]
        if (raw.isBlank()) return null
        return try {
            json.decodeFromString(RpcConfig.serializer(), raw)
        } catch (_: Exception) {
            null
        }
    }
}