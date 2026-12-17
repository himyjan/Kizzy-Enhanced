package com.himyjan.kizzy.data.di

import jakarta.inject.Qualifier
import kotlin.annotation.AnnotationRetention.BINARY

/**
 * Qualifier for application-wide [kotlinx.coroutines.CoroutineScope] bindings.
 *
 * Distinguishes the SingletonComponent (app lifetime) CoroutineScope from
 * ServiceComponent (service lifetime) CoroutineScope bindings to avoid
 * Dagger duplicate-binding ambiguity.
 */
@Qualifier
@Retention(BINARY)
annotation class ApplicationScope
