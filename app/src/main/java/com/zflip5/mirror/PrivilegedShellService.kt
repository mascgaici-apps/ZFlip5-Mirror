package com.zflip5.mirror

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Process
import android.util.Log
import android.view.SurfaceControl
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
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
    private var touchProcess: java.lang.Process? = null
    private var touchWriter: BufferedWriter? = null
    // Match OpenCover's input path: one ordered writer, with no per-event Binder wait.
    private val touchWriteExecutor = Executors.newSingleThreadExecutor { Thread(it, "mirror-touch-writer").apply { isDaemon = true } }
    private var touchGeneration = 0L
    @Volatile private var lastTouchResult = "尚未转发触摸"
    @Volatile private var deviceStateOverridden = false

    constructor() : super()
    constructor(context: Context) : super() { appContext = context.applicationContext }

    override fun getUid(): Int = Process.myUid()

    override fun getTouchStatus(): String = lastTouchResult

    override fun startInnerMirror(): String {
        // Keep the inner logical display active while folded; input is injected by a
        // dedicated Shizuku-shell app_process into Display 0.
        val state = runCommand("/system/bin/cmd", "device_state", "state", "4")
        deviceStateOverridden = state.startsWith("exit=0")
        val enable = runCommand("/system/bin/cmd", "display", "enable-display", COVER_DISPLAY_ID)
        try { Thread.sleep(900L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }

        // A mirrored SurfaceControl layer does not itself create an input-focused app window
        // on the source display. OpenCover's working folded-mirror flow first establishes a
        // foreground Home task on Display 0 while device state 4 keeps both displays active.
        val innerHome = runCommand(
            "/system/bin/am", "start", "--display", SOURCE_DISPLAY_ID.toString(),
            "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME"
        )
        try { Thread.sleep(650L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }

        val touch = startTouchServer()
        val launch = runCommand("/system/bin/am", "start", "--display", COVER_DISPLAY_ID,
            "-a", ACTION_SHOW, "-n", COVER_COMPONENT)
        val focus = runCommand("/system/bin/dumpsys", "window", "displays")
            .lineSequence()
            .filter { it.contains("mCurrentFocus") || it.contains("mFocusedApp") || it.contains("Display #0") }
            .take(8).joinToString(" | ").take(500)
        return buildString {
            appendLine("正在请求内屏画面投射到外屏。")
            appendLine("双屏设备状态：${summarize(state)}")
            appendLine("外屏显示器启用：${summarize(enable)}")
            appendLine("内屏前台窗口初始化：${summarize(innerHome)}")
            appendLine("Display 0 焦点：${focus.ifBlank { "系统未提供焦点摘要" }}")
            appendLine("实时触摸通道：${summarize(touch)}")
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

    /** Enqueue live cover coordinates; the dedicated shell process injects them asynchronously in order. */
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
        val px = rawX.coerceIn(0f, (sourceWidth - 1).toFloat())
        val py = rawY.coerceIn(0f, (sourceHeight - 1).toFloat())

        var accepted = true
        when (action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                if (rawX < 0f || rawY < 0f || rawX >= sourceWidth || rawY >= sourceHeight) {
                    coverPointerActive = false
                    return@synchronized false
                }
                if (!ensureTouchServerLocked()) return@synchronized false
                coverPointerActive = writeTouchLocked('D', px, py)
                accepted = coverPointerActive
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!coverPointerActive) return@synchronized false
                if (!ensureTouchServerLocked()) return@synchronized false
                accepted = writeTouchLocked('M', px, py)
                if (!accepted) coverPointerActive = false
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (!coverPointerActive) return@synchronized false
                accepted = writeTouchLocked('U', px, py)
                coverPointerActive = false
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                if (coverPointerActive) accepted = writeTouchLocked('C', px, py)
                coverPointerActive = false
            }
            else -> return@synchronized false
        }
        accepted
    }

    /**
     * Start a persistent app_process running as Shizuku's shell identity.
     * This mirrors OpenCover's proven path: construct real MotionEvents and inject
     * them through InputManagerGlobal with an explicit target display ID.
     */
    private fun startTouchServer(): String = synchronized(touchLock) {
        if (ensureTouchServerLocked()) "实时输入进程已启动；异步单线程触控通道就绪（Display 0）" else lastTouchResult
    }

    private fun ensureTouchServerLocked(): Boolean {
        if (touchWriter != null && touchProcess?.isAlive == true) return true
        stopTouchServerLocked()
        val apk = appContext?.applicationInfo?.sourceDir ?: run {
            lastTouchResult = "无法取得 APK 路径"
            return false
        }
        return try {
            val quotedApk = "'" + apk.replace("'", "'\\''") + "'"
            val command = "CLASSPATH=$quotedApk exec /system/bin/app_process / com.zflip5.mirror.TouchServer 0"
            val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(false).start()
            val reader = process.inputStream.bufferedReader()
            Thread {
                try { process.errorStream.bufferedReader().useLines { lines -> lines.forEach { Log.w("ZFlip5MirrorInput", it) } } }
                catch (_: Throwable) { }
            }.apply { isDaemon = true; name = "mirror-touch-stderr"; start() }
            val ready = reader.readLine()
            if (ready != "ready") {
                val detail = ready ?: "进程提前退出"
                process.destroy()
                lastTouchResult = "实时输入进程启动失败：${detail.take(180)}"
                return false
            }
            touchProcess = process
            touchWriter = BufferedWriter(OutputStreamWriter(process.outputStream))
            Thread {
                try {
                    reader.useLines { lines ->
                        lines.forEach { line ->
                            val fields = line.split('|', limit = 3)
                            if (fields.size == 3 && fields[0] == "ACK") {
                                lastTouchResult = if (fields[1] == "1") {
                                    "输入分发器已接受事件（${fields[2]}）；目标应用执行结果未确认"
                                } else {
                                    "输入分发器拒绝事件（${fields[2]}）"
                                }
                            } else {
                                Log.d("ZFlip5MirrorInput", line)
                            }
                        }
                    }
                } catch (_: Throwable) { }
            }.apply { isDaemon = true; name = "mirror-touch-output"; start() }
            lastTouchResult = "实时 MotionEvent 注入进程已就绪；事件将异步送入 Display 0"
            true
        } catch (t: Throwable) {
            lastTouchResult = "实时输入进程异常：${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    private fun writeTouchLocked(kind: Char, x: Float, y: Float): Boolean {
        val writer = touchWriter
        if (writer == null || touchProcess?.isAlive != true) {
            lastTouchResult = "实时输入进程未运行，事件 $kind 未发送"
            return false
        }
        val line = "$kind 0 0:$x:$y"
        val generation = touchGeneration
        return try {
            touchWriteExecutor.execute {
                synchronized(touchLock) {
                    if (generation != touchGeneration) return@synchronized
                    val activeWriter = touchWriter ?: return@synchronized
                    try {
                        activeWriter.write(line)
                        activeWriter.newLine()
                        activeWriter.flush()
                        lastTouchResult = "事件 $kind 已异步发送到输入进程（Display 0）；目标应用执行结果未确认"
                    } catch (t: Throwable) {
                        lastTouchResult = "异步发送事件 $kind 失败：${t.javaClass.simpleName}: ${t.message}"
                        stopTouchServerLocked()
                    }
                }
            }
            lastTouchResult = "事件 $kind 已加入有序触控队列（Display 0）；目标应用执行结果未确认"
            true
        } catch (t: Throwable) {
            lastTouchResult = "触控队列不可用：${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    private fun stopTouchServerLocked() {
        touchGeneration++
        runCatching { touchWriter?.close() }
        touchWriter = null
        runCatching { touchProcess?.destroy() }
        touchProcess = null
        coverPointerActive = false
    }

    override fun detachCoverSurface(): String = synchronized(mirrorLock) {
        stopSurfaceMirrorLocked()
        "外屏镜像已解除。"
    }

    private fun stopSurfaceMirrorLocked() {
        synchronized(touchLock) { stopTouchServerLocked() }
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
    }
}
