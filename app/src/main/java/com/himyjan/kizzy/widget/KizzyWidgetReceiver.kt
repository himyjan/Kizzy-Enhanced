package com.himyjan.kizzy.widget

import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/**
 * BroadcastReceiver entry point registered in AndroidManifest.xml for [KizzyWidget].
 * Delegates widget lifecycle broadcasts to Jetpack Glance.
 */
class KizzyWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = KizzyWidget()
}