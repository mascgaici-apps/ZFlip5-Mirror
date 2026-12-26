package com.zflip5.mirror.displaystate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayStateCommandGateTest {
    private val inventory = listOf(
        ShellDeviceState(0, "CLOSED"),
        ShellDeviceState(1, "TENT"),
        ShellDeviceState(2, "HALF_OPENED"),
        ShellDeviceState(3, "OPENED"),
        ShellDeviceState(4, "CONCURRENT_INNER_DEFAULT")
    )
    private val current = ShellDeviceState(3, "OPENED")

    private fun plan(mode: DisplayMode, id: Int?, name: String, action: DisplayStatePlanAction) =
        DisplayStateTransitionPlan(mode, action, id, name, "unit test")

    private fun authorize(
        mode: DisplayMode,
        plan: DisplayStateTransitionPlan,
        states: List<ShellDeviceState> = inventory,
        uid: Int = 2000,
        shizuku: Boolean = true,
        mirrorReleased: Boolean = true,
        currentState: ShellDeviceState? = current
    ) = DisplayStateCommandGate.authorize(
        model = "SM-F731N",
        callerUid = uid,
        shizukuAuthorized = shizuku,
        mirrorReleaseReceipt = if (mirrorReleased) MirrorReleaseReceiptParser.parse("release=success; coverActivity=closed; touch=stopped; surface=detached; state=exit=0") else null,
        mode = mode,
        plan = plan,
        currentState = currentState,
        freshSupportedStates = states
    )

    @Test fun releaseReceiptRejectsPreparedOrPartialRelease() {
        assertEquals(
            null,
            MirrorReleaseReceiptParser.parse("release=prepared")
        )
        assertEquals(
            null,
            MirrorReleaseReceiptParser.parse("release=success; coverActivity=closed; touch=stopped; surface=detached; state=exit=125")
        )
        assertEquals(
            null,
            MirrorReleaseReceiptParser.parse("release=success; coverActivity=closed; touch=stopped; state=exit=0")
        )
    }

    @Test fun releaseReceiptAcceptsOnlyCompleteSuccessfulRelease() {
        val receipt = MirrorReleaseReceiptParser.parse(
            "release=success; coverActivity=closed; touch=stopped; surface=detached; state=exit=0"
        )
        assertTrue(receipt != null)
    }

    @Test fun outerOnlyEmitsOnlyTheFreshlyDiscoveredClosedId() {
        val result = authorize(
            DisplayMode.OUTER_ONLY,
            plan(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
        )
        assertTrue(result is DisplayStateCommandGateResult.Authorized)
        assertEquals(
            listOf("/system/bin/cmd", "device_state", "state", "0"),
            (result as DisplayStateCommandGateResult.Authorized).command.arguments
        )
    }

    @Test fun dualEmitsOnlyTheFreshlyDiscoveredConcurrentStateId() {
        val result = authorize(
            DisplayMode.DUAL,
            plan(DisplayMode.DUAL, 4, "CONCURRENT_INNER_DEFAULT", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
        )
        assertTrue(result is DisplayStateCommandGateResult.Authorized)
        assertEquals("4", (result as DisplayStateCommandGateResult.Authorized).command.arguments.last())
    }

    @Test fun innerOnlyCanOnlyClearOverrideAndNeverUsesAnId() {
        val result = authorize(
            DisplayMode.INNER_ONLY,
            plan(DisplayMode.INNER_ONLY, null, "SYSTEM_DEFAULT", DisplayStatePlanAction.CLEAR_TEMPORARY_OVERRIDE)
        )
        assertTrue(result is DisplayStateCommandGateResult.Authorized)
        assertEquals(
            listOf("/system/bin/cmd", "device_state", "state", "reset"),
            (result as DisplayStateCommandGateResult.Authorized).command.arguments
        )
    }

    @Test fun rejectsStaleOrMismatchedIdNamePair() {
        val result = authorize(
            DisplayMode.OUTER_ONLY,
            plan(DisplayMode.OUTER_ONLY, 4, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
        )
        assertTrue(result is DisplayStateCommandGateResult.Rejected)
    }

    @Test fun rejectsWhileMirrorIsNotReleased() {
        val result = authorize(
            DisplayMode.OUTER_ONLY,
            plan(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE),
            mirrorReleased = false
        )
        assertTrue(result is DisplayStateCommandGateResult.Rejected)
    }

    @Test fun rejectsUntrustedCallerAndMissingShizukuAuthorization() {
        val candidate = plan(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE)
        assertTrue(authorize(DisplayMode.OUTER_ONLY, candidate, uid = 1000) is DisplayStateCommandGateResult.Rejected)
        assertTrue(authorize(DisplayMode.OUTER_ONLY, candidate, shizuku = false) is DisplayStateCommandGateResult.Rejected)
    }

    @Test fun rejectsDuplicateIdsInFreshInventory() {
        val duplicate = inventory + ShellDeviceState(0, "OTHER")
        val result = authorize(
            DisplayMode.OUTER_ONLY,
            plan(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE),
            states = duplicate
        )
        assertTrue(result is DisplayStateCommandGateResult.Rejected)
    }

    @Test fun rejectsCurrentStateMissingFromFreshInventory() {
        val result = authorize(
            DisplayMode.OUTER_ONLY,
            plan(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE),
            currentState = ShellDeviceState(99, "UNKNOWN")
        )
        assertTrue(result is DisplayStateCommandGateResult.Rejected)
    }

    @Test fun rejectsCurrentStateIdWithMismatchedName() {
        val result = authorize(
            DisplayMode.OUTER_ONLY,
            plan(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE),
            currentState = ShellDeviceState(3, "CLOSED")
        )
        assertTrue(result is DisplayStateCommandGateResult.Rejected)
    }

    @Test fun reportsAlreadySatisfiedWithoutProducingACommand() {
        val closed = ShellDeviceState(0, "CLOSED")
        val result = DisplayStateCommandGate.authorize(
            model = "SM-F731N",
            callerUid = 2000,
            shizukuAuthorized = true,
            mirrorReleaseReceipt = MirrorReleaseReceiptParser.parse("release=success; coverActivity=closed; touch=stopped; surface=detached; state=exit=0"),
            mode = DisplayMode.OUTER_ONLY,
            plan = plan(DisplayMode.OUTER_ONLY, 0, "CLOSED", DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE),
            currentState = closed,
            freshSupportedStates = inventory
        )
        assertEquals(DisplayStateCommandGateResult.AlreadySatisfied(DisplayMode.OUTER_ONLY), result)
    }
}
