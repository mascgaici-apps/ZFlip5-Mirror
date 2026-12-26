package com.zflip5.mirror

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.RemoteViews

/** Two direct actions for the Samsung cover-screen widget. */
class MirrorControlWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { id ->
            val mirrorIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val systemSettingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            val mirrorPending = PendingIntent.getActivity(
                context, 7101, mirrorIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val settingsPending = PendingIntent.getActivity(
                context, 7102, systemSettingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val views = RemoteViews(context.packageName, R.layout.widget_mirror_control).apply {
                setOnClickPendingIntent(R.id.widget_mirror_start, mirrorPending)
                setOnClickPendingIntent(R.id.widget_system_settings, settingsPending)
            }
            manager.updateAppWidget(id, views)
        }
    }
}
