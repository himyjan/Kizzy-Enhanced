package com.himyjan.kizzy.data.di

import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import jakarta.inject.Singleton

/**
 * Provides an injectable [elapsedRealtimeMs] time source for unit-testable time
 * comparisons (e.g. update-check cooldown).
 *
 * Uses [android.os.SystemClock.elapsedRealtime] because it is monotonic and is
 * not affected by system time changes made by the user or network time sync,
 * which makes it safe for elapsed-time calculations such as update cooldowns
 * and cache TTLs.
 */
@Module
@InstallIn(SingletonComponent::class)
object TimeProviderModule {

    @Provides
    @Singleton
    fun provideElapsedRealtimeMs(): () -> Long = SystemClock::elapsedRealtime
}
