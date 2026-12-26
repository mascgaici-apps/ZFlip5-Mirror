package com.zflip5.mirror.displaystate

/**
 * Narrow port implemented by the isolated Shizuku service adapter.
 * It intentionally accepts only the argument list produced by DisplayStateCommandGate.
 */
interface DisplayStateShellPort {
    fun getUid(): Int
    fun readCurrentState(): ShellDeviceState?
    fun readSupportedStates(): List<ShellDeviceState>
    fun executeFixed(arguments: List<String>): DisplayStateShellCommandResult
}

data class DisplayStateShellCommandResult(
    val exitCode: Int,
    val output: String = ""
)

data class DisplayStateExecutionRequest(
    val model: String,
    val shizukuAuthorized: Boolean,
    val mirrorReleaseReceipt: MirrorReleaseReceipt?,
    val mode: DisplayMode,
    val plan: DisplayStateTransitionPlan
)

sealed interface DisplayStateExecutionResult {
    data class Applied(
        val mode: DisplayMode,
        val verifiedState: ShellDeviceState,
        val commandOutput: String
    ) : DisplayStateExecutionResult

    data class AlreadySatisfied(val mode: DisplayMode) : DisplayStateExecutionResult
    data class Rejected(val reason: String) : DisplayStateExecutionResult

    data class Failed(
        val reason: String,
        val rollbackVerified: Boolean,
        val restoredState: ShellDeviceState?
    ) : DisplayStateExecutionResult
}

/**
 * Executes only commands authorized by DisplayStateCommandGate.
 *
 * The baseline is read after mirror-release confirmation. If a requested state cannot
 * be verified, the executor clears the temporary override and verifies that the
 * device returns to that captured baseline. It never accepts arbitrary shell text.
 */
class VerifiedDisplayStateExecutor(
    private val port: DisplayStateShellPort
) {
    fun execute(request: DisplayStateExecutionRequest): DisplayStateExecutionResult {
        val baseline = port.readCurrentState()
            ?: return DisplayStateExecutionResult.Rejected("Unable to read the baseline device state.")
        val inventory = port.readSupportedStates()

        val authorization = DisplayStateCommandGate.authorize(
            model = request.model,
            callerUid = port.getUid(),
            shizukuAuthorized = request.shizukuAuthorized,
            mirrorReleaseReceipt = request.mirrorReleaseReceipt,
            mode = request.mode,
            plan = request.plan,
            currentState = baseline,
            freshSupportedStates = inventory
        )

        when (authorization) {
            is DisplayStateCommandGateResult.Rejected ->
                return DisplayStateExecutionResult.Rejected(authorization.reason)
            is DisplayStateCommandGateResult.AlreadySatisfied ->
                return DisplayStateExecutionResult.AlreadySatisfied(authorization.mode)
            is DisplayStateCommandGateResult.Authorized -> Unit
        }

        // Clearing the temporary override is not equivalent to restoring a known
        // system-default posture. The current shell port can read only the effective
        // state, not the committed physical posture independently. Until that second
        // source is available, fail closed rather than treating baseline equality as
        // proof that SYSTEM_DEFAULT was applied.
        if (request.mode == DisplayMode.INNER_ONLY) {
            return DisplayStateExecutionResult.Rejected(
                "System-default posture cannot yet be independently verified; inner-only transition is disabled."
            )
        }

        val command = (authorization as DisplayStateCommandGateResult.Authorized).command
        val commandResult = runCatching { port.executeFixed(command.arguments) }
            .getOrElse {
                return rollback(
                    baseline,
                    "State command threw ${it.javaClass.simpleName}: ${it.message}"
                )
            }

        val after = port.readCurrentState()
        val afterInventory = port.readSupportedStates()
        val verified = commandResult.exitCode == 0 && when (request.mode) {
            DisplayMode.INNER_ONLY -> false
            DisplayMode.OUTER_ONLY, DisplayMode.DUAL ->
                after != null &&
                    after.identifier == command.arguments.lastOrNull()?.toIntOrNull() &&
                    normalize(after.name) == normalize(command.targetStateName) &&
                    isKnownState(after, afterInventory)
        }

        if (verified && after != null) {
            return DisplayStateExecutionResult.Applied(
                mode = request.mode,
                verifiedState = after,
                commandOutput = commandResult.output
            )
        }

        val reason = buildString {
            append("Requested state was not verified (exit=")
            append(commandResult.exitCode)
            append(", observed=")
            append(after?.let { "${it.identifier}/${it.name}" } ?: "unavailable")
            append("). ")
            if (commandResult.output.isNotBlank()) append(commandResult.output.take(240))
        }
        return rollback(baseline, reason)
    }

    private fun rollback(
        baseline: ShellDeviceState,
        reason: String
    ): DisplayStateExecutionResult.Failed {
        // Restore the exact state captured immediately before this operation.
        // A generic "reset" can change a pre-existing posture override, so it is not
        // a valid rollback for an arbitrary baseline.
        val rollbackResult = runCatching {
            port.executeFixed(
                listOf("/system/bin/cmd", "device_state", "state", baseline.identifier.toString())
            )
        }.getOrElse {
            return DisplayStateExecutionResult.Failed(
                reason = "$reason Baseline restore command threw ${it.javaClass.simpleName}: ${it.message}",
                rollbackVerified = false,
                restoredState = null
            )
        }
        val restored = port.readCurrentState()
        val inventory = port.readSupportedStates()
        val verified = rollbackResult.exitCode == 0 && restored == baseline &&
            isKnownState(restored, inventory)
        return DisplayStateExecutionResult.Failed(
            reason = if (verified) "$reason Temporary override cleared; baseline restored."
                else "$reason Rollback could not verify the original baseline.",
            rollbackVerified = verified,
            restoredState = restored
        )
    }

    private fun isKnownState(
        state: ShellDeviceState?,
        inventory: List<ShellDeviceState>
    ): Boolean {
        if (state == null) return false
        return inventory.count {
            it.identifier == state.identifier && normalize(it.name) == normalize(state.name)
        } == 1
    }

    private fun normalize(value: String): String =
        value.trim().uppercase().replace('-', '_').replace(' ', '_')
}
