package com.zflip5.mirror

import android.content.Context
import android.graphics.Point
import android.os.Build
import android.view.Display
import android.hardware.display.DisplayManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DisplayInventory(private val context: Context) {
    fun buildReport(): String {
        val manager = context.getSystemService(DisplayManager::class.java)
        val displays = manager.displays
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
        return buildString {
            appendLine("Z Flip5 Mirror · 状态探测")
            appendLine("采集时间：$time")
            appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android：${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            appendLine("Build：${Build.DISPLAY}")
            appendLine("显示器数量：${displays.size}")
            appendLine()
            displays.forEachIndexed { index, display ->
                appendDisplay(index, display)
                appendLine()
            }
            appendLine(DeviceStateInventory(context).buildReport())
            appendLine("说明：本报告只读取 Android 公共 Display 信息；显示状态由独立的设备状态引擎控制。")
        }
    }

    private fun StringBuilder.appendDisplay(index: Int, display: Display) {
        val point = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(point)
        val displayContext = runCatching { context.createDisplayContext(display) }.getOrNull()
        val density = displayContext?.resources?.displayMetrics?.densityDpi
        val uniqueId = runCatching {
            display.javaClass.getMethod("getUniqueId").invoke(display)?.toString()
        }.getOrNull()
        appendLine("Display[$index]")
        appendLine("  ID：${display.displayId}")
        appendLine("  Unique ID：${uniqueId ?: "系统未公开 / 不可读取"}")
        appendLine("  名称：${display.name}")
        appendLine("  状态：${stateName(display.state)} (${display.state})")
        appendLine("  Rotation：${display.rotation}")
        appendLine("  Real size：${point.x} × ${point.y} px")
        appendLine("  Density：${density ?: "不可读取"} dpi")
        val mode = display.mode
        appendLine("  当前 Mode：${mode.physicalWidth} × ${mode.physicalHeight} px @ ${mode.refreshRate} Hz")
        appendLine("  Flags：${display.flags}")
    }

    private fun stateName(state: Int): String = when (state) {
        Display.STATE_OFF -> "OFF"
        Display.STATE_ON -> "ON"
        Display.STATE_DOZE -> "DOZE"
        Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
        Display.STATE_VR -> "VR"
        Display.STATE_ON_SUSPEND -> "ON_SUSPEND"
        else -> "UNKNOWN"
    }
}
