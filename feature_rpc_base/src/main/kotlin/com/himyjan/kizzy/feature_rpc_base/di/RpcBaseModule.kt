/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * RpcBaseModule.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_rpc_base.di

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.services.NotificationListener
import com.himyjan.kizzy.resources.R
import dagger.Module
import dagger.hilt.components.SingletonComponent
import com.himyjan.kizzy.data.di.MediaListenerComponent
import javax.inject.Singleton
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.components.ServiceComponent
import dagger.hilt.android.qualifiers.ApplicationContext

@Module
@InstallIn(ServiceComponent::class)
object RpcBaseModule {

    @Provides
    fun providesComponentName(
        @ApplicationContext context: Context,
    ): ComponentName = ComponentName(context, NotificationListener::class.java)

    @Provides
    fun providesNotificationManager(
        @ApplicationContext context: Context,
    ): NotificationManager = context.getSystemService(NotificationManager::class.java)

    @Provides
    fun providesNotificationBuilder(
        @ApplicationContext context: Context,
        notificationManager: NotificationManager,
    ): Notification.Builder {
        val channel = NotificationChannel(
            Constants.CHANNEL_ID,
            Constants.CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = Constants.CHANNEL_DESCRIPTION
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
        return Notification.Builder(context, Constants.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_apps)
    }
}

@Module
@InstallIn(SingletonComponent::class)
object MediaListenerComponentModule {
    @Provides
    @Singleton
    @MediaListenerComponent
    fun providesMediaListenerComponentName(
        @ApplicationContext context: Context,
    ): ComponentName = ComponentName(context, NotificationListener::class.java)
}
