package com.zflip5.mirror.displaystate

data class DeviceStateShellReport(
    val available: Boolean,
    val currentStateOutput: String,
    val supportedStatesOutput: String,
    val displayDump: String,
    val error: String? = null
) {
    val currentState: ShellDeviceState?
        get() = DeviceStateParser.parseCurrentState(currentStateOutput)

    val supportedStates: List<ShellDeviceState>
        get() = DeviceStateParser.parseSupportedStates(supportedStatesOutput)

    val capabilities: DisplayStateCapabilities
        get() = DisplayStateCapabilityResolver.resolve(supportedStates)
}
