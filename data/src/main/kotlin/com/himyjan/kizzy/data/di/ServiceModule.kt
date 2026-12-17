package com.himyjan.kizzy.data.di

import com.himyjan.kizzy.domain.interfaces.LogTags
import android.util.Log
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.components.ServiceComponent
import dagger.hilt.android.scopes.ServiceScoped
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

@Module
@InstallIn(ServiceComponent::class)
object ServiceModule {

    @Provides
    @ServiceScoped
    @ServiceScope
    fun providesCoroutineScope(): CoroutineScope {
        val handler = CoroutineExceptionHandler { _, exception ->
            Log.e(LogTags.COROUTINE, "Uncaught coroutine exception", exception)
        }
        return CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
    }
}