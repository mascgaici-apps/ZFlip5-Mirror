package com.zflip5.mirror.displaystate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedDisplayStateExecutorTest {
    private val inventory = listOf(
        ShellDeviceState(0, "CLOSED"),
        ShellDeviceState(1, "TENT"),
        ShellDeviceState(2, "HALF_OPENED"),
        ShellDeviceState(3, "OPENED"),
        ShellDeviceState(4, "CONCURRENT_INNER_DEFAULT")
    )
    private val baseline = ShellDeviceState(3, "OPENED")
    private val receipt = MirrorReleaseReceiptParser.parse(
        "release=success; coverActivity=closed; touch=stopped; surface=detached; state=exit=0"
    )!!

    private class FakePort(
        var current: ShellDeviceState,
        val inventory: List<ShellDeviceState>,
        var ignoreSet: Boolean = false,
        var failReset: Boolean = false
    ) : DisplayStateShellPort {
        val calls = mutableListOf<List<String>>()
        override fun getUid() = 2000
        override fun readCurrentState() = current
        override fun readSupportedStates() = inventory
        override fun executeFixed(arguments: List<String>): DisplayStateShellCommandResult {
            calls += arguments
            val target = arguments.lastOrNull()
            if (target == "reset") {
                if (!failReset) current = baselineState()
                return DisplayStateShellCommandResult(if (failReset) 1 else 0, "exit=${if (failReset) 1 else 0}")
            }
            val id = target?.toIntOrNull()
            val failedRestore = failReset && id == baselineState().identifier
            if (!ignoreSet && id != null && !failedRestore) {
                current = inventory.firstOrNull { it.identifier == id } ?: current
            }
            return DisplayStateShellCommandResult(if (failedRestore) 1 else 0, "exit=" + if (failedRestore) 1 else 0)
        }

        companion object {
            private fun baselineState() = ShellDeviceState(3, "OPENED")
        }
    }

    private fun plan(mode: DisplayMode, id: Int?, name: String, action: DisplayStatePlanAction) =
        DisplayStateTransitionPlan(mode, action, id, name, "test")

    private fun request(mode: DisplayMode, id: Int?, name: String, action: DisplayStatePlanAction) =
        DisplayStateExecutionRequest(
            model = "SM-F731N",
            shizukuAuthorized = true,
            mirrorReleaseReceipt = receipt,
            mode = mode,
            plan = plan(mode, id, name, action)
        )

    @Test fun appliesOuterOnlyOnlyAfterReadBackVerification() {
        val port = FakePort(baseline, inventory)
        val result = VerifiedDisplayStateExecutor(port).execute(
            request(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
        )
        assertTrue(result is DisplayStateExecutionResult.Applied)
        assertEquals(ShellDeviceState(0, "CLOSED"), (result as DisplayStateExecutionResult.Applied).verifiedState)
        assertEquals("0", port.calls.single().last())
    }

    @Test fun appliesDualOnlyAfterReadBackVerification() {
        val port = FakePort(baseline, inventory)
        val result = VerifiedDisplayStateExecutor(port).execute(
            request(DisplayMode.DUAL, 4, "CONCURRENT_INNER_DEFAULT", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
        )
        assertTrue(result is DisplayStateExecutionResult.Applied)
        assertEquals(ShellDeviceState(4, "CONCURRENT_INNER_DEFAULT"), (result as DisplayStateExecutionResult.Applied).verifiedState)
    }

    @Test fun innerOnlyClearsOverrideAndVerifiesBaseline() {
        val port = FakePort(baseline, inventory)
        val result = VerifiedDisplayStateExecutor(port).execute(
            request(DisplayMode.INNER_ONLY, null, "SYSTEM_DEFAULT", DisplayStatePlanAction.CLEAR_TEMPORARY_OVERRIDE)
        )
        assertTrue(result is DisplayStateExecutionResult.Applied)
        assertEquals(baseline, (result as DisplayStateExecutionResult.Applied).verifiedState)
        assertEquals("reset", port.calls.single().last())
    }

    @Test fun failedReadBackClearsOverrideAndVerifiesBaselineRollback() {
        val port = FakePort(baseline, inventory, ignoreSet = true)
        val result = VerifiedDisplayStateExecutor(port).execute(
            request(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
        )
        assertTrue(result is DisplayStateExecutionResult.Failed)
        assertTrue((result as DisplayStateExecutionResult.Failed).rollbackVerified)
        assertEquals(baseline, result.restoredState)
        assertEquals("3", port.calls.last().last())
    }

    @Test fun rejectsWithoutReleaseReceiptBeforeExecutingAnything() {
        val port = FakePort(baseline, inventory)
        val req = request(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
            .copy(mirrorReleaseReceipt = null)
        val result = VerifiedDisplayStateExecutor(port).execute(req)
        assertTrue(result is DisplayStateExecutionResult.Rejected)
        assertTrue(port.calls.isEmpty())
    }

    @Test fun reportsRollbackFailureInsteadOfClaimingRecovery() {
        val port = FakePort(baseline, inventory, ignoreSet = true, failReset = true)
        val result = VerifiedDisplayStateExecutor(port).execute(
            request(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
        )
        assertTrue(result is DisplayStateExecutionResult.Failed)
        assertFalse((result as DisplayStateExecutionResult.Failed).rollbackVerified)
    }
}
