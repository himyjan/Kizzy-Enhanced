package com.my.kizzy.preference

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val Context.pauseHideDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pause_hide_rpc_prefs"
)

enum class RpcPauseSource {
    MEDIA_RPC,
    MANUAL_RPC_BUILTIN,
    CLONE_RPC,
}

object PauseHidePrefs {
    private val HIDE_RPC_ON_MEDIA_PAUSE =
        booleanPreferencesKey("hide_rpc_on_media_pause")
    private val HIDE_MANUAL_AND_CLONED_ON_PAUSE =
        booleanPreferencesKey("hide_manual_and_cloned_on_pause")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun hideRpcOnMediaPauseFlow(context: Context): Flow<Boolean> =
        context.applicationContext.pauseHideDataStore.data
            .map { prefs -> prefs[HIDE_RPC_ON_MEDIA_PAUSE] ?: false }
            .distinctUntilChanged()

    fun hideManualAndClonedOnPauseFlow(context: Context): Flow<Boolean> =
        context.applicationContext.pauseHideDataStore.data
            .map { prefs -> prefs[HIDE_MANUAL_AND_CLONED_ON_PAUSE] ?: false }
            .distinctUntilChanged()

    fun setHideRpcOnMediaPause(context: Context, enabled: Boolean) {
        scope.launch {
            context.applicationContext.pauseHideDataStore.edit { prefs ->
                prefs[HIDE_RPC_ON_MEDIA_PAUSE] = enabled
            }
        }
    }

    fun setHideManualAndClonedOnPause(context: Context, enabled: Boolean) {
        scope.launch {
            context.applicationContext.pauseHideDataStore.edit { prefs ->
                prefs[HIDE_MANUAL_AND_CLONED_ON_PAUSE] = enabled
            }
        }
    }
}
