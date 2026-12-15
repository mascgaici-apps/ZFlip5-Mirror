package com.zflip5.mirror

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Process
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceControl
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Shizuku UserService. Mirrors logical display 0 into the cover SurfaceView
 * and injects cover touches directly into logical display 0.
 */
class PrivilegedShellService : IPrivilegedShell.Stub {
    private var appContext: Context? = null
    private val mirrorLock = Any()
    @Volatile private var activeMirrorSurface: SurfaceControl? = null
    private val touchLock = Any()
    private var coverPointerActive = false
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureLastX = 0f
    private var gestureLastY = 0f
    private var gestureDownTime = 0L
    @Volatile private var lastTouchResult = "尚未转发触摸"
    @Volatile private var deviceStateOverridden = false

    constructor() : super()
    constructor(context: Context) : super() { appContext = context.applicationContext }

    override fun getUid(): Int = Process.myUid()

    override fun startInnerMirror(): String {
        // Match the proven Z Flip cover-mirroring route: keep the inner logical display active
        // while folded so accessibility gestures can be dispatched to Display 0.
        val state = runCommand("/system/bin/cmd", "device_state", "state", "4")
        deviceStateOverridden = state.startsWith("exit=0")
        val enable = runCommand("/system/bin/cmd", "display", "enable-display", COVER_DISPLAY_ID)
        try { Thread.sleep(650L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        val launch = runCommand("/system/bin/am", "start", "--display", COVER_DISPLAY_ID,
            "-a", ACTION_SHOW, "-n", COVER_COMPONENT)
        return buildString {
            appendLine("正在请求内屏画面投射到外屏。")
            appendLine("内屏活动状态：${summarize(state)}")
            appendLine("外屏显示器启用：${summarize(enable)}")
            append("外屏镜像窗口：${summarize(launch)}")
        }
    }

    override fun restoreDeviceState(): String = synchronized(mirrorLock) {
        if (!deviceStateOverridden) return@synchronized "无需恢复设备折叠状态。"
        val result = runCommand("/system/bin/cmd", "device_state", "state", "reset")
        if (result.startsWith("exit=0")) deviceStateOverridden = false
        "设备折叠状态恢复：${summarize(result)}"
    }

    override fun attachCoverSurface(hostSurface: SurfaceControl, hostWidth: Int, hostHeight: Int): String =
        synchronized(mirrorLock) {
            if (!hostSurface.isValid) return@synchronized "错误：外屏承载窗口 Surface 无效。"
            if (hostWidth <= 0 || hostHeight <= 0) return@synchronized "错误：外屏窗口尺寸无效（${hostWidth}×${hostHeight}）。"
            val context = appContext ?: return@synchronized "错误：Shizuku 服务没有取得 Android Context。"
            val displayManager = context.getSystemService(DisplayManager::class.java)
                ?: return@synchronized "错误：系统 DisplayManager 不可用。"
            val sourceDisplay = displayManager.getDisplay(SOURCE_DISPLAY_ID)
                ?: return@synchronized "错误：找不到内屏逻辑显示器 Display 0。"
            stopSurfaceMirrorLocked()
            try {
                val surfaceClass = SurfaceControl::class.java
                val mirrorSurface = surfaceClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                val wmgClass = Class.forName("android.view.WindowManagerGlobal")
                val getWm = wmgClass.getDeclaredMethod("getWindowManagerService").apply { isAccessible = true }
                val wm = getWm.invoke(null)
                val iwmClass = Class.forName("android.view.IWindowManager")
                val mirrorMethod = iwmClass.getMethod("mirrorDisplay", Int::class.javaPrimitiveType!!, surfaceClass)
                    .apply { isAccessible = true }
                val created = mirrorMethod.invoke(wm, SOURCE_DISPLAY_ID, mirrorSurface) as? Boolean ?: false
                if (!created) return@synchronized "错误：系统拒绝创建内屏画面镜像。"
                activeMirrorSurface = mirrorSurface

                val transactionClass = Class.forName("android.view.SurfaceControl\$Transaction")
                val transaction = transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                transactionClass.getMethod("reparent", surfaceClass, surfaceClass).invoke(transaction, mirrorSurface, hostSurface)
                transactionClass.getMethod("setLayer", surfaceClass, Int::class.javaPrimitiveType!!).invoke(transaction, mirrorSurface, Int.MAX_VALUE)
                val sourceMode = sourceDisplay.mode
                val sourceWidth = sourceMode.physicalWidth
                val sourceHeight = sourceMode.physicalHeight
                val scale = minOf(hostWidth.toFloat() / sourceWidth, hostHeight.toFloat() / sourceHeight)
                val x = (hostWidth - sourceWidth * scale) / 2f
                val y = (hostHeight - sourceHeight * scale) / 2f
                transactionClass.getMethod("setScale", surfaceClass, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!)
                    .invoke(transaction, mirrorSurface, scale, scale)
                transactionClass.getMethod("setPosition", surfaceClass, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!)
                    .invoke(transaction, mirrorSurface, x, y)
                transactionClass.getMethod("show", surfaceClass).invoke(transaction, mirrorSurface)
                transactionClass.getMethod("apply").invoke(transaction)
                "内屏画面镜像已附加。\n来源：Display 0（${sourceWidth}×${sourceHeight}）\n外屏承载区：${hostWidth}×${hostHeight}\n等比缩放：${"%.4f".format(java.util.Locale.US, scale)}"
            } catch (t: Throwable) {
                stopSurfaceMirrorLocked()
                val cause = t.cause ?: t
                "镜像创建失败：${cause.javaClass.simpleName}: ${cause.message}"
            }
        }

    /**
     * Forward a complete cover-screen gesture through Android's native
     * shell input command. This avoids hidden IInputManager reflection, which
     * can silently fail on Samsung/Android builds even when Shizuku is granted.
     *
     * The gesture is replayed on Display 0 when the finger is lifted. A tap
     * becomes "input tap"; drags, scrolling and long-presses become "input swipe".
     */
    override fun injectCoverTouch(
        action: Int, x: Float, y: Float, downTime: Long, eventTime: Long,
        hostWidth: Int, hostHeight: Int
    ): Boolean = synchronized(touchLock) {
        if (hostWidth <= 0 || hostHeight <= 0) return@synchronized false
        val context = appContext ?: return@synchronized false
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(SOURCE_DISPLAY_ID)
            ?: return@synchronized false
        val mode = display.mode
        val sourceWidth = mode.physicalWidth
        val sourceHeight = mode.physicalHeight
        if (sourceWidth <= 0 || sourceHeight <= 0) return@synchronized false

        val scale = minOf(hostWidth.toFloat() / sourceWidth, hostHeight.toFloat() / sourceHeight)
        val offsetX = (hostWidth - sourceWidth * scale) / 2f
        val offsetY = (hostHeight - sourceHeight * scale) / 2f
        val rawX = (x - offsetX) / scale
        val rawY = (y - offsetY) / scale

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                if (rawX < 0f || rawY < 0f || rawX >= sourceWidth || rawY >= sourceHeight) {
                    coverPointerActive = false
                    return@synchronized false
                }
                coverPointerActive = true
                gestureStartX = rawX
                gestureStartY = rawY
                gestureLastX = rawX
                gestureLastY = rawY
                gestureDownTime = downTime
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!coverPointerActive) return@synchronized false
                gestureLastX = rawX.coerceIn(0f, (sourceWidth - 1).toFloat())
                gestureLastY = rawY.coerceIn(0f, (sourceHeight - 1).toFloat())
                true
            }
            MotionEvent.ACTION_UP -> {
                if (!coverPointerActive) return@synchronized false
                gestureLastX = rawX.coerceIn(0f, (sourceWidth - 1).toFloat())
                gestureLastY = rawY.coerceIn(0f, (sourceHeight - 1).toFloat())
                coverPointerActive = false

                val sx = gestureStartX.roundToInt().coerceIn(0, sourceWidth - 1)
                val sy = gestureStartY.roundToInt().coerceIn(0, sourceHeight - 1)
                val ex = gestureLastX.roundToInt().coerceIn(0, sourceWidth - 1)
                val ey = gestureLastY.roundToInt().coerceIn(0, sourceHeight - 1)
                val duration = (eventTime - gestureDownTime).coerceIn(1L, 10_000L)
                val distance = kotlin.math.hypot((ex - sx).toDouble(), (ey - sy).toDouble())
                val isTap = distance < 12.0 && duration < 450L

                Thread({
                    val args = if (isTap) {
                        arrayOf("/system/bin/input", "touchscreen", "-d", SOURCE_DISPLAY_ID.toString(), "tap", sx.toString(), sy.toString())
                    } else {
                        arrayOf("/system/bin/input", "touchscreen", "-d", SOURCE_DISPLAY_ID.toString(), "swipe",
                            sx.toString(), sy.toString(), ex.toString(), ey.toString(), duration.toString())
                    }
                    runCatching {
                        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
                        if (!process.waitFor(5, TimeUnit.SECONDS)) {
                            process.destroyForcibly()
                            lastTouchResult = "触摸转发超时：input 命令未退出"
                        } else {
                            val output = process.inputStream.bufferedReader().use { it.readText() }
                            lastTouchResult = if (process.exitValue() == 0) "触摸命令已执行：Display $SOURCE_DISPLAY_ID" else
                                "触摸转发失败(exit=${process.exitValue()}): ${output.take(180)}"
                        }
                    }.onFailure {
                        lastTouchResult = "触摸转发异常：${it.javaClass.simpleName}: ${it.message}"
                    }
                }, "cover-touch-forward").apply { isDaemon = true; start() }
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                coverPointerActive = false
                true
            }
            else -> false
        }
    }

    override fun detachCoverSurface(): String = synchronized(mirrorLock) {
        stopSurfaceMirrorLocked()
        "外屏镜像已解除。"
    }

    private fun stopSurfaceMirrorLocked() {
        val mirror = activeMirrorSurface ?: return
        activeMirrorSurface = null
        runCatching {
            val surfaceClass = SurfaceControl::class.java
            val transactionClass = Class.forName("android.view.SurfaceControl\$Transaction")
            val transaction = transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            transactionClass.getMethod("remove", surfaceClass).invoke(transaction, mirror)
            transactionClass.getMethod("apply").invoke(transaction)
            runCatching { surfaceClass.getMethod("release").invoke(mirror) }
        }
    }

    override fun execute(command: String): String {
        if (!isAllowedCommand(command)) return "exit=126\n拒绝执行：命令不在白名单中。"
        return try {
            val child = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            val output = StringBuilder()
            val reader = Thread { runCatching { child.inputStream.bufferedReader().use { output.append(it.readText()) } } }
                .apply { isDaemon = true; start() }
            if (!child.waitFor(10, TimeUnit.SECONDS)) {
                child.destroyForcibly(); reader.join(500); "exit=124\n命令超时\n$output"
            } else { reader.join(1500); "exit=${child.exitValue()}\n${output.toString().trim()}" }
        } catch (t: Throwable) { "exit=125\n执行失败：${t.javaClass.simpleName}: ${t.message}" }
    }

    private fun runCommand(vararg args: String): String = try {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread { runCatching { process.inputStream.bufferedReader().use { output.append(it.readText()) } } }
            .apply { isDaemon = true; start() }
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly(); reader.join(500); "exit=124\n命令超时"
        } else { reader.join(1500); "exit=${process.exitValue()}\n${output.toString().trim()}" }
    } catch (t: Throwable) { "exit=125\n${t.javaClass.simpleName}: ${t.message}" }

    private fun summarize(result: String): String = result.replace('\n', ' ').take(220)
    private fun isAllowedCommand(command: String): Boolean =
        command == "id" || command == "dumpsys display" ||
        command == "dumpsys SurfaceFlinger --display-id" ||
        command == "cmd device_state print-states" || command == "cmd device_state state" ||
        command == "cmd display help"

    companion object {
        private const val SOURCE_DISPLAY_ID = 0
        private const val COVER_DISPLAY_ID = "1"
        private const val ACTION_SHOW = "com.zflip5.mirror.action.SHOW_COVER_MIRROR"
        private const val COVER_COMPONENT = "com.zflip5.mirror/.CoverMirrorActivity"
        private const val INJECT_ASYNC = 0
    }
}
