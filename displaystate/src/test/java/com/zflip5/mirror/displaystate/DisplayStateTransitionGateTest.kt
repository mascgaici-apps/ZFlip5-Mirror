package com.zflip5.mirror.displaystate

import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayStateTransitionGateTest {
    @Test
    fun blocksSingleScreenModesWhileMirrorOwnsDualDisplayState() {
        val context = DisplayStateRequestContext(mirrorActive = true, shizukuAvailable = true)

        assertEquals(
            true,
            DisplayStateTransitionGate.evaluate(DisplayMode.OUTER_ONLY, context) is DisplayStateGateResult.Blocked
        )
        assertEquals(
            true,
            DisplayStateTransitionGate.evaluate(DisplayMode.INNER_ONLY, context) is DisplayStateGateResult.Blocked
        )
    }

    @Test
    fun treatsDualModeAsAlreadySatisfiedWhileMirrorIsActive() {
        val context = DisplayStateRequestContext(mirrorActive = true, shizukuAvailable = true)
        assertEquals(
            DisplayStateGateResult.AlreadySatisfiedByMirror,
            DisplayStateTransitionGate.evaluate(DisplayMode.DUAL, context)
        )
    }

    @Test
    fun blocksEveryModeWhenShizukuIsUnavailable() {
        val context = DisplayStateRequestContext(mirrorActive = false, shizukuAvailable = false)
        assertEquals(
            true,
            DisplayStateTransitionGate.evaluate(DisplayMode.DUAL, context) is DisplayStateGateResult.Blocked
        )
    }
}
