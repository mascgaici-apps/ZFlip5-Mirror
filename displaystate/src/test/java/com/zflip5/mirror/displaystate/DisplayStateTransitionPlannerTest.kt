package com.zflip5.mirror.displaystate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayStateTransitionPlannerTest {
    private val states = listOf(
        ShellDeviceState(11, "CLOSED"),
        ShellDeviceState(27, "CONCURRENT_INNER_DEFAULT"),
        ShellDeviceState(3, "OPENED")
    )

    @Test
    fun outerOnlyUsesIdDiscoveredFromThisDevice() {
        val result = DisplayStateTransitionPlanner.plan(
            model = "SM-F731N",
            mode = DisplayMode.OUTER_ONLY,
            currentState = states[2],
            supportedStates = states,
            mirrorReleased = true,
            shizukuAvailable = true
        )

        assertTrue(result is DisplayStatePlanResult.Ready)
        val plan = (result as DisplayStatePlanResult.Ready).plan
        assertEquals(DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE, plan.action)
        assertEquals(11, plan.targetStateId)
        assertEquals("CLOSED", plan.targetStateName)
    }

    @Test
    fun unknownDeviceStateNumbersAreNeverGuessed() {
        val result = DisplayStateTransitionPlanner.plan(
            model = "SM-F731N",
            mode = DisplayMode.DUAL,
            currentState = states[2],
            supportedStates = listOf(ShellDeviceState(99, "OPENED")),
            mirrorReleased = true,
            shizukuAvailable = true
        )

        assertTrue(result is DisplayStatePlanResult.Unsupported)
    }

    @Test
    fun innerOnlyPlansDefaultResetWithoutNumericId() {
        val result = DisplayStateTransitionPlanner.plan(
            model = "SM-F731N",
            mode = DisplayMode.INNER_ONLY,
            currentState = states[2],
            supportedStates = states,
            mirrorReleased = true,
            shizukuAvailable = true
        )

        assertTrue(result is DisplayStatePlanResult.Ready)
        val plan = (result as DisplayStatePlanResult.Ready).plan
        assertEquals(DisplayStatePlanAction.CLEAR_TEMPORARY_OVERRIDE, plan.action)
        assertNull(plan.targetStateId)
        assertEquals("SYSTEM_DEFAULT", plan.targetStateName)
    }

    @Test
    fun rejectsOtherModelsEvenIfStateNamesLookCompatible() {
        val result = DisplayStateTransitionPlanner.plan(
            model = "SM-F731B",
            mode = DisplayMode.OUTER_ONLY,
            currentState = states[2],
            supportedStates = states,
            mirrorReleased = true,
            shizukuAvailable = true
        )

        assertTrue(result is DisplayStatePlanResult.Unsupported)
    }

    @Test
    fun refusesPlanWhileMirrorStillOwnsDisplayState() {
        val result = DisplayStateTransitionPlanner.plan(
            model = "SM-F731N",
            mode = DisplayMode.OUTER_ONLY,
            currentState = states[2],
            supportedStates = states,
            mirrorReleased = false,
            shizukuAvailable = true
        )

        assertTrue(result is DisplayStatePlanResult.Rejected)
    }

    @Test
    fun reportsAlreadySatisfiedWhenCurrentStateMatchesDiscoveredTarget() {
        val result = DisplayStateTransitionPlanner.plan(
            model = "SM-F731N",
            mode = DisplayMode.OUTER_ONLY,
            currentState = states[0],
            supportedStates = states,
            mirrorReleased = true,
            shizukuAvailable = true
        )

        assertEquals(DisplayStatePlanResult.AlreadySatisfied(DisplayMode.OUTER_ONLY), result)
    }
}
