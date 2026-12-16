package com.zflip5.mirror

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Single-finger fallback for mirror input. Explicitly targets the inner logical display,
 * rather than whichever display currently owns accessibility focus.
 */
class MirrorTouchAccessibilityService : AccessibilityService() {
    @Volatile private var connected = false
    @Volatile private var interrupted = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        interrupted = false
        connected = true
        instance = this
        reportGestureStatus("无障碍服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        interrupted = true
        LiveTouch.cancel(this)
        reportGestureStatus("无障碍服务收到系统中断，正在等待系统恢复")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        interrupted = false
        LiveTouch.cancel(this)
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        interrupted = false
        LiveTouch.cancel(this)
        if (instance === this) instance = null
        super.onDestroy()
    }

    internal fun isServiceReady(): Boolean = connected && !interrupted

    @Volatile var gestureStatusListener: ((String) -> Unit)? = null
    @Volatile private var lastGestureStatus: String = "尚未收到手势回调"

    fun getGestureStatus(): String = lastGestureStatus

    internal fun reportGestureStatus(message: String) {
        lastGestureStatus = message
        gestureStatusListener?.invoke(message)
    }

    fun forwardTouch(action: Int, x: Float, y: Float): Boolean =
        LiveTouch.forward(this, action, x, y)

    companion object {
        @Volatile var instance: MirrorTouchAccessibilityService? = null
            private set

        /** True only while Android has actually connected the service instance. */
        fun isConnected(): Boolean = instance?.isServiceReady() == true
    }
}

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
                return send(service, Path().apply { moveTo(x, y) }, 1L, true, true)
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
        val path = Path().apply { moveTo(lastX, lastY); lineTo(pendingX, pendingY) }
        val duration = (now - lastAt).coerceIn(1L, 100L)
        lastX = pendingX
        lastY = pendingY
        lastAt = now
        send(service, path, duration, !isUp, false)
    }

    private fun send(
        service: MirrorTouchAccessibilityService,
        path: Path,
        duration: Long,
        willContinue: Boolean,
        first: Boolean
    ): Boolean {
        val nextStroke = if (first) {
            GestureDescription.StrokeDescription(path, 0L, duration, willContinue)
        } else {
            stroke?.continueStroke(path, 0L, duration, willContinue) ?: run {
                busy = false
                return false
            }
        }
        stroke = nextStroke
        busy = true
        val builder = GestureDescription.Builder().addStroke(nextStroke)
        builder.setDisplayId(Display.DEFAULT_DISPLAY)
        val accepted = service.dispatchGesture(builder.build(), object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                busy = false
                service.reportGestureStatus("系统回调：当前手势片段完成（不代表目标应用已执行操作）")
                if (willContinue) next(service) else stroke = null
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                busy = false
                stroke = null
                isUp = false
                service.reportGestureStatus("系统回调：dispatchGesture 被取消；可能是显示焦点/手势冲突或系统策略拒绝")
            }
        }, null)
        if (!accepted) {
            busy = false
            stroke = null
            isUp = false
        }
        return accepted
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
