package com.himyjan.kizzy.data.di

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Qualifier

// Qualifies listener ComponentName so feature_rpc_base supplies NotificationListener without circular deps.
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class MediaListenerComponent

// Marker module in data keeping the @MediaListenerComponent qualifier in the data layer.
@Module
@InstallIn(SingletonComponent::class)
object MediaDataModule
