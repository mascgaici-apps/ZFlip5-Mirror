package com.zflip5.mirror.displaystate

data class DisplayStateCapabilities(
    val outerOnlySupported: Boolean,
    val outerOnlyStateId: Int?,
    val dualSupported: Boolean,
    val dualStateId: Int?,
    /**
     * Inner-only is the Samsung default sensor-driven state. It is restored by clearing
     * the temporary override, not by selecting an assumed numeric state ID.
     */
    val innerOnlyUsesSystemDefault: Boolean = true,
    val missingRequirements: List<String> = emptyList()
)

object DisplayStateCapabilityResolver {
    fun resolve(states: List<ShellDeviceState>): DisplayStateCapabilities {
        val folded = DeviceStateParser.findStateId(states, "CLOSED", "FOLDED")
        val dual = DeviceStateParser.findStateId(
            states,
            "CONCURRENT_INNER_DEFAULT",
            "CONCURRENT_INNER",
            "CONCURRENT"
        )

        val missing = buildList {
            if (folded == null) add("系统没有公开 CLOSED/FOLDED 状态，无法确认仅外屏模式。")
            if (dual == null) add("系统没有公开 CONCURRENT_INNER_DEFAULT 状态，无法确认双屏模式。")
        }

        return DisplayStateCapabilities(
            outerOnlySupported = folded != null,
            outerOnlyStateId = folded,
            dualSupported = dual != null,
            dualStateId = dual,
            innerOnlyUsesSystemDefault = true,
            missingRequirements = missing
        )
    }
}
