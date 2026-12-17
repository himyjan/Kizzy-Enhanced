/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * PreferenceApp.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  ******************************************************************
 *
 *
 */

package com.himyjan.kizzy.preference

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

object PreferenceConfig {
    lateinit var applicationScope: CoroutineScope

    /**
     * Application start-up hook.
     *
     * Only stores the [applicationScope] for later use. DataStore and SecurePrefs
     * initialization is deliberately deferred to [Prefs.initDataStore] which should
     * be called lazily (e.g. from a background coroutine) rather than blocking the
     * main thread during Application.onCreate.
     */
    fun apply(context: Context) {
        applicationScope = CoroutineScope(SupervisorJob())
        // NOTE: Prefs.initDataStore(context) is intentionally NOT called here.
        // Call Prefs.initDataStore(context) from a background coroutine when you are
        // ready to pay the DataStore / SecurePrefs initialization cost.
    }
}
