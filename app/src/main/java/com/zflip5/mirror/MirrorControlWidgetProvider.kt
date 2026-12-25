package com.zflip5.mirror

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.RemoteViews

/** Independent Flex Window controls; display modes never enter the mirror rendering pipeline. */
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

            val innerOnlyIntent = modeIntent(context, ACTION_MODE_INNER_ONLY, STATE_INNER_ONLY)
            val outerOnlyIntent = modeIntent(context, ACTION_MODE_OUTER_ONLY, STATE_OUTER_ONLY)
            val dualIntent = modeIntent(context, ACTION_MODE_DUAL, STATE_DUAL)

            val startPending = pending(context, 7101, startIntent)
            val settingsPending = pending(context, 7102, settingsIntent)
            val systemSettingsPending = pending(context, 7103, systemSettingsIntent)
            val innerOnlyPending = pending(context, 7104, innerOnlyIntent)
            val outerOnlyPending = pending(context, 7105, outerOnlyIntent)
            val dualPending = pending(context, 7106, dualIntent)

            val views = RemoteViews(context.packageName, R.layout.widget_mirror_control).apply {
                setTextViewText(R.id.widget_mirror_status, label)
                setOnClickPendingIntent(R.id.widget_mirror_start, startPending)
                setOnClickPendingIntent(R.id.widget_mirror_settings, settingsPending)
                setOnClickPendingIntent(R.id.widget_mirror_system_settings, systemSettingsPending)
                setOnClickPendingIntent(R.id.widget_mirror_inner_only, innerOnlyPending)
                setOnClickPendingIntent(R.id.widget_mirror_outer_only, outerOnlyPending)
                setOnClickPendingIntent(R.id.widget_mirror_dual, dualPending)
            }
            manager.updateAppWidget(widgetId, views)
        }

        private fun modeIntent(context: Context, action: String, state: Int) =
            Intent(context, WidgetDeviceStateActivity::class.java).apply {
                this.action = action
                putExtra(WidgetDeviceStateActivity.EXTRA_STATE, state)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

        private fun pending(context: Context, requestCode: Int, intent: Intent) =
            PendingIntent.getActivity(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

        const val ACTION_WIDGET_START = "com.zflip5.mirror.widget.START_MIRROR"
        const val ACTION_WIDGET_SETTINGS = "com.zflip5.mirror.widget.OPEN_SETTINGS"
        const val ACTION_MODE_INNER_ONLY = "com.zflip5.mirror.widget.MODE_INNER_ONLY"
        const val ACTION_MODE_OUTER_ONLY = "com.zflip5.mirror.widget.MODE_OUTER_ONLY"
        const val ACTION_MODE_DUAL = "com.zflip5.mirror.widget.MODE_DUAL"

        const val STATE_OUTER_ONLY = 0
        const val STATE_INNER_ONLY = 3
        const val STATE_DUAL = 4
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
