package com.zflip5.mirror.displaystate

data class DeviceStateShellReport(
    val available: Boolean,
    val currentStateOutput: String,
    val supportedStatesOutput: String,
    val displayDump: String,
    val error: String? = null
)

data class ShellDeviceState(
    val identifier: Int,
    val name: String
)
