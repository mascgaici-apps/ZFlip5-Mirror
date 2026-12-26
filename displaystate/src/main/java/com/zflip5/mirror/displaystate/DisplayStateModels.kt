package com.zflip5.mirror.displaystate

/**
 * User-facing display modes. These are intents, not claims that the device can apply them.
 */
enum class DisplayMode {
    DUAL,
    OUTER_ONLY,
    INNER_ONLY
}

data class DisplayDescriptor(
    val id: Int,
    val name: String,
    val state: Int,
    val widthPx: Int,
    val heightPx: Int,
    val refreshRateHz: Float,
    val flags: Int
)

data class DevicePostureState(
    val identifier: Int,
    val name: String
)

data class DisplayStateInspection(
    val displays: List<DisplayDescriptor>,
    val devicePostureStates: List<DevicePostureState>,
    val displayInventoryAvailable: Boolean,
    val postureApiAvailable: Boolean,
    /**
     * Deliberately false until an authorized Samsung-supported route is verified on-device.
     * A fold/posture state is not equivalent to enabling or disabling a physical display.
     */
    val transitionBackendVerified: Boolean = false,
    val notes: List<String> = emptyList()
)

sealed interface DisplayModeRequestResult {
    data class Applied(val mode: DisplayMode) : DisplayModeRequestResult
    data class AlreadySatisfied(val mode: DisplayMode) : DisplayModeRequestResult
    data class Rejected(val reason: String) : DisplayModeRequestResult
    data class Unsupported(val reason: String) : DisplayModeRequestResult
}

/** Device-state record parsed from the Shizuku shell diagnostic output. */
data class ShellDeviceState(
    val identifier: Int,
    val name: String
)
