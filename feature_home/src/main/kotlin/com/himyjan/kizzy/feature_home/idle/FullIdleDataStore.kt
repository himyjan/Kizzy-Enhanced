package com.himyjan.kizzy.feature_home.idle

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.himyjan.kizzy.domain.idle.FullIdlePreferences
import com.himyjan.kizzy.domain.idle.FullIdleSnapshot
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private const val FULL_IDLE_DATASTORE_NAME = "full_idle_prefs"

/** Dedicated file: idle state never shares storage with widget or app preferences. */
private val Context.fullIdleDataStore: DataStore<Preferences> by preferencesDataStore(
    name = FULL_IDLE_DATASTORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

@Module
@InstallIn(SingletonComponent::class)
abstract class FullIdlePrefsModule {
    @Binds
    @Singleton
    abstract fun bindFullIdlePreferences(impl: DataStoreFullIdlePreferences): FullIdlePreferences

    companion object {
        @Provides
        @Singleton
        fun provideFullIdleDataStore(
            @ApplicationContext context: Context,
        ): DataStore<Preferences> = context.fullIdleDataStore
    }
}

/** Stores the paused flag and snapshot as a forward-compatible bitmask. */
@Singleton
class DataStoreFullIdlePreferences @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) : FullIdlePreferences {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private object Keys {
        val IS_FULL_IDLE = booleanPreferencesKey("full_idle_enabled")
        val SNAPSHOT_MASK = intPreferencesKey("full_idle_snapshot_mask")
    }

    override val isFullIdle: StateFlow<Boolean> = safeData()
        .map { it[Keys.IS_FULL_IDLE] ?: false }
        .distinctUntilChanged()
        .stateIn(appScope, SharingStarted.Eagerly, false)

    override val lastSnapshot: StateFlow<FullIdleSnapshot> = safeData()
        .map { decodeSnapshot(it[Keys.SNAPSHOT_MASK] ?: 0) }
        .distinctUntilChanged()
        .stateIn(appScope, SharingStarted.Eagerly, FullIdleSnapshot())

    private fun safeData() = dataStore.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }

    override suspend fun setFullIdle(paused: Boolean) {
        dataStore.edit { it[Keys.IS_FULL_IDLE] = paused }
    }

    override suspend fun saveSnapshot(snapshot: FullIdleSnapshot) {
        val mask = encodeSnapshot(snapshot)
        dataStore.edit { it[Keys.SNAPSHOT_MASK] = mask }
    }

    private fun encodeSnapshot(snapshot: FullIdleSnapshot): Int =
        FullIdleSnapshotCodec.encode(snapshot)

    private fun decodeSnapshot(mask: Int): FullIdleSnapshot =
        FullIdleSnapshotCodec.decode(mask)
}
