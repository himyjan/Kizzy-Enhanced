package com.himyjan.kizzy.assistant.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.tink.AeadSerializer
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Qualifies the application-lifetime [CoroutineScope] shared by singleton DataStore instances. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationDataStoreScope

/** Qualifies the Preferences [DataStore] dedicated to local AI model catalog metadata. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ModelCatalogDataStore

/**
 * Provides singleton Jetpack DataStore instances for Kizzy-Enhanced.
 *
 * - Uses an application-scoped [SupervisorJob] + [Dispatchers.IO] scope so persistence writes
 *   outlive ViewModel/Activity recreation and worker cancellation.
 * - Separates non-sensitive [Preferences] metadata from Tink AEAD (`AeadSerializer`) encryption
 *   for sensitive data.
 */
@Module
@InstallIn(SingletonComponent::class)
object DataStoreModule {

    private const val LEGACY_CATALOG_PREFS = "kizzy_litertlm_catalog_prefs"
    private const val CATALOG_DATASTORE_FILE = "kizzy_litertlm_catalog.preferences_pb"
    private const val TINK_KEYSET_PREFS = "kizzy_tink_keyset_prefs"
    private const val TINK_KEYSET_ALIAS = "kizzy_tink_aead_keyset"
    private const val TINK_KEYSET_URI = "android-keystore://$TINK_KEYSET_ALIAS"

    /**
     * Supplies an application-lifetime [CoroutineScope] backed by [SupervisorJob] and [Dispatchers.IO].
     */
    @Provides
    @Singleton
    @ApplicationDataStoreScope
    fun provideApplicationDataStoreScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Provides the [Preferences] [DataStore] for model catalog metadata, migrating existing
     * entries from [LEGACY_CATALOG_PREFS] on first access and recovering from file corruption.
     */
    @Provides
    @Singleton
    @ModelCatalogDataStore
    fun provideModelCatalogPreferencesDataStore(
        @ApplicationContext appContext: Context,
        @ApplicationDataStoreScope scope: CoroutineScope,
    ): DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler(
            produceNewData = { emptyPreferences() },
        ),
        migrations = listOf(
            // Preserve existing active_model_id and installed_version_* entries on first upgrade.
            SharedPreferencesMigration(
                context = appContext,
                sharedPreferencesName = LEGACY_CATALOG_PREFS,
            ),
        ),
        scope = scope,
        produceFile = {
            File(appContext.filesDir, "datastore/$CATALOG_DATASTORE_FILE")
        },
    )

    /**
     * Builds a Tink [Aead] primitive backed by Android Keystore so callers wrapping a
     * [Serializer] with [AeadSerializer] use hardware-backed AES256-GCM encryption.
     */
    @Provides
    @Singleton
    fun provideTinkAead(
        @ApplicationContext appContext: Context,
    ): Aead {
        // Register AEAD primitives before building or reading the Tink keyset.
        AeadConfig.register()
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(appContext, TINK_KEYSET_PREFS, null)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(TINK_KEYSET_URI)
            .build()
            .keysetHandle
        return keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    /**
     * Wraps [wrappedSerializer] in an [AeadSerializer] bound to a unique [associatedDataTag]
     * so ciphertexts cannot be swapped across different encrypted DataStore files.
     */
    fun <T> wrapWithAead(
        aead: Aead,
        wrappedSerializer: Serializer<T>,
        associatedDataTag: String,
    ): AeadSerializer<T> = AeadSerializer(
        aead = aead,
        wrappedSerializer = wrappedSerializer,
        associatedData = associatedDataTag.encodeToByteArray(),
    )
}
