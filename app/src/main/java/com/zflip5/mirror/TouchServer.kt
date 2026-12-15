package com.zflip5.mirror

import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent

/**
 * Dedicated Shizuku-shell process. Reads an ordered stream from stdin and injects
 * MotionEvents asynchronously, matching OpenCover's app_process approach.
 * A successful enqueue is not evidence that the target application handled the event.
 */
object TouchServer {
    private const val TAG = "ZFlip5MirrorInput"

    @JvmStatic
    fun main(args: Array<String>) {
        Looper.prepareMainLooper()
        val inputManager = runCatching {
            Class.forName("android.hardware.input.InputManagerGlobal")
                .getMethod("getInstance").invoke(null)
        }.getOrElse {
            Class.forName("android.hardware.input.InputManager")
                .getMethod("getInstance").invoke(null)
        } ?: error("InputManager instance unavailable")

        val inject = inputManager.javaClass.getMethod(
            "injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType
        )
        val setDisplayId = MotionEvent::class.java.getMethod(
            "setDisplayId", Int::class.javaPrimitiveType
        )

        val displayId = args.firstOrNull()?.toIntOrNull() ?: 0
        var downTime = 0L
        println("ready")
        System.out.flush()

        val input = System.`in`.bufferedReader()
        while (true) {
            val line = input.readLine() ?: break
            val parts = line.trim().split(' ')
            if (parts.size != 3) {
                Log.e(TAG, "Malformed input line: $line")
                continue
            }
            val kind = parts[0].singleOrNull()
            val finger = parts[2].split(':')
            if (kind !in listOf('D', 'M', 'U', 'C') || finger.size != 3) {
                Log.e(TAG, "Malformed touch line: $line")
                continue
            }
            val pointerId = finger[0].toIntOrNull()
            val x = finger[1].toFloatOrNull()
            val y = finger[2].toFloatOrNull()
            if (pointerId == null || x == null || y == null) {
                Log.e(TAG, "Invalid touch coordinates: $line")
                continue
            }

            val action = when (kind) {
                'D' -> MotionEvent.ACTION_DOWN
                'M' -> MotionEvent.ACTION_MOVE
                'U' -> MotionEvent.ACTION_UP
                'C' -> MotionEvent.ACTION_CANCEL
                else -> continue
            }
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) downTime = now

            val properties = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = pointerId
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            )
            val coordinates = arrayOf(
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
                    size = 1f
                }
            )
            val event = MotionEvent.obtain(
                downTime, now, action, 1, properties, coordinates,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            )
            try {
                setDisplayId.invoke(event, displayId)
                // Mode 0 is asynchronous: do not block the stream waiting for target-window completion.
                // The caller serializes DOWN/MOVE/UP so every segment remains in gesture order.
                val accepted = inject.invoke(inputManager, event, 0) as? Boolean ?: false
                val detail = "action=$action display=$displayId x=$x y=$y"
                println("ACK|${if (accepted) 1 else 0}|$detail")
                System.out.flush()
                if (!accepted) Log.e(TAG, "InputDispatcher rejected $detail")
                else Log.d(TAG, "Enqueued $detail")
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                val detail = "${cause.javaClass.simpleName}:${cause.message ?: "no_message"}"
                println("ACK|0|$detail")
                System.out.flush()
                Log.e(TAG, "MotionEvent injection failed action=$action display=$displayId: $detail", cause)
            } finally {
                event.recycle()
            }
        }
    }

}
