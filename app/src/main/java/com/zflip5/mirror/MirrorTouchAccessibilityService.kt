package com.zflip5.mirror

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent

/**
 * Receives live touch gestures from the cover mirror and dispatches them to the primary inner display.
 * This uses Android's Accessibility gesture injection rather than replaying shell input commands.
 */
class MirrorTouchAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No window content is requested or inspected; the service exists only for gesture injection.
    }

    override fun onInterrupt() {
        LiveTouch.cancel(this)
    }

    override fun onDestroy() {
        LiveTouch.cancel(this)
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun forwardTouch(action: Int, x: Float, y: Float): Boolean = LiveTouch.forward(this, action, x, y)

    companion object {
        @Volatile var instance: MirrorTouchAccessibilityService? = null
            private set
    }
}

/**
 * Streams one continuous finger stroke. Each continuation is sent only after the previous segment completes,
 * avoiding the old behavior where a tap/swipe was replayed only after the finger lifted.
 */
private object LiveTouch {
    private var stroke: GestureDescription.StrokeDescription? = null
    private var lastX = 0f
    private var lastY = 0f
    private var lastAt = 0L
    private var pendingX = 0f
    private var pendingY = 0f
    private var isUp = false
    private var busy = false

    fun forward(service: MirrorTouchAccessibilityService, action: Int, x: Float, y: Float): Boolean {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                stroke = null
                busy = false
                isUp = false
                lastX = x
                lastY = y
                pendingX = x
                pendingY = y
                lastAt = SystemClock.uptimeMillis()
                send(service, Path().apply { moveTo(x, y) }, 1L, willContinue = true, first = true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (stroke == null || isUp) return false
                pendingX = x
                pendingY = y
                if (!busy) next(service)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (stroke == null) return false
                pendingX = x
                pendingY = y
                isUp = true
                if (!busy) next(service)
                return true
            }
            else -> return false
        }
    }

    private fun next(service: MirrorTouchAccessibilityService) {
        if (stroke == null) return
        val moved = pendingX != lastX || pendingY != lastY
        if (!moved && !isUp) return
        val now = SystemClock.uptimeMillis()
        val path = Path().apply {
            moveTo(lastX, lastY)
            lineTo(pendingX, pendingY)
        }
        val duration = (now - lastAt).coerceIn(1L, 100L)
        lastX = pendingX
        lastY = pendingY
        lastAt = now
        send(service, path, duration, willContinue = !isUp, first = false)
    }

    private fun send(
        service: MirrorTouchAccessibilityService,
        path: Path,
        duration: Long,
        willContinue: Boolean,
        first: Boolean
    ) {
        val nextStroke = if (first) {
            GestureDescription.StrokeDescription(path, 0L, duration, willContinue)
        } else {
            stroke?.continueStroke(path, 0L, duration, willContinue) ?: run {
                busy = false
                return
            }
        }
        stroke = nextStroke
        busy = true
        val builder = GestureDescription.Builder().addStroke(nextStroke)
        if (Build.VERSION.SDK_INT >= 30) builder.setDisplayId(Display.DEFAULT_DISPLAY)
        val accepted = service.dispatchGesture(builder.build(), object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                busy = false
                if (willContinue) next(service) else stroke = null
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                busy = false
                stroke = null
                isUp = false
            }
        }, null)
        if (!accepted) {
            busy = false
            stroke = null
            isUp = false
        }
    }

    fun cancel(service: MirrorTouchAccessibilityService) {
        if (stroke != null && !isUp) {
            isUp = true
            pendingX = lastX
            pendingY = lastY
            if (!busy) next(service)
        }
    }
}
