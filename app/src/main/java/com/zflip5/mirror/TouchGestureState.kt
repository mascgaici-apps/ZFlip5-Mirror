package com.zflip5.mirror

/**
 * Validates the lifecycle and clock of a single-pointer injected gesture.
 * Used only by the One UI 8.5+ input policy; legacy profiles keep their existing stream.
 */
internal class TouchGestureState {
    data class EventTime(val downTime: Long, val eventTime: Long)

    private var active = false
    private var gestureDownTime = 0L
    private var lastEventTime = 0L
    var rejectionReason: String = ""
        private set

    fun accept(kind: Char, sourceDownTime: Long, sourceEventTime: Long, now: Long): EventTime? {
        rejectionReason = ""
        if (kind == 'D') {
            if (active) {
                rejectionReason = "duplicate_down"
                return null
            }
            gestureDownTime = sourceDownTime.takeIf { it > 0L } ?: now
            val firstTime = (sourceEventTime.takeIf { it >= gestureDownTime } ?: now)
                .coerceAtLeast(gestureDownTime)
            lastEventTime = firstTime
            active = true
            return EventTime(gestureDownTime, firstTime)
        }

        if (!active) {
            rejectionReason = when (kind) {
                'M' -> "orphan_move"
                'U' -> "orphan_up"
                'C' -> "orphan_cancel"
                else -> "unknown_event"
            }
            return null
        }

        val normalizedTime = (sourceEventTime.takeIf { it >= gestureDownTime } ?: now)
            .coerceAtLeast(lastEventTime)
        lastEventTime = normalizedTime
        val result = EventTime(gestureDownTime, normalizedTime)
        if (kind == 'U' || kind == 'C') active = false
        return result
    }

    fun reset() {
        active = false
        gestureDownTime = 0L
        lastEventTime = 0L
        rejectionReason = "reset"
    }
}
