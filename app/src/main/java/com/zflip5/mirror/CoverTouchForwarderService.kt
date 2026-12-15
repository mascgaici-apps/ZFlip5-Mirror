package com.zflip5.mirror

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.TouchInteractionController
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.accessibility.AccessibilityEvent
import kotlin.math.min

/**
 * Cover-display touch forwarding using a per-logical-display controller.
 *
 * Unlike the global MotionEvent source subscription, TouchInteractionController is
 * obtained for the smaller display only. All ordinary gestures are delegated back
 * to the system unless the user explicitly enables forwarding and a mirror request
 * is recorded. This path still requires real Samsung-device validation.
 */
class CoverTouchForwarderService : AccessibilityService() {
    private val displayManager by lazy { getSystemService(DisplayManager::class.java) }
    private var controller: TouchInteractionController? = null
    private var controllerCallback: TouchInteractionController.Callback? = null
    private var coverDisplayId = Display.INVALID_DISPLAY
    private var innerDisplayId = Display.INVALID_DISPLAY

    private var gesturePath: Path? = null
    private var gestureDownTime = 0L
    private var targetWidth = 0
    private var targetHeight = 0
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var coverRotation = Surface.ROTATION_0
    private var innerRotation = Surface.ROTATION_0
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var lastMappedPoint: Pair<Float, Float>? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshController()
        override fun onDisplayRemoved(displayId: Int) = refreshController()
        override fun onDisplayChanged(displayId: Int) = refreshController()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // A service/process restart must never silently resume remote touch injection.
        getSharedPreferences("cover_touch", MODE_PRIVATE)
            .edit().putBoolean("forwarding_active", false).apply()
        if (Build.VERSION.SDK_INT < 33) return

        runCatching {
            serviceInfo = serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
            }
            setServiceInfo(serviceInfo)
            displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            refreshController()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        resetGesture()
    }

    override fun onDestroy() {
        runCatching { controller?.unregisterAllCallbacks() }
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        controller = null
        controllerCallback = null
        super.onDestroy()
    }

    private fun refreshController() {
        if (Build.VERSION.SDK_INT < 33) return
        val displays = displayManager.displays
        if (displays.size < 2) {
            disableForwardingAndUnregister()
            return
        }

        val measured = displays.mapNotNull { display ->
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            val area = metrics.widthPixels.toLong() * metrics.heightPixels.toLong()
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) null
            else Triple(display.displayId, metrics.widthPixels, metrics.heightPixels).let { Triple(it, area, display.rotation) }
        }.sortedByDescending { it.second }

        val inner = measured.firstOrNull() ?: run {
            disableForwardingAndUnregister()
            return
        }
        val cover = measured.lastOrNull() ?: run {
            disableForwardingAndUnregister()
            return
        }
        if (inner.first.first == cover.first.first) {
            disableForwardingAndUnregister()
            return
        }

        val newCoverId = cover.first.first
        val newInnerId = inner.first.first
        val newSourceWidth = cover.first.second
        val newSourceHeight = cover.first.third
        val newTargetWidth = inner.first.second
        val newTargetHeight = inner.first.third
        val newCoverRotation = cover.third
        val newInnerRotation = inner.third
        if (controller != null &&
            coverDisplayId == newCoverId &&
            innerDisplayId == newInnerId &&
            sourceWidth == newSourceWidth &&
            sourceHeight == newSourceHeight &&
            targetWidth == newTargetWidth &&
            targetHeight == newTargetHeight &&
            coverRotation == newCoverRotation &&
            innerRotation == newInnerRotation
        ) return

        unregisterController()
        coverDisplayId = newCoverId
        innerDisplayId = newInnerId
        sourceWidth = newSourceWidth
        sourceHeight = newSourceHeight
        targetWidth = newTargetWidth
        targetHeight = newTargetHeight
        coverRotation = newCoverRotation
        innerRotation = newInnerRotation
        resetGesture()

        // The current mapper uses the displays' logical coordinate spaces directly.
        // If Samsung reports different rotations, fail closed rather than dispatching
        // touches to a potentially wrong location until an explicit rotation transform exists.
        if (coverRotation != innerRotation) {
            disableForwardingAndUnregister()
            return
        }

        scale = min(sourceWidth.toFloat() / targetWidth, sourceHeight.toFloat() / targetHeight)
        if (scale <= 0f) {
            unregisterController()
            return
        }
        offsetX = (sourceWidth - targetWidth * scale) / 2f
        offsetY = (sourceHeight - targetHeight * scale) / 2f

        runCatching {
            val selected = getTouchInteractionController(coverDisplayId)
            val callback = object : TouchInteractionController.Callback {
                override fun onMotionEvent(event: MotionEvent) {
                    handleTouchEvent(selected, event)
                }

                override fun onStateChanged(state: Int) {
                    if (state == TouchInteractionController.STATE_CLEAR ||
                        state == TouchInteractionController.STATE_DELEGATING
                    ) resetGesture()
                }
            }
            selected.registerCallback(mainExecutor, callback)
            controller = selected
            controllerCallback = callback
        }.onFailure {
            unregisterController()
        }
    }

    private fun disableForwardingAndUnregister() {
        getSharedPreferences("cover_touch", MODE_PRIVATE)
            .edit().putBoolean("forwarding_active", false).apply()
        unregisterController()
    }

    private fun unregisterController() {
        runCatching { controller?.unregisterAllCallbacks() }
        controller = null
        controllerCallback = null
        coverDisplayId = Display.INVALID_DISPLAY
        innerDisplayId = Display.INVALID_DISPLAY
        resetGesture()
    }

    private fun handleTouchEvent(sourceController: TouchInteractionController, event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> beginGesture(sourceController, event)
            MotionEvent.ACTION_MOVE -> appendMove(event)
            MotionEvent.ACTION_UP -> finishGesture(event)
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_POINTER_UP -> {
                // Multi-touch forwarding is not implemented yet. Complete the already
                // captured single-finger segment, then delegate the remaining interaction.
                finishGesture(event, allowPointerEvent = true)
                runCatching { sourceController.requestDelegating() }
                resetGesture()
            }
            MotionEvent.ACTION_CANCEL -> {
                resetGesture()
                runCatching { sourceController.requestDelegating() }
            }
        }
    }

    private fun beginGesture(sourceController: TouchInteractionController, event: MotionEvent) {
        resetGesture()
        if (!isForwardingEnabled() || event.pointerCount != 1 || innerDisplayId == Display.INVALID_DISPLAY) {
            runCatching { sourceController.requestDelegating() }
            return
        }
        val point = mapPoint(event.rawX, event.rawY)
        if (point == null) {
            runCatching { sourceController.requestDelegating() }
            return
        }
        gestureDownTime = event.eventTime
        gesturePath = Path().apply { moveTo(point.first, point.second) }
        lastMappedPoint = point
    }

    private fun appendMove(event: MotionEvent) {
        val path = gesturePath ?: return
        if (event.pointerCount != 1) return
        val point = mapPoint(event.rawX, event.rawY) ?: return
        path.lineTo(point.first, point.second)
        lastMappedPoint = point
    }

    private fun finishGesture(event: MotionEvent, allowPointerEvent: Boolean = false) {
        val path = gesturePath ?: return resetGesture()
        if (!allowPointerEvent && event.pointerCount != 1) return resetGesture()

        val finalPoint = mapPoint(event.rawX, event.rawY) ?: lastMappedPoint
        if (finalPoint != null) path.lineTo(finalPoint.first, finalPoint.second)
        val duration = (event.eventTime - gestureDownTime).coerceIn(60L, 8_000L)
        val gesture = runCatching {
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
                .setDisplayId(innerDisplayId)
                .build()
        }.getOrNull()
        if (gesture != null) dispatchGesture(gesture, null, null)
        resetGesture()
    }

    private fun isForwardingEnabled(): Boolean {
        val modeEnabled = getSharedPreferences("cover_touch", MODE_PRIVATE)
            .getBoolean("forwarding_active", false)
        val mirrorTarget = getSharedPreferences("physical_display_mirror", MODE_PRIVATE)
            .getLong("target_display_id", Long.MIN_VALUE)
        return modeEnabled && mirrorTarget != Long.MIN_VALUE
    }

    private fun mapPoint(x: Float, y: Float): Pair<Float, Float>? {
        if (innerDisplayId == Display.INVALID_DISPLAY || coverDisplayId == Display.INVALID_DISPLAY || scale <= 0f) return null
        val localX = x - offsetX
        val localY = y - offsetY
        val renderedWidth = targetWidth * scale
        val renderedHeight = targetHeight * scale
        if (localX < 0f || localY < 0f || localX > renderedWidth || localY > renderedHeight) return null
        return (localX / scale).coerceIn(0f, targetWidth.toFloat()) to
            (localY / scale).coerceIn(0f, targetHeight.toFloat())
    }

    private fun resetGesture() {
        gesturePath = null
        gestureDownTime = 0L
        lastMappedPoint = null
    }
}
