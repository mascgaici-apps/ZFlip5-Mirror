package com.zflip5.mirror.displaystate

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display

/**
 * First-stage implementation: read-only capability discovery.
 *
 * It inventories active and disabled displays exposed by Android DisplayManager and,
 * where exposed, device posture states. It never invokes shell commands or hidden setters.
 */
class ReadOnlyDisplayStateController(
    context: Context
) : DisplayStateController {
    private val appContext = context.applicationContext

    override fun inspect(): DisplayStateInspection {
        val notes = mutableListOf<String>()
        val manager = appContext.getSystemService(DisplayManager::class.java)
        val displays = runCatching {
            val all = manager?.getDisplays(ALL_DISPLAYS_CATEGORY)
                ?: manager?.displays
                ?: emptyArray()
            all.distinctBy { it.displayId }.map { display -> display.toDescriptor() }
        }.onFailure {
            notes += "Display inventory read failed: ${it.javaClass.simpleName}: ${it.message}"
        }.getOrDefault(emptyList())

        if (manager == null) notes += "Android DisplayManager is not available."
        notes += "Inventory includes disabled displays when the OEM exposes them; presence does not grant permission to power-route a panel."
        notes += "Fold/posture states are not the same thing as physical panel power control."

        val postureStates = readPostureStates(notes)
        notes += "No mode transition is performed by this inspector."

        return DisplayStateInspection(
            displays = displays,
            devicePostureStates = postureStates,
            displayInventoryAvailable = manager != null,
            postureApiAvailable = postureStates.isNotEmpty(),
            transitionBackendVerified = false,
            notes = notes
        )
    }

    override fun requestMode(mode: DisplayMode): DisplayModeRequestResult =
        DisplayModeRequestResult.Unsupported(
            "屏幕状态模块目前处于只读能力验证阶段；尚未完成设备状态、镜像服务之间的协调验证，没有执行任何系统修改。"
        )

    private fun readPostureStates(notes: MutableList<String>): List<DevicePostureState> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            notes += "Device posture discovery requires Android 12 / API 31 or newer."
            return emptyList()
        }

        return runCatching {
            val managerClass = Class.forName("android.hardware.devicestate.DeviceStateManager")
            val manager = appContext.getSystemService("device_state")
                ?: run {
                    notes += "System device_state service is not exposed to this app."
                    return emptyList()
                }
            val states = managerClass.getMethod("getSupportedDeviceStates").invoke(manager) as? List<*>
                ?: return emptyList()

            states.mapNotNull { state ->
                state ?: return@mapNotNull null
                val id = runCatching {
                    state.javaClass.getMethod("getIdentifier").invoke(state) as Int
                }.getOrNull() ?: return@mapNotNull null
                val name = runCatching {
                    state.javaClass.getMethod("getName").invoke(state)?.toString()
                }.getOrNull() ?: "STATE_$id"
                DevicePostureState(id, name)
            }.distinctBy { it.identifier }
        }.onFailure {
            notes += "Device posture discovery unavailable: ${it.javaClass.simpleName}: ${it.message}"
        }.getOrDefault(emptyList())
    }

    private fun Display.toDescriptor(): DisplayDescriptor {
        val currentMode = mode
        val point = runCatching {
            val result = android.graphics.Point()
            @Suppress("DEPRECATION")
            getRealSize(result)
            result
        }.getOrNull()

        return DisplayDescriptor(
            id = displayId,
            name = name,
            state = state,
            widthPx = point?.x ?: currentMode.physicalWidth,
            heightPx = point?.y ?: currentMode.physicalHeight,
            refreshRateHz = currentMode.refreshRate,
            flags = flags
        )
    }

    companion object {
        // Hidden category string is intentionally used only as a best-effort read-only query.
        private const val ALL_DISPLAYS_CATEGORY =
            "android.hardware.display.category.ALL_INCLUDING_DISABLED"
    }
}
