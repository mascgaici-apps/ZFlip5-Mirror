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
            if (parts.firstOrNull() == "P") {
                if (parts.size < 8) { println("ERR|malformed_multitouch|" + line); System.out.flush(); continue }
                val action = parts[1].toIntOrNull()
                val pointerCount = parts[2].toIntOrNull()
                val mode = parts[3].toIntOrNull()?.coerceIn(0, 2) ?: 0
                val sourceDownTime = parts[4].toLongOrNull()
                val sourceEventTime = parts[5].toLongOrNull()
                val sequence = parts[6].toLongOrNull() ?: -1L
                if (action == null || pointerCount == null || pointerCount !in 1..10 ||
                    parts.size != 7 + pointerCount || sourceDownTime == null || sourceEventTime == null
                ) { println("ERR|invalid_multitouch_header|" + line); System.out.flush(); continue }
                val masked = action and MotionEvent.ACTION_MASK
                val actionIndex = (action and MotionEvent.ACTION_POINTER_INDEX_MASK) shr MotionEvent.ACTION_POINTER_INDEX_SHIFT
                if (masked !in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE,
                        MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL) ||
                    ((masked == MotionEvent.ACTION_POINTER_DOWN || masked == MotionEvent.ACTION_POINTER_UP) && actionIndex !in 0 until pointerCount) ||
                    (masked == MotionEvent.ACTION_DOWN && pointerCount != 1) ||
                    (masked == MotionEvent.ACTION_UP && pointerCount != 1)
                ) { println("ERR|invalid_multitouch_action|" + line); System.out.flush(); continue }

                val values = ArrayList<FloatArray>(pointerCount)
                val ids = HashSet<Int>()
                var invalid = false
                for (i in 0 until pointerCount) {
                    val fields = parts[7 + i].split(':')
                    if (fields.size != 5) { invalid = true; break }
                    val id = fields[0].toIntOrNull()
                    val x = fields[1].toFloatOrNull()
                    val y = fields[2].toFloatOrNull()
                    val pressure = fields[3].toFloatOrNull()
                    val size = fields[4].toFloatOrNull()
                    if (id == null || id !in 0..31 || !ids.add(id) || x == null || y == null ||
                        pressure == null || size == null || !x.isFinite() || !y.isFinite() ||
                        !pressure.isFinite() || !size.isFinite()
                    ) { invalid = true; break }
                    values.add(floatArrayOf(id.toFloat(), x, y, pressure.coerceIn(0f, 1f), size.coerceIn(0f, 1f)))
                }
                if (invalid || values.size != pointerCount) {
                    println("ERR|invalid_multitouch_pointer|" + line); System.out.flush(); continue
                }
                val now = SystemClock.uptimeMillis()
                val normalized = gestureState?.acceptMulti(masked, pointerCount, actionIndex, sourceDownTime, sourceEventTime, now)
                if (strictGesturePolicy && normalized == null) {
                    println("ACK|0|seq=" + sequence + " mode=" + mode + " action=" + action +
                        " display=" + displayId + " error=" + gestureState?.rejectionReason)
                    System.out.flush(); continue
                }
                if (normalized != null) downTime = normalized.downTime
                else if (masked == MotionEvent.ACTION_DOWN) downTime = sourceDownTime.takeIf { it > 0L } ?: now
                val eventTime = normalized?.eventTime ?: sourceEventTime.takeIf { it >= downTime } ?: now
                val properties = Array(pointerCount) { i ->
                    MotionEvent.PointerProperties().apply {
                        id = values[i][0].toInt()
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                }
                val coordinates = Array(pointerCount) { i ->
                    MotionEvent.PointerCoords().apply {
                        x = values[i][1]; y = values[i][2]
                        pressure = values[i][3]; size = values[i][4]
                    }
                }
                val event = MotionEvent.obtain(downTime, eventTime, action, pointerCount, properties, coordinates,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                val started = SystemClock.elapsedRealtime()
                try {
                    setDisplayId.invoke(event, displayId)
                    val accepted = inject.invoke(inputManager, event, mode) as? Boolean ?: false
                    val elapsed = SystemClock.elapsedRealtime() - started
                    println("ACK|" + (if (accepted) 1 else 0) + "|seq=" + sequence + " action=" + action +
                        " pointers=" + pointerCount + " mode=" + mode + " display=" + displayId + " elapsedMs=" + elapsed)
                    System.out.flush()
                    if (!accepted) Log.e(TAG, "Multi-touch injection returned false action=" + action + " pointers=" + pointerCount)
                    else Log.i(TAG, "Multi-touch event accepted action=" + action + " pointers=" + pointerCount + " elapsedMs=" + elapsed)
                } catch (t: Throwable) {
                    val cause = t.cause ?: t
                    val detail = cause.javaClass.simpleName + ":" + (cause.message ?: "no_message")
                    println("ACK|0|seq=" + sequence + " action=" + action + " pointers=" + pointerCount +
                        " mode=" + mode + " display=" + displayId + " error=" + detail)
                    System.out.flush()
                    Log.e(TAG, "Multi-touch injection failed: " + detail, cause)
                } finally { event.recycle() }
                continue
            }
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