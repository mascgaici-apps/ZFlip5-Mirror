package com.zflip5.mirror.displaystate

/**
 * Pure safety gate for the future state-changing backend.
 *
 * This class does not execute commands. It accepts only the three product modes,
 * revalidates the target against a fresh device-provided state list, and emits
 * one of two fixed command shapes. Keep command execution in the isolated
 * Shizuku service and do not expose arbitrary command strings over Binder.
 */
sealed interface DisplayStateCommandGateResult {
    data class Authorized(val command: DisplayStateCommand) : DisplayStateCommandGateResult
    data class AlreadySatisfied(val mode: DisplayMode) : DisplayStateCommandGateResult
    data class Rejected(val reason: String) : DisplayStateCommandGateResult
}

data class DisplayStateCommand internal constructor(
    val mode: DisplayMode,
    val arguments: List<String>,
    val targetStateName: String
)

object DisplayStateCommandGate {
    private const val VERIFIED_MODEL = "SM-F731N"
    private const val SHELL_UID = 2000
    private const val ROOT_UID = 0
    private const val COMMAND = "/system/bin/cmd"
    private const val SERVICE = "device_state"
    private const val VERB = "state"

    fun authorize(
        model: String,
        callerUid: Int,
        shizukuAuthorized: Boolean,
        mirrorReleaseReceipt: MirrorReleaseReceipt?,
        mode: DisplayMode,
        plan: DisplayStateTransitionPlan,
        currentState: ShellDeviceState?,
        freshSupportedStates: List<ShellDeviceState>
    ): DisplayStateCommandGateResult {
        if (model.trim().uppercase() != VERIFIED_MODEL) {
            return rejected("Unsupported model; expected $VERIFIED_MODEL.")
        }
        if (callerUid != SHELL_UID && callerUid != ROOT_UID) {
            return rejected("The isolated backend must run as Shizuku shell or root.")
        }
        if (!shizukuAuthorized) return rejected("Shizuku authorization is not active.")
        if (mirrorReleaseReceipt == null) return rejected("A complete mirror-release receipt has not been verified.")
        if (currentState == null) return rejected("Current device state could not be read.")
        if (freshSupportedStates.isEmpty()) return rejected("Fresh supported-state inventory is empty.")
        if (freshSupportedStates.any { it.identifier < 0 || it.name.isBlank() }) {
            return rejected("Fresh supported-state inventory contains an invalid entry.")
        }
        if (freshSupportedStates.map { it.identifier }.distinct().size != freshSupportedStates.size) {
            return rejected("Fresh supported-state inventory contains duplicate identifiers.")
        }
        if (freshSupportedStates.map { normalize(it.name) }.distinct().size != freshSupportedStates.size) {
            return rejected("Fresh supported-state inventory contains ambiguous duplicate state names.")
        }
        val currentMatches = freshSupportedStates.filter {
            it.identifier == currentState.identifier && normalize(it.name) == normalize(currentState.name)
        }
        if (currentMatches.size != 1) {
            return rejected("Current state does not match exactly one entry in the fresh supported-state inventory.")
        }

        val expected = when (mode) {
            DisplayMode.OUTER_ONLY -> "CLOSED"
            DisplayMode.DUAL -> "CONCURRENT_INNER_DEFAULT"
            DisplayMode.INNER_ONLY -> "SYSTEM_DEFAULT"
        }
        if (plan.mode != mode || normalize(plan.targetStateName) != normalize(expected)) {
            return rejected("The candidate plan does not match the selected display mode.")
        }

        if (mode == DisplayMode.INNER_ONLY) {
            if (plan.action != DisplayStatePlanAction.CLEAR_TEMPORARY_OVERRIDE || plan.targetStateId != null) {
                return rejected("Inner-only mode may only clear the temporary device-state override.")
            }
            return DisplayStateCommandGateResult.Authorized(
                DisplayStateCommand(mode, listOf(COMMAND, SERVICE, VERB, "reset"), expected)
            )
        }

        if (plan.action != DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE) {
            return rejected("This mode requires a discovered device-state selection.")
        }
        val targetId = plan.targetStateId ?: return rejected("The candidate plan has no discovered state ID.")
        val matches = freshSupportedStates.filter {
            normalize(it.name) == expected && it.identifier == targetId
        }
        if (matches.size != 1) {
            return rejected("The planned state ID/name pair is not uniquely present in the fresh device inventory.")
        }
        if (currentState.identifier == targetId) {
            return DisplayStateCommandGateResult.AlreadySatisfied(mode)
        }

        return DisplayStateCommandGateResult.Authorized(
            DisplayStateCommand(mode, listOf(COMMAND, SERVICE, VERB, targetId.toString()), expected)
        )
    }

    private fun rejected(reason: String) = DisplayStateCommandGateResult.Rejected(reason)

    private fun normalize(value: String): String =
        value.trim().uppercase().replace('-', '_').replace(' ', '_')
}
