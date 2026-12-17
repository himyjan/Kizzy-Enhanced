package com.himyjan.kizzy.data.di

import jakarta.inject.Qualifier
import kotlin.annotation.AnnotationRetention.BINARY

/**
 * Qualifier for service-scoped [kotlinx.coroutines.CoroutineScope] bindings.
 *
 * Distinguishes the ServiceComponent (service lifetime) CoroutineScope from
 * SingletonComponent (app lifetime) CoroutineScope bindings to avoid
 * Dagger duplicate-binding ambiguity.
 */
@Qualifier
@Retention(BINARY)
annotation class ServiceScope
