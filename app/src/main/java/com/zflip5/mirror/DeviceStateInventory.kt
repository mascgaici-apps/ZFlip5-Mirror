package com.zflip5.mirror

import android.content.Context
import android.os.Build

/**
 * DeviceStateManager is a system API on some Android releases/OEM builds.
 * Use reflection so the app remains compilable against the public SDK.
 */
class DeviceStateInventory(private val context: Context) {
    fun buildReport(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return "设备状态管理：当前 Android 版本低于 API 31，不支持公开 DeviceStateManager API。"
        }

        return runCatching {
            val managerClass = Class.forName("android.hardware.devicestate.DeviceStateManager")
            val manager = context.getSystemService("device_state")
                ?: return@runCatching "设备状态管理：系统未向应用公开 device_state 服务。"
            val states = managerClass.getMethod("getSupportedDeviceStates").invoke(manager) as? List<*>
                ?: return@runCatching "设备状态管理：无法读取支持状态列表。"
            val identifiers = states.mapNotNull { state ->
                state?.let {
                    runCatching {
                        it.javaClass.getMethod("getIdentifier").invoke(it).toString()
                    }.getOrNull()
                }
            }
            buildString {
                appendLine("设备状态管理（反射只读探测）")
                appendLine("支持状态数量：${states.size}")
                appendLine("支持状态 ID：${identifiers.joinToString(", ").ifBlank { "系统未公开或读取受限" }}")
                appendLine("说明：这里只读取可请求状态列表，不会请求或改变折叠状态。")
            }
        }.getOrElse {
            "设备状态管理读取失败：${it.javaClass.simpleName}: ${it.message}"
        }
    }
}
