package com.himyjan.kizzy.feature_rpc_base.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.himyjan.kizzy.feature_rpc_base.Constants
import kotlin.math.abs

/**
 * Helper for posting, updating, and cancelling ongoing notifications for cloned RPC instances.
 */
object CloneNotificationHelper {

    fun notificationIdFor(instanceId: String): Int =
        Constants.NOTIFICATION_ID_CLONE_BASE + (abs(instanceId.hashCode()) % 100_000)

    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Idempotent channel creation guarantees the channel exists on Android 8.0+
            // even if a service or helper posts before another component creates it.
            val channel = NotificationChannel(
                Constants.CHANNEL_ID_RPC_INSTANCES,
                "RPC Instances",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Notifications for active RPC instances"
            }
            manager.createNotificationChannel(channel)
        }
    }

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

        ensureChannel(manager)

        val requestCode = notificationIdFor(instanceId)
        val removeIntent = Intent(context, serviceClass).apply {
            action = Constants.ACTION_REMOVE_INSTANCE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        val pendingRemove = PendingIntent.getService(
            context,
            requestCode,
            removeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val removeAction = NotificationCompat.Action.Builder(
            IconCompat.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
            Constants.ACTION_REMOVE_INSTANCE,
            pendingRemove,
        ).build()

        val notification = NotificationCompat.Builder(context, Constants.CHANNEL_ID_RPC_INSTANCES)
            .setContentTitle(label)
            .setContentText(content)
            .setSmallIcon(iconRes)
            // Cloned-instance notifications should also open Kizzy when tapped.
            // The launch intent is resolved from this context, so the correct
            // install/flavour for the clone is used.
            .setContentIntent(context.appLaunchPendingIntent())
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(removeAction)
            .build()

        manager.notify(requestCode, notification)
    }

    fun cancel(notificationManager: NotificationManager?, instanceId: String) {
        notificationManager?.cancel(notificationIdFor(instanceId))
    }
}