package com.zflip5.mirror

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.RemoteViews

/** Independent Flex Window controls; actions reuse the existing app entry points. */
class MirrorControlWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { updateWidget(context, manager, it) }
    }

    companion object {
        private const val STALE_AFTER_MS = 120_000L

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, MirrorControlWidgetProvider::class.java)
            manager.getAppWidgetIds(component).forEach { updateWidget(context, manager, it) }
        }

        private fun updateWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val prefs = context.getSharedPreferences(MirrorWidgetState.PREFERENCES, Context.MODE_PRIVATE)
            val state = prefs.getString(MirrorWidgetState.KEY_STATE, "unknown") ?: "unknown"
            val updatedAt = prefs.getLong(MirrorWidgetState.KEY_UPDATED_AT, 0L)
            val fresh = updatedAt > 0L && System.currentTimeMillis() - updatedAt <= STALE_AFTER_MS
            val label = when {
                state == "running" && fresh -> "镜像运行中"
                state == "starting" && fresh -> "正在连接镜像……"
                state == "stopped" && fresh -> "镜像未运行"
                else -> "状态未知，打开应用检查"
            }

            val startIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_WIDGET_START
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val settingsIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_WIDGET_SETTINGS
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val systemSettingsIntent = Intent(Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val forceOpenIntent = Intent(context, WidgetDeviceStateActivity::class.java)
                .setAction(WidgetDeviceStateActivity.ACTION_FORCE_OPEN)
                .putExtra(WidgetDeviceStateActivity.EXTRA_STATE, WidgetDeviceStateActivity.STATE_OPENED)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val forceClosedIntent = Intent(context, WidgetDeviceStateActivity::class.java)
                .setAction(WidgetDeviceStateActivity.ACTION_FORCE_CLOSED)
                .putExtra(WidgetDeviceStateActivity.EXTRA_STATE, WidgetDeviceStateActivity.STATE_CLOSED)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            val startPending = PendingIntent.getActivity(context, 7101, startIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val settingsPending = PendingIntent.getActivity(context, 7102, settingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val systemSettingsPending = PendingIntent.getActivity(context, 7103, systemSettingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val forceOpenPending = PendingIntent.getActivity(context, 7104, forceOpenIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val forceClosedPending = PendingIntent.getActivity(context, 7105, forceClosedIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

            val views = RemoteViews(context.packageName, R.layout.widget_mirror_control).apply {
                setTextViewText(R.id.widget_mirror_status, label)
                setOnClickPendingIntent(R.id.widget_mirror_start, startPending)
                setOnClickPendingIntent(R.id.widget_mirror_settings, settingsPending)
                setOnClickPendingIntent(R.id.widget_mirror_system_settings, systemSettingsPending)
                setOnClickPendingIntent(R.id.widget_mirror_force_open, forceOpenPending)
                setOnClickPendingIntent(R.id.widget_mirror_force_closed, forceClosedPending)
            }
            manager.updateAppWidget(widgetId, views)
        }

        const val ACTION_WIDGET_START = "com.zflip5.mirror.widget.START_MIRROR"
        const val ACTION_WIDGET_SETTINGS = "com.zflip5.mirror.widget.OPEN_SETTINGS"
    }
}

/** Only mirrors lifecycle facts already observed by CoverMirrorActivity. */
object MirrorWidgetState {
    const val PREFERENCES = "mirror_widget_state"
    const val KEY_STATE = "state"
    const val KEY_UPDATED_AT = "updated_at"

    fun publish(context: Context, state: String) {
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATE, state)
            .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
            .apply()
        MirrorControlWidgetProvider.updateAll(context.applicationContext)
    }
}
