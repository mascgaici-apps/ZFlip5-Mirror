package com.zflip5.mirror

import android.content.Context
import android.hardware.devicestate.DeviceStateManager
import android.os.Build

class DeviceStateInventory(private val context: Context) {
    fun buildReport(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return "设备状态管理：当前 Android 版本低于 API 31，不支持公开 DeviceStateManager API。"
        }

        return runCatching {
            val manager = context.getSystemService(DeviceStateManager::class.java)
                ?: return@runCatching "设备状态管理：系统未提供 DeviceStateManager。"
            val states = manager.supportedDeviceStates
            buildString {
                appendLine("设备状态管理（只读）")
                appendLine("支持状态数量：${states.size}")
                appendLine("支持状态 ID：${states.joinToString(", ") { it.identifier.toString() }}")
                appendLine("说明：这里只读取可请求状态列表，不会请求或改变折叠状态。")
            }
        }.getOrElse {
            "设备状态管理读取失败：${it.javaClass.simpleName}: ${it.message}"
        }
    }
}
