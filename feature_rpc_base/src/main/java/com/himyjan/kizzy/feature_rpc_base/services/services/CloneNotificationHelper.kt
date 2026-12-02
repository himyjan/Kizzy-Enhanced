package com.himyjan.kizzy.feature_rpc_base.services

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import com.himyjan.kizzy.feature_rpc_base.Constants
import kotlin.math.abs

object CloneNotificationHelper {

    fun notificationIdFor(instanceId: String): Int =
        Constants.NOTIFICATION_ID_CLONE_BASE + (abs(instanceId.hashCode()) % 100_000)

    fun show(
        context: Context,
        notificationManager: NotificationManager?,
        serviceClass: Class<*>,
        instanceId: String,
        label: String,
        content: String,
        iconRes: Int,
    ) {
        val manager = notificationManager
            ?: context.getSystemService(NotificationManager::class.java)
            ?: return

        val removeIntent = Intent(context, serviceClass).apply {
            action = Constants.ACTION_REMOVE_INSTANCE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        val requestCode = notificationIdFor(instanceId)
        val pendingRemove = PendingIntent.getService(
            context,
            requestCode,
            removeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, Constants.CHANNEL_ID_RPC_INSTANCES)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        val notificationBuilder = builder
            .setContentTitle(label)
            .setContentText(content)
            .setSmallIcon(iconRes)
            .setOngoing(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            notificationBuilder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                    Constants.ACTION_REMOVE_INSTANCE,
                    pendingRemove,
                ).build(),
            )
        } else {
            @Suppress("DEPRECATION")
            notificationBuilder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                Constants.ACTION_REMOVE_INSTANCE,
                pendingRemove,
            )
        }

        manager.notify(requestCode, notificationBuilder.build())
    }

    fun cancel(notificationManager: NotificationManager?, instanceId: String) {
        notificationManager?.cancel(notificationIdFor(instanceId))
    }
}
