package com.zflip5.mirror

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process

/**
 * Read-only DeviceStateManager capability probe.
 *
 * It deliberately never invokes requestState/cancelStateRequest and never changes
 * the physical fold posture. The permission check describes the app process only;
 * it must not be confused with the separate Shizuku shell UID.
 */
class DeviceStateInventory(private val context: Context) {
    fun buildReport(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return "设备状态管理：当前 Android 版本低于 API 31，不支持公开 DeviceStateManager API。"
        }

        val controlPermission = "android.permission.CONTROL_DEVICE_STATE"
        val permissionGranted = runCatching {
            context.checkSelfPermission(controlPermission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        return runCatching {
            val managerClass = Class.forName("android.hardware.devicestate.DeviceStateManager")
            val manager = context.getSystemService("device_state")
                ?: return@runCatching buildString {
                    appendLine("设备状态管理（只读探测）")
                    appendLine("package=${context.packageName}")
                    appendLine("uid=${Process.myUid()}")
                    appendLine("CONTROL_DEVICE_STATE=${if (permissionGranted) "granted" else "denied"}")
                    appendLine("service=unavailable")
                    appendLine("说明：未请求或改变任何设备状态。")
                }
            val states = managerClass.getMethod("getSupportedDeviceStates").invoke(manager) as? List<*>
                ?: return@runCatching "设备状态管理：无法读取支持状态列表。"

            val stateLines = states.mapIndexed { index, state ->
                if (state == null) {
                    "[$index] null"
                } else {
                    val identifier = runCatching {
                        state.javaClass.getMethod("getIdentifier").invoke(state).toString()
                    }.getOrElse { "unavailable(${it.javaClass.simpleName})" }
                    "[$index] identifier=$identifier class=${state.javaClass.name} value=${state}"
                }
            }

            val requestMethods = managerClass.methods
                .filter { it.name == "requestState" || it.name == "cancelStateRequest" }
                .map { method ->
                    "${method.name}(${method.parameterTypes.joinToString { it.simpleName }})"
                }
                .distinct()
                .sorted()

            buildString {
                appendLine("设备状态管理（反射只读探测）")
                appendLine("package=${context.packageName}")
                appendLine("uid=${Process.myUid()}")
                appendLine("CONTROL_DEVICE_STATE=${if (permissionGranted) "granted" else "denied"}")
                appendLine("managerClass=${manager.javaClass.name}")
                appendLine("supportedStateCount=${states.size}")
                appendLine("[supported-states]")
                stateLines.forEach { appendLine(it) }
                appendLine("[request-api-signatures]")
                appendLine(requestMethods.joinToString().ifBlank { "应用进程未公开 requestState/cancelStateRequest 方法" })
                appendLine("说明：只检查接口与权限，不调用 requestState/cancelStateRequest，不改变折叠姿态。")
            }
        }.getOrElse {
            "设备状态管理读取失败：${it.javaClass.name}: ${it.message}"
        }
    }
}
