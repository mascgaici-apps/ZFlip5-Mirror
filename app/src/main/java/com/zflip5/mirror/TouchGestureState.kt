package com.zflip5.mirror

/** Validates lifecycle and monotonic time for single- and multi-pointer injected gestures. */
internal class TouchGestureState {
    data class EventTime(val downTime: Long, val eventTime: Long)
    private var active = false
    private var activePointerCount = 0
    private var gestureDownTime = 0L
    private var lastEventTime = 0L
    var rejectionReason: String = ""
        private set

    fun accept(kind: Char, sourceDownTime: Long, sourceEventTime: Long, now: Long): EventTime? {
        val action = when (kind) { 'D' -> 0; 'M' -> 2; 'U' -> 1; 'C' -> 3; else -> -1 }
        if (action < 0) { rejectionReason = "unknown_event"; return null }
        return acceptMulti(action, 1, 0, sourceDownTime, sourceEventTime, now)
    }

    /** MotionEvent actionMasked values: DOWN=0, UP=1, MOVE=2, CANCEL=3, POINTER_DOWN=5, POINTER_UP=6. */
    fun acceptMulti(
        actionMasked: Int, pointerCount: Int, actionIndex: Int,
        sourceDownTime: Long, sourceEventTime: Long, now: Long
    ): EventTime? {
        rejectionReason = ""
        if (pointerCount !in 1..10) { rejectionReason = "invalid_pointer_count"; return null }
        if (actionMasked == 0) {
            if (active) { rejectionReason = "duplicate_down"; return null }
            if (pointerCount != 1) { rejectionReason = "down_requires_one_pointer"; return null }
            active = true
            activePointerCount = 1
            gestureDownTime = sourceDownTime.takeIf { it > 0L } ?: now
            lastEventTime = (sourceEventTime.takeIf { it >= gestureDownTime } ?: now).coerceAtLeast(gestureDownTime)
            return EventTime(gestureDownTime, lastEventTime)
        }
        if (!active) {
            rejectionReason = when (actionMasked) {
                2 -> "orphan_move"; 5 -> "orphan_pointer_down"; 6 -> "orphan_pointer_up"
                1 -> "orphan_up"; 3 -> "orphan_cancel"; else -> "unknown_event"
            }
            return null
        }
        when (actionMasked) {
            2 -> if (pointerCount != activePointerCount) {
                rejectionReason = "move_pointer_count_mismatch"; return null
            }
            5 -> {
                if (actionIndex !in 0 until pointerCount || pointerCount != activePointerCount + 1) {
                    rejectionReason = "pointer_down_count_mismatch"; return null
                }
                activePointerCount = pointerCount
            }
            6 -> {
                if (actionIndex !in 0 until pointerCount || pointerCount != activePointerCount || activePointerCount < 2) {
                    rejectionReason = "pointer_up_count_mismatch"; return null
                }
                activePointerCount--
            }
            1 -> {
                if (pointerCount != 1 || activePointerCount != 1) {
                    rejectionReason = "up_requires_last_pointer"; return null
                }
                active = false
                activePointerCount = 0
            }
            3 -> { active = false; activePointerCount = 0 }
            else -> { rejectionReason = "unsupported_action"; return null }
        }
        val normalized = (sourceEventTime.takeIf { it >= gestureDownTime } ?: now).coerceAtLeast(lastEventTime)
        lastEventTime = normalized
        return EventTime(gestureDownTime, normalized)
    }

    fun reset() {
        active = false
        activePointerCount = 0
        gestureDownTime = 0L
        lastEventTime = 0L
        rejectionReason = "reset"
    }
}
