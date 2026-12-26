package com.zflip5.mirror.displaystate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayStateCapabilityResolverTest {
    @Test
    fun resolvesCoverAndDualModesByStateName() {
        val states = listOf(
            ShellDeviceState(7, "CLOSED"),
            ShellDeviceState(11, "OPENED"),
            ShellDeviceState(19, "CONCURRENT_INNER_DEFAULT")
        )

        val result = DisplayStateCapabilityResolver.resolve(states)

        assertTrue(result.outerOnlySupported)
        assertEquals(7, result.outerOnlyStateId)
        assertTrue(result.dualSupported)
        assertEquals(19, result.dualStateId)
        assertTrue(result.innerOnlyUsesSystemDefault)
    }

    @Test
    fun reportsMissingStatesInsteadOfGuessingIds() {
        val result = DisplayStateCapabilityResolver.resolve(
            listOf(ShellDeviceState(0, "OPENED"))
        )

        assertEquals(false, result.outerOnlySupported)
        assertEquals(null, result.outerOnlyStateId)
        assertEquals(false, result.dualSupported)
        assertEquals(null, result.dualStateId)
        assertEquals(2, result.missingRequirements.size)
    }
}
