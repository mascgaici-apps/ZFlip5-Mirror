package com.zflip5.mirror.displaystate

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display

/**
 * First-stage implementation: read-only capability discovery.
 *
 * It inventories Android displays and, where exposed, device posture states.
 * It never invokes shell commands, hidden setters, display overrides, or mirror APIs.
 */
class ReadOnlyDisplayStateController(
    context: Context
) : DisplayStateController {
    private val appContext = context.applicationContext

    override fun inspect(): DisplayStateInspection {
        val notes = mutableListOf<String>()
        val manager = appContext.getSystemService(DisplayManager::class.java)
        val displays = runCatching {
            manager?.displays.orEmpty().map { display -> display.toDescriptor() }
        }.onFailure {
            notes += "Display inventory read failed: ${it.javaClass.simpleName}: ${it.message}"
        }.getOrDefault(emptyList())

        if (manager == null) notes += "Android DisplayManager is not available."
        notes += "Display inventory describes currently exposed displays; it does not prove that the app can turn a physical panel on or off."

        val postureStates = readPostureStates(notes)
        notes += "Device posture states (if present) describe fold/posture configuration, not a guaranteed inner/cover display power-routing API."
        notes += "No transition backend is enabled. Inspection is read-only and cannot change screen state."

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
            "屏幕状态模块目前处于只读能力验证阶段；尚未验证适用于此设备的授权切换接口，因此没有执行任何系统修改。"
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
        val mode = mode
        val metrics = runCatching {
            val point = android.graphics.Point()
            @Suppress("DEPRECATION")
            getRealSize(point)
            point
        }.getOrNull()

        return DisplayDescriptor(
            id = displayId,
            name = name,
            state = state,
            widthPx = metrics?.x ?: mode.physicalWidth,
            heightPx = metrics?.y ?: mode.physicalHeight,
            refreshRateHz = mode.refreshRate,
            flags = flags
        )
    }
}
