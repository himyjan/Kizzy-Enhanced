package com.himyjan.kizzy.widget

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidgetReceiver

class KizzyWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: com.himyjan.kizzy.widget.KizzyWidget = KizzyWidget()
}
