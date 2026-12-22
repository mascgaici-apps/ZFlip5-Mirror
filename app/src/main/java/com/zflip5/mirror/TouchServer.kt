package com.zflip5.mirror

import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent

/** Shizuku-shell input process; mode 2 validates delivery for the first gesture. */
object TouchServer {
    private const val TAG = "ZFlip5MirrorInput"

    @JvmStatic fun main(args: Array<String>) {
        Looper.prepareMainLooper()
        val inputManager = runCatching {
            Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
        }.getOrElse {
            Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)
        } ?: error("InputManager instance unavailable")
        val inject = inputManager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        val setDisplayId = MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        val displayId = args.firstOrNull()?.toIntOrNull() ?: 0
        val strictGesturePolicy = args.getOrNull(1) == "strict"
        val gestureState = if (strictGesturePolicy) TouchGestureState() else null
        var downTime = 0L
        println("ready")
        println("INFO|pid=" + Process.myPid() + " uid=" + Process.myUid() + " display=" + displayId + " manager=" + inputManager.javaClass.name + " inject=" + inject.name + " touchPolicy=" + if (strictGesturePolicy) "oneui85_lossless" else "legacy")
        System.out.flush()
        val input = System.`in`.bufferedReader()
        while (true) {
            val line = input.readLine() ?: break
            val parts = line.trim().split(' ')
            if (parts.size !in 3..7) { println("ERR|malformed|" + line); System.out.flush(); continue }
            val kind = parts[0].singleOrNull()
            val finger = parts[2].split(':')
            if (kind !in listOf('D', 'M', 'U', 'C') || finger.size != 3) {
                println("ERR|malformed_touch|" + line); System.out.flush(); continue
            }
            val pointerId = finger[0].toIntOrNull()
            val x = finger[1].toFloatOrNull()
            val y = finger[2].toFloatOrNull()
            val mode = parts.getOrNull(3)?.toIntOrNull()?.coerceIn(0, 2) ?: 0
            val sourceDownTime = parts.getOrNull(4)?.toLongOrNull()
            val sourceEventTime = parts.getOrNull(5)?.toLongOrNull()
            val sequence = parts.getOrNull(6)?.toLongOrNull() ?: -1L
            if (pointerId == null || x == null || y == null || !x.isFinite() || !y.isFinite()) {
                println("ERR|invalid_coordinates|" + line); System.out.flush(); continue
            }
            val action = when (kind) {
                'D' -> MotionEvent.ACTION_DOWN
                'M' -> MotionEvent.ACTION_MOVE
                'U' -> MotionEvent.ACTION_UP
                'C' -> MotionEvent.ACTION_CANCEL
                else -> continue
            }
            // One UI 8.5+ validates gesture boundaries and keeps event time monotonic.
            // One UI 7.0 remains on the exact legacy timestamp path.
            val now = SystemClock.uptimeMillis()
            val normalized = gestureState?.accept(kind!!, sourceDownTime ?: 0L, sourceEventTime ?: 0L, now)
            if (strictGesturePolicy && normalized == null) {
                println("ACK|0|seq=" + sequence + " mode=" + mode + " action=" + action + " display=" + displayId + " error=" + gestureState?.rejectionReason)
                System.out.flush()
                continue
            }
            if (normalized != null) {
                downTime = normalized.downTime
            } else if (action == MotionEvent.ACTION_DOWN) {
                downTime = sourceDownTime?.takeIf { it > 0L } ?: now
            }
            val eventTime = normalized?.eventTime ?: (sourceEventTime?.takeIf { it >= downTime } ?: now)
            val properties = arrayOf(MotionEvent.PointerProperties().apply { id = pointerId; toolType = MotionEvent.TOOL_TYPE_FINGER })
            val coordinates = arrayOf(MotionEvent.PointerCoords().apply {
                this.x = x; this.y = y
                pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
                size = 1f
            })
            val event = MotionEvent.obtain(downTime, eventTime, action, 1, properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            val started = SystemClock.elapsedRealtime()
            try {
                setDisplayId.invoke(event, displayId)
                val accepted = inject.invoke(inputManager, event, mode) as? Boolean ?: false
                val elapsed = SystemClock.elapsedRealtime() - started
                println("ACK|" + (if (accepted) 1 else 0) + "|seq=" + sequence + " kind=" + kind + " mode=" + mode + " action=" + action + " display=" + displayId + " x=" + x + " y=" + y + " downTime=" + downTime + " eventTime=" + eventTime + " elapsedMs=" + elapsed)
                System.out.flush()
                if (!accepted) Log.e(TAG, "Injection returned false mode=" + mode + " action=" + action + " display=" + displayId)
                else Log.i(TAG, "Input event finished mode=" + mode + " action=" + action + " display=" + displayId + " elapsedMs=" + elapsed)
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                val detail = cause.javaClass.simpleName + ":" + (cause.message ?: "no_message")
                println("ACK|0|seq=" + sequence + " mode=" + mode + " action=" + action + " display=" + displayId + " error=" + detail)
                System.out.flush()
                Log.e(TAG, "MotionEvent injection failed: " + detail, cause)
            } finally { event.recycle() }
        }
    }
}