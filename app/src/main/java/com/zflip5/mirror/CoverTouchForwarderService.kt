package com.zflip5.mirror

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import kotlin.math.min

/**
 * Optional cover-touch forwarder.
 *
 * On Android 14+ the service subscribes to touchscreen MotionEvents. Events originating
 * on the smaller cover display are translated into the coordinate space of the larger
 * inner display and replayed there using the public accessibility gesture API.
 *
 * This is intentionally opt-in: enabling the service intercepts cover touchscreen input.
 */
class CoverTouchForwarderService : AccessibilityService() {
    private var gesturePath: Path? = null
    private var gestureDownTime = 0L
    private var sourceDisplayId = -1
    private var targetDisplayId = -1
    private var targetWidth = 0
    private var targetHeight = 0
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var gestureInvalid = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Deliberately do not subscribe to SOURCE_TOUCHSCREEN yet.
        // Android routes subscribed MotionEvent sources exclusively to this service,
        // rather than forwarding them to the normal system input pipeline. The public
        // API cannot filter this subscription by display, so enabling it here could
        // swallow touches on both inner and cover displays. Keep this service inert
        // until a per-display input interception path is proven on Samsung firmware.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        resetGesture()
    }

    override fun onMotionEvent(event: MotionEvent) {
        if (Build.VERSION.SDK_INT < 34) return
        if ((event.source and InputDevice.SOURCE_TOUCHSCREEN) != InputDevice.SOURCE_TOUCHSCREEN) return

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> beginGesture(event)
            MotionEvent.ACTION_MOVE -> appendMove(event)
            MotionEvent.ACTION_UP -> finishGesture(event)
            MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_POINTER_UP -> resetGesture()
        }
    }

    private fun beginGesture(event: MotionEvent) {
        resetGesture()
        if (event.pointerCount != 1) return
        val eventDisplayId = readEventDisplayId(event)
        // getDisplayId() is a hidden framework API on Android; if OEM policy blocks
        // reflection, fail closed rather than guessing which screen produced the touch.
        if (eventDisplayId < 0 || !resolveDisplays(eventDisplayId)) return
        gestureDownTime = event.eventTime
        gesturePath = Path()
        val point = mapPoint(event.x, event.y) ?: run {
            gestureInvalid = true
            return
        }
        gesturePath?.moveTo(point.first, point.second)
    }

    private fun appendMove(event: MotionEvent) {
        val path = gesturePath ?: return
        if (gestureInvalid || event.pointerCount != 1) {
            gestureInvalid = true
            return
        }
        val point = mapPoint(event.x, event.y) ?: run {
            gestureInvalid = true
            return
        }
        path.lineTo(point.first, point.second)
    }

    private fun finishGesture(event: MotionEvent) {
        val path = gesturePath
        if (path == null || gestureInvalid || event.pointerCount != 1) {
            resetGesture()
            return
        }
        val point = mapPoint(event.x, event.y)
        if (point == null) {
            resetGesture()
            return
        }
        path.lineTo(point.first, point.second)
        val duration = (event.eventTime - gestureDownTime).coerceIn(60L, 8_000L)
        val gesture = runCatching {
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
                .setDisplayId(targetDisplayId)
                .build()
        }.getOrNull()
        if (gesture != null) {
            dispatchGesture(gesture, null, null)
        }
        resetGesture()
    }

    private fun readEventDisplayId(event: MotionEvent): Int = runCatching {
        val method = android.view.InputEvent::class.java.getMethod("getDisplayId")
        (method.invoke(event) as? Int) ?: -1
    }.getOrDefault(-1)

    private fun resolveDisplays(inputId: Int): Boolean {
        if (inputId < 0) return false
        val displays = getSystemService(DisplayManager::class.java).displays
        if (displays.size < 2) return false
        val metrics = displays.associate { display ->
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
            display.displayId to (dm.widthPixels to dm.heightPixels)
        }
        val ordered = displays.mapNotNull { display ->
            val size = metrics[display.displayId] ?: return@mapNotNull null
            Triple(display.displayId, size.first, size.second)
        }.sortedByDescending { it.second.toLong() * it.third.toLong() }
        val inner = ordered.firstOrNull() ?: return false
        val cover = ordered.lastOrNull() ?: return false
        if (inner.first == cover.first || inputId != cover.first) return false

        sourceDisplayId = cover.first
        targetDisplayId = inner.first
        sourceWidth = cover.second
        sourceHeight = cover.third
        targetWidth = inner.second
        targetHeight = inner.third

        // Fit the inner-screen aspect ratio inside the cover panel, centered with letterboxing.
        scale = min(sourceWidth.toFloat() / targetWidth, sourceHeight.toFloat() / targetHeight)
        if (scale <= 0f) return false
        offsetX = (sourceWidth - targetWidth * scale) / 2f
        offsetY = (sourceHeight - targetHeight * scale) / 2f
        return true
    }

    private fun mapPoint(x: Float, y: Float): Pair<Float, Float>? {
        if (sourceDisplayId < 0 || targetDisplayId < 0 || scale <= 0f) return null
        val localX = x - offsetX
        val localY = y - offsetY
        val renderedWidth = targetWidth * scale
        val renderedHeight = targetHeight * scale
        // Ignore touches in the letterboxed margins; do not turn them into edge touches.
        if (localX < 0f || localY < 0f || localX > renderedWidth || localY > renderedHeight) return null
        return (localX / scale).coerceIn(0f, targetWidth.toFloat()) to
            (localY / scale).coerceIn(0f, targetHeight.toFloat())
    }

    private fun resetGesture() {
        gesturePath = null
        gestureDownTime = 0L
        sourceDisplayId = -1
        targetDisplayId = -1
        gestureInvalid = false
    }
}
