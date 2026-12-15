package com.zflip5.mirror

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Process
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceControl
import java.util.concurrent.TimeUnit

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

    constructor() : super()
    constructor(context: Context) : super() { appContext = context.applicationContext }

    override fun getUid(): Int = Process.myUid()

    override fun startInnerMirror(): String {
        val enable = runCommand("/system/bin/cmd", "display", "enable-display", COVER_DISPLAY_ID)
        try { Thread.sleep(350L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        val launch = runCommand("/system/bin/am", "start", "--display", COVER_DISPLAY_ID,
            "-a", ACTION_SHOW, "-n", COVER_COMPONENT)
        return buildString {
            appendLine("正在请求内屏画面投射到外屏。")
            appendLine("外屏显示器启用：${summarize(enable)}")
            append("外屏镜像窗口：${summarize(launch)}")
        }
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
     * Map one-finger touch coordinates from the fit-center preview back to
     * the source display. Injection is asynchronous to keep the cover UI responsive.
     */
    override fun injectCoverTouch(
        action: Int, x: Float, y: Float, downTime: Long, eventTime: Long,
        hostWidth: Int, hostHeight: Int
    ): Boolean = synchronized(touchLock) {
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE &&
            action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) return@synchronized false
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
        val rawSourceX = (x - offsetX) / scale
        val rawSourceY = (y - offsetY) / scale

        if (action == MotionEvent.ACTION_DOWN) {
            // A tap beginning in the letterbox must not become an accidental edge tap.
            if (rawSourceX < 0f || rawSourceY < 0f || rawSourceX >= sourceWidth || rawSourceY >= sourceHeight) {
                coverPointerActive = false
                return@synchronized false
            }
            coverPointerActive = true
        } else if (!coverPointerActive) {
            return@synchronized false
        }

        // Once a gesture starts on the image, clamp moves at the image edge so an
        // outside drag still receives a matching UP/CANCEL and cannot leave touch stuck.
        val sourceX = rawSourceX.coerceIn(0f, (sourceWidth - 1).toFloat())
        val sourceY = rawSourceY.coerceIn(0f, (sourceHeight - 1).toFloat())
        var event: MotionEvent? = null
        val injected = try {
            event = MotionEvent.obtain(downTime, eventTime, action, sourceX, sourceY, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
                .invoke(event, SOURCE_DISPLAY_ID)
            val serviceManager = Class.forName("android.os.ServiceManager")
            val getService = serviceManager.getDeclaredMethod("getService", String::class.java).apply { isAccessible = true }
            val binder = getService.invoke(null, "input") as? android.os.IBinder ?: throw IllegalStateException("Input service unavailable")
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stub.getMethod("asInterface", android.os.IBinder::class.java)
            val inputManager = asInterface.invoke(null, binder) ?: throw IllegalStateException("Input manager unavailable")
            val inputInterface = Class.forName("android.hardware.input.IInputManager")
            val inject = inputInterface.getMethod("injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType)
            (inject.invoke(inputManager, event, INJECT_ASYNC) as? Boolean) == true
        } catch (_: Throwable) {
            false
        } finally {
            event?.recycle()
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || (action == MotionEvent.ACTION_DOWN && !coverPointerActive)) {
                coverPointerActive = false
            }
        }
        if (action == MotionEvent.ACTION_DOWN && !injected) coverPointerActive = false
        injected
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
