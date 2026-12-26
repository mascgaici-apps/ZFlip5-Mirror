package com.zflip5.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MultiTouchGestureStateTest {
    @Test fun acceptsPinchPointerLifecycleInOrder() {
        val state = TouchGestureState()
        assertNotNull(state.acceptMulti(0, 1, 0, 100L, 100L, 100L))
        assertNotNull(state.acceptMulti(5, 2, 1, 100L, 110L, 110L))
        assertNotNull(state.acceptMulti(2, 2, 0, 100L, 120L, 120L))
        assertNotNull(state.acceptMulti(6, 2, 1, 100L, 130L, 130L))
        assertNotNull(state.acceptMulti(2, 1, 0, 100L, 140L, 140L))
        assertNotNull(state.acceptMulti(1, 1, 0, 100L, 150L, 150L))
    }

    @Test fun rejectsPointerCountMismatchWithoutClosingGesture() {
        val state = TouchGestureState()
        assertNotNull(state.acceptMulti(0, 1, 0, 100L, 100L, 100L))
        assertNull(state.acceptMulti(2, 2, 0, 100L, 110L, 110L))
        assertEquals("move_pointer_count_mismatch", state.rejectionReason)
        assertNotNull(state.acceptMulti(5, 2, 1, 100L, 120L, 120L))
        assertNotNull(state.acceptMulti(6, 2, 1, 100L, 130L, 130L))
        assertNotNull(state.acceptMulti(1, 1, 0, 100L, 140L, 140L))
    }

    @Test fun normalizesEventTimeAndAcceptsCancel() {
        val state = TouchGestureState()
        assertNotNull(state.acceptMulti(0, 1, 0, 100L, 100L, 100L))
        val move = state.acceptMulti(2, 1, 0, 100L, 90L, 120L)
        assertEquals(100L, move?.downTime)
        assertEquals(120L, move?.eventTime)
        assertNotNull(state.acceptMulti(3, 1, 0, 100L, 130L, 130L))
        assertNull(state.acceptMulti(2, 1, 0, 100L, 140L, 140L))
    }
}
