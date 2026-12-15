package com.zflip5.mirror

import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent

/**
 * Dedicated Shizuku-shell process. It acknowledges each event only after Android's
 * input dispatcher has decided whether the event can be injected.
 */
object TouchServer {
    private const val TAG = "ZFlip5MirrorInput"
    private const val INJECT_WAIT_FOR_RESULT = 1
    private const val INJECT_WAIT_FOR_FINISHED = 2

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
                acknowledge(false, "malformed_line")
                continue
            }
            val kind = parts[0].singleOrNull()
            val finger = parts[2].split(':')
            if (kind !in listOf('D', 'M', 'U', 'C') || finger.size != 3) {
                acknowledge(false, "malformed_touch")
                continue
            }
            val pointerId = finger[0].toIntOrNull()
            val x = finger[1].toFloatOrNull()
            val y = finger[2].toFloatOrNull()
            if (pointerId == null || x == null || y == null) {
                acknowledge(false, "invalid_coordinates")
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
                // A tap's DOWN/UP must reach and finish in the foreground app, not merely
                // pass the dispatcher's permission/focus check. MOVE remains result-synchronous
                // to avoid stalling every high-frequency drag sample.
                val mode = if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                    INJECT_WAIT_FOR_FINISHED
                } else {
                    INJECT_WAIT_FOR_RESULT
                }
                val accepted = inject.invoke(inputManager, event, mode) as? Boolean ?: false
                acknowledge(accepted, "mode=$mode action=$action display=$displayId x=$x y=$y")
                if (!accepted) Log.e(TAG, "Input dispatcher rejected action=$action display=$displayId x=$x y=$y")
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                val detail = "${cause.javaClass.simpleName}:${cause.message ?: "no_message"}"
                acknowledge(false, detail)
                Log.e(TAG, "MotionEvent injection failed action=$action display=$displayId", cause)
            } finally {
                event.recycle()
            }
        }
    }

    private fun acknowledge(accepted: Boolean, detail: String) {
        val safe = detail.replace('|', '/').replace('\n', ' ').take(180)
        println("ACK|${if (accepted) 1 else 0}|$safe")
        System.out.flush()
    }
}
