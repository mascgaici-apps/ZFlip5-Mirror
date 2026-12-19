package com.zflip5.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class TouchGestureStateTest {
    @Test fun twoSeparateTapsRemainTwoCompleteGestures() {
        val state = TouchGestureState()
        val firstDown = state.accept('D', 100L, 100L, 110L)!!
        val firstUp = state.accept('U', 100L, 140L, 150L)!!
        val secondDown = state.accept('D', 200L, 200L, 210L)!!
        val secondUp = state.accept('U', 200L, 240L, 250L)!!

        assertEquals(100L, firstDown.downTime)
        assertEquals(100L, firstDown.eventTime)
        assertEquals(100L, firstUp.downTime)
        assertEquals(140L, firstUp.eventTime)
        assertEquals(200L, secondDown.downTime)
        assertEquals(200L, secondDown.eventTime)
        assertEquals(200L, secondUp.downTime)
        assertEquals(240L, secondUp.eventTime)
    }

    @Test fun orphanMoveAndUpAreRejectedInsteadOfBecomingExtraTaps() {
        val state = TouchGestureState()
        assertNull(state.accept('M', 0L, 120L, 120L))
        assertEquals("orphan_move", state.rejectionReason)
        assertNull(state.accept('U', 0L, 130L, 130L))
        assertEquals("orphan_up", state.rejectionReason)
    }

    @Test fun eventClockNeverMovesBackwardsInsideOneGesture() {
        val state = TouchGestureState()
        state.accept('D', 100L, 100L, 100L)!!
        val move = state.accept('M', 100L, 98L, 120L)!!
        val up = state.accept('U', 100L, 115L, 130L)!!
        assertEquals(120L, move.eventTime)
        assertEquals(120L, up.eventTime)
    }

    @Test fun cancelEndsGestureAndNextDownStartsCleanly() {
        val state = TouchGestureState()
        assertNotNull(state.accept('D', 100L, 100L, 100L))
        assertNotNull(state.accept('C', 100L, 125L, 130L))
        val next = state.accept('D', 200L, 200L, 200L)!!
        assertEquals(200L, next.downTime)
        assertEquals(200L, next.eventTime)
    }

    @Test fun duplicateDownIsRejectedUntilPreviousGestureEnds() {
        val state = TouchGestureState()
        assertNotNull(state.accept('D', 100L, 100L, 100L))
        assertNull(state.accept('D', 200L, 200L, 200L))
        assertEquals("duplicate_down", state.rejectionReason)
        assertNotNull(state.accept('U', 100L, 130L, 130L))
        assertNotNull(state.accept('D', 200L, 200L, 200L))
    }
}
