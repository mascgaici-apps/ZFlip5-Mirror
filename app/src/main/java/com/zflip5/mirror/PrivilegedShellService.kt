package com.zflip5.mirror

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Process
import android.util.Log
import android.view.SurfaceControl
import android.util.DisplayMetrics
import kotlin.math.hypot
import kotlin.math.roundToInt
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Shizuku UserService. Mirrors logical display 0 into the cover SurfaceView
 * and injects cover touches directly into logical display 0.
 */
class PrivilegedShellService : IPrivilegedShell.Stub {
    private var appContext: Context? = null
    private val mirrorLock = Any()
    @Volatile private var activeMirrorSurface: SurfaceControl? = null
    @Volatile private var mirrorSourceWidth = 0
    @Volatile private var mirrorSourceHeight = 0
    @Volatile private var mirrorHostWidth = 0
    @Volatile private var mirrorHostHeight = 0
    private val touchLock = Any()
    private var coverPointerActive = false
    private val touchReplayExecutor = Executors.newSingleThreadExecutor { Thread(it, "mirror-input-replay").apply { isDaemon = true } }
    private var replayGestureActive = false
    private var replayDownX = 0f
    private var replayDownY = 0f
    private var replayLastX = 0f
    private var replayLastY = 0f
    private var replayDownTime = 0L
    @Volatile private var replayGeneration = 0L
    private var touchProcess: java.lang.Process? = null
    private var touchWriter: BufferedWriter? = null
    // Match OpenCover's input path: one ordered writer, with no per-event Binder wait.
    private val touchWriteExecutor = Executors.newSingleThreadExecutor { Thread(it, "mirror-touch-writer").apply { isDaemon = true } }
    private var touchGeneration = 0L
    @Volatile private var lastTouchResult = "尚未转发触摸"
    private val coverEventCount = AtomicLong()
    private val serverAckCount = AtomicLong()
    private val serverRejectCount = AtomicLong()
    @Volatile private var serverInfo = "输入进程信息尚未返回"
    @Volatile private var lastCoverEvent = "尚无外屏触摸事件"
    @Volatile private var lastServerAck = "尚无输入 ACK"
    @Volatile private var firstServerAck = "尚无首个输入 ACK"
    @Volatile private var touchMappingInfo = "尚无坐标映射信息"
    @Volatile private var mirrorTransformInfo = "尚无镜像变换信息"
    @Volatile private var diagnosticModeArmed = true
    @Volatile private var activeGestureMode = 0
    @Volatile private var deviceStateOverridden = false

    constructor() : super()
    constructor(context: Context) : super() { appContext = context.applicationContext }

    override fun getUid(): Int = Process.myUid()

    override fun getTouchStatus(): String = lastTouchResult

    /**
     * Read the authoritative orientation consumed by InputDispatcher for Display 0.
     * Samsung can report Display.rotation=0 while its active input viewport is ROTATION_90.
     */
    override fun getInputViewportOrientation(): Int = getInputViewportGeometry().firstOrNull() ?: -1

    /** Returns [orientation, logicalWidth, logicalHeight] from InputDispatcher's active viewport. */
    override fun getInputViewportGeometry(): IntArray {
        val dump = runCommand("/system/bin/dumpsys", "input")
        val viewport = dump.lineSequence().firstOrNull {
            it.contains("Viewport") && it.contains("displayId=0")
        } ?: return intArrayOf(-1, 0, 0)
        val orientation = Regex("orientation=(\\d+)").find(viewport)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
        val frame = Regex("logicalFrame=\\[\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*\\]")
            .find(viewport) ?: return intArrayOf(orientation, 0, 0)
        val values = frame.groupValues
        val left = values[1].toIntOrNull() ?: return intArrayOf(orientation, 0, 0)
        val top = values[2].toIntOrNull() ?: return intArrayOf(orientation, 0, 0)
        val right = values[3].toIntOrNull() ?: return intArrayOf(orientation, 0, 0)
        val bottom = values[4].toIntOrNull() ?: return intArrayOf(orientation, 0, 0)
        val width = right - left
        val height = bottom - top
        return if (orientation in 0..3 && width > 0 && height > 0) intArrayOf(orientation, width, height)
        else intArrayOf(orientation, 0, 0)
    }

    override fun getTouchDiagnostics(): String {
        val inputDump = runCommand("/system/bin/dumpsys", "input")
        val windowDump = runCommand("/system/bin/dumpsys", "window", "displays")
        val displayDump = runCommand("/system/bin/dumpsys", "display")
        fun relevant(source: String, patterns: List<String>, limit: Int = 10): String {
            val found = source.lineSequence().filter { line -> patterns.any { line.contains(it, ignoreCase = true) } }.take(limit).joinToString("\n").take(1800)
            return found.ifBlank { "未检索到相关字段" }
        }
        return buildString {
            appendLine("ZFlip5-Mirror 触摸诊断")
            appendLine("Shizuku PID=" + Process.myPid() + " UID=" + Process.myUid() + " touchProcessAlive=" + (touchProcess?.isAlive == true) + " touchProcessInfo=" + serverInfo)
            appendLine("输入服务：" + serverInfo)
            appendLine("外屏事件已转发：" + coverEventCount.get() + " 输入ACK成功：" + serverAckCount.get() + " 输入ACK失败：" + serverRejectCount.get())
            appendLine("首个手势同步验证待触发：" + diagnosticModeArmed + "（WAIT_FOR_FINISH=2）")
            appendLine("镜像变换参数：" + mirrorTransformInfo)
            appendLine("坐标映射参数：" + touchMappingInfo)
            appendLine("首个系统 ACK：" + firstServerAck)
            appendLine("最近外屏事件：" + lastCoverEvent)
            appendLine("最近系统ACK：" + lastServerAck)
            appendLine("最近通道状态：" + lastTouchResult)
            appendLine("--- dumpsys input ---")
            appendLine(relevant(inputDump, listOf("Focused", "focus", "displayId=0", "Injection", "Dispatching"), 12))
            appendLine("--- window display focus ---")
            appendLine(relevant(windowDump, listOf("Display #0", "mCurrentFocus", "mFocusedApp", "mInputMethodTarget"), 12))
            appendLine("--- display 0 state ---")
            appendLine(relevant(displayDump, listOf("DisplayDeviceInfo", "mDisplayId=0", "Display 0", "state=ON", "mState=ON"), 10))
        }
    }

    override fun startInnerMirror(): String {
        // Keep the inner logical display active while folded; completed cover gestures
        // are replayed with the platform input command onto Display 0.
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

            val transactionClass = Class.forName("android.view.SurfaceControl" + '$' + "Transaction")
                val transaction = transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                transactionClass.getMethod("reparent", surfaceClass, surfaceClass).invoke(transaction, mirrorSurface, hostSurface)
                transactionClass.getMethod("setLayer", surfaceClass, Int::class.javaPrimitiveType!!).invoke(transaction, mirrorSurface, Int.MAX_VALUE)
                val viewport = getInputViewportGeometry()
                val viewportOrientation = viewport.getOrNull(0) ?: -1
                val logicalWidth = viewport.getOrNull(1) ?: 0
                val logicalHeight = viewport.getOrNull(2) ?: 0
                val bufferWidth = sourceDisplay.mode.physicalWidth
                val bufferHeight = sourceDisplay.mode.physicalHeight
                if (viewportOrientation !in 0..3 || logicalWidth <= 0 || logicalHeight <= 0 ||
                    bufferWidth <= 0 || bufferHeight <= 0
                ) {
                    stopSurfaceMirrorLocked()
                    return@synchronized "错误：无法读取 Display 0 的有效缓冲区/逻辑视口尺寸，已停止猜测画面变换。"
                }
                // mirrorDisplay() exposes the source display's logical layer-stack space,
                // not the panel's native mode buffer. On the folded Z Flip 5 these differ:
                // panel mode can remain 1080x2640 while the active layer-stack rect is 2640x1080.
                // Applying the panel rotation to this already-rotated logical layer rotates it
                // a second time and places the image in the wrong corner. Fit the mirror root
                // directly from the authoritative InputDispatcher logical viewport.
                val layerWidth = logicalWidth
                val layerHeight = logicalHeight
                val transform = SurfaceMirrorTransform.create(
                    layerWidth, layerHeight, logicalWidth, logicalHeight,
                    0, hostWidth, hostHeight
                )
                mirrorSourceWidth = logicalWidth
                mirrorSourceHeight = logicalHeight
                mirrorHostWidth = hostWidth
                mirrorHostHeight = hostHeight
                mirrorTransformInfo = "panelMode=${bufferWidth}x${bufferHeight} layerSpace=${layerWidth}x${layerHeight} viewport=${logicalWidth}x${logicalHeight} inputOrientation=${viewportOrientation} appliedRotation=0 host=${hostWidth}x${hostHeight} image=${"%.1f".format(java.util.Locale.US, transform.displayedWidth)}x${"%.1f".format(java.util.Locale.US, transform.displayedHeight)} matrix=[${transform.dsdx},${transform.dsdy};${transform.dtdx},${transform.dtdy}] pos=(${transform.positionX},${transform.positionY})"
                val setMatrix = transactionClass.getMethod(
                    "setMatrix", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                )
                setMatrix.invoke(
                    transaction, mirrorSurface,
                    transform.dsdx, transform.dtdx, transform.dsdy, transform.dtdy
                )
                transactionClass.getMethod(
                    "setPosition", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                ).invoke(transaction, mirrorSurface, transform.positionX, transform.positionY)
                transactionClass.getMethod("show", surfaceClass).invoke(transaction, mirrorSurface)
                transactionClass.getMethod("apply").invoke(transaction)
                "内屏画面镜像已附加。\\n面板模式：${bufferWidth}×${bufferHeight}\\n镜像图层坐标：${layerWidth}×${layerHeight} 输入方向=${viewportOrientation} 图层额外旋转=0°\\n外屏承载区：${hostWidth}×${hostHeight}\\n画面区域：${"%.1f".format(java.util.Locale.US, transform.displayedWidth)}×${"%.1f".format(java.util.Locale.US, transform.displayedHeight)}\\nMatrix=[${transform.dsdx},${transform.dsdy};${transform.dtdx},${transform.dtdy}] Position=(${"%.1f".format(java.util.Locale.US, transform.positionX)},${"%.1f".format(java.util.Locale.US, transform.positionY)})"
            } catch (t: Throwable) {
                stopSurfaceMirrorLocked()
                val cause = t.cause ?: t
                "镜像创建失败：${cause.javaClass.simpleName}: ${cause.message}"
            }
        }

    /** Apply the same live scale/translation used by CoverMirrorActivity's inverse touch mapping. */
    override fun updateMirrorTransform(scale: Float, positionX: Float, positionY: Float): Boolean =
        synchronized(mirrorLock) {
            val mirror = activeMirrorSurface ?: return@synchronized false
            if (!mirror.isValid || !scale.isFinite() || scale <= 0f ||
                !positionX.isFinite() || !positionY.isFinite() ||
                mirrorSourceWidth <= 0 || mirrorSourceHeight <= 0 ||
                mirrorHostWidth <= 0 || mirrorHostHeight <= 0
            ) return@synchronized false
            try {
                val surfaceClass = SurfaceControl::class.java
                val transactionClass = Class.forName("android.view.SurfaceControl\$Transaction")
                val transaction = transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                transactionClass.getMethod(
                    "setMatrix", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                ).invoke(transaction, mirror, scale, 0f, 0f, scale)
                transactionClass.getMethod(
                    "setPosition", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                ).invoke(transaction, mirror, positionX, positionY)
                transactionClass.getMethod("apply").invoke(transaction)
                mirrorTransformInfo = "interactive scale=$scale source=${mirrorSourceWidth}x${mirrorSourceHeight} host=${mirrorHostWidth}x${mirrorHostHeight} pos=(${positionX},${positionY})"
                true
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                lastTouchResult = "更新镜像位置/缩放失败：${cause.javaClass.simpleName}: ${cause.message}"
                false
            }
        }

    /**
     * Record one cover stroke and replay it with Android's shell input command.
     * The platform command chooses a real touchscreen device and waits for input dispatch.
     * Tap, long-press and straight drag/swipe are replayed after ACTION_UP.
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
        val physicalWidth = mode.physicalWidth
        val physicalHeight = mode.physicalHeight
        if (physicalWidth <= 0 || physicalHeight <= 0) return@synchronized false

        // The mirror layer uses physical mode pixels; shell input uses logical display coordinates.
        val metrics = DisplayMetrics()
        runCatching { display.getRealMetrics(metrics) }
        val logicalWidth = metrics.widthPixels.takeIf { it > 0 } ?: physicalWidth
        val logicalHeight = metrics.heightPixels.takeIf { it > 0 } ?: physicalHeight
        val scale = minOf(hostWidth.toFloat() / physicalWidth, hostHeight.toFloat() / physicalHeight)
        val offsetX = (hostWidth - physicalWidth * scale) / 2f
        val offsetY = (hostHeight - physicalHeight * scale) / 2f
        val rawX = (x - offsetX) / scale
        val rawY = (y - offsetY) / scale
        if (action == android.view.MotionEvent.ACTION_DOWN &&
            (rawX < 0f || rawY < 0f || rawX >= physicalWidth || rawY >= physicalHeight)
        ) {
            replayGestureActive = false
            return@synchronized false
        }
        val physicalX = rawX.coerceIn(0f, (physicalWidth - 1).toFloat())
        val physicalY = rawY.coerceIn(0f, (physicalHeight - 1).toFloat())
        val inputX = (physicalX * logicalWidth / physicalWidth).coerceIn(0f, (logicalWidth - 1).toFloat())
        val inputY = (physicalY * logicalHeight / physicalHeight).coerceIn(0f, (logicalHeight - 1).toFloat())

        when (action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                replayGestureActive = true
                replayDownX = inputX
                replayDownY = inputY
                replayLastX = inputX
                replayLastY = inputY
                replayDownTime = if (downTime > 0L) downTime else eventTime
                true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!replayGestureActive) return@synchronized false
                replayLastX = inputX
                replayLastY = inputY
                true
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (!replayGestureActive) return@synchronized false
                replayLastX = inputX
                replayLastY = inputY
                replayGestureActive = false
                val x1 = replayDownX.roundToInt()
                val y1 = replayDownY.roundToInt()
                val x2 = replayLastX.roundToInt()
                val y2 = replayLastY.roundToInt()
                val duration = (eventTime - replayDownTime).coerceIn(1L, 60_000L)
                val distance = hypot((replayLastX - replayDownX).toDouble(), (replayLastY - replayDownY).toDouble()).toFloat()
                val isTap = distance < 14f && duration < 500L
                val generation = replayGeneration
                try {
                    touchReplayExecutor.execute {
                        if (generation != replayGeneration) return@execute
                        val result = if (isTap) {
                            runCommand("/system/bin/input", "-d", SOURCE_DISPLAY_ID.toString(), "tap", x2.toString(), y2.toString())
                        } else {
                            val replayDuration = duration.coerceAtLeast(80L)
                            runCommand(
                                "/system/bin/input", "-d", SOURCE_DISPLAY_ID.toString(), "swipe",
                                x1.toString(), y1.toString(), x2.toString(), y2.toString(), replayDuration.toString()
                            )
                        }
                        lastTouchResult = if (result.startsWith("exit=0")) {
                            if (isTap) "Inner display tap executed" else "Inner display swipe/long-press executed"
                        } else {
                            "Inner display input command failed: ${result.take(240)}"
                        }
                        Log.i("ZFlip5MirrorInput", lastTouchResult)
                    }
                    true
                } catch (t: Throwable) {
                    lastTouchResult = "Touch replay queue failed: ${t.javaClass.simpleName}: ${t.message}"
                    false
                }
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                replayGestureActive = false
                true
            }
            else -> false
        }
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
                                if (fields[1] == "1") serverAckCount.incrementAndGet() else serverRejectCount.incrementAndGet()
                                lastServerAck = line
                                if (firstServerAck == "尚无首个输入 ACK") firstServerAck = line
                                lastTouchResult = if (fields[1] == "1") "系统输入注入成功：" + fields[2] else "系统输入注入失败：" + fields[2]
                            } else if (line.startsWith("INFO|")) {
                                serverInfo = line.removePrefix("INFO|")
                            } else {
                                Log.d("ZFlip5MirrorInput", line)
                                if (line.startsWith("ERR|")) lastServerAck = line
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

    override fun sendTouchEvent(
        action: Int, x: Float, y: Float, coverX: Float, coverY: Float,
        coverWidth: Int, coverHeight: Int, rotation: Int,
        physicalWidth: Int, physicalHeight: Int, logicalWidth: Int, logicalHeight: Int,
        downTime: Long, eventTime: Long
    ): Boolean = synchronized(touchLock) {
        val kind = when (action) {
            android.view.MotionEvent.ACTION_DOWN -> 'D'
            android.view.MotionEvent.ACTION_MOVE -> 'M'
            android.view.MotionEvent.ACTION_UP -> 'U'
            android.view.MotionEvent.ACTION_CANCEL -> 'C'
            else -> return@synchronized false
        }
        if (kind == 'D' && !ensureTouchServerLocked()) return@synchronized false
        if (kind == 'D') activeGestureMode = if (diagnosticModeArmed) 2 else 0
        coverEventCount.incrementAndGet()
        touchMappingInfo = "viewportOrientation=" + rotation + " viewport=" + physicalWidth + "x" + physicalHeight + " touchTarget=" + logicalWidth + "x" + logicalHeight
        lastCoverEvent = "kind=" + kind + " cover=(" + coverX + "," + coverY + ")/" + coverWidth + "x" + coverHeight + " mapped=(" + x + "," + y + ") display=0 mode=" + activeGestureMode
        if (touchWriter == null || touchProcess?.isAlive != true) {
            lastTouchResult = "实时触摸进程未就绪，事件 $kind 未发送"
            return@synchronized false
        }
        val queued = writeTouchLocked(kind, x, y, downTime, eventTime)
        if (kind == 'U' || kind == 'C') {
            if (activeGestureMode == 2) diagnosticModeArmed = false
            activeGestureMode = 0
        }
        queued
    }

    private fun writeTouchLocked(kind: Char, x: Float, y: Float, downTime: Long, eventTime: Long): Boolean {
        val writer = touchWriter
        if (writer == null || touchProcess?.isAlive != true) {
            lastTouchResult = "实时输入进程未运行，事件 $kind 未发送"
            return false
        }
        val line = "$kind 0 0:$x:$y $activeGestureMode $downTime $eventTime"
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
        replayGeneration++
        replayGestureActive = false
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
        // Clear ownership before invoking hidden SurfaceControl APIs so a failed
        // remove cannot leave this service believing an obsolete layer is active.
        val mirror = activeMirrorSurface
        activeMirrorSurface = null
        mirrorSourceWidth = 0
        mirrorSourceHeight = 0
        mirrorHostWidth = 0
        mirrorHostHeight = 0
        if (mirror != null) {
            val surfaceClass = SurfaceControl::class.java
            val transactionClass = Class.forName("android.view.SurfaceControl" + 36.toChar() + "Transaction")
            val transaction = runCatching {
                transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            }.getOrNull()
            try {
                if (transaction != null) {
                    runCatching {
                        transactionClass.getMethod("remove", surfaceClass).invoke(transaction, mirror)
                        transactionClass.getMethod("apply").invoke(transaction)
                    }
                }
            } finally {
                runCatching { transactionClass.getMethod("close").invoke(transaction) }
                runCatching { surfaceClass.getMethod("release").invoke(mirror) }
            }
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
}Transaction")
                val transaction = transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                transactionClass.getMethod("reparent", surfaceClass, surfaceClass).invoke(transaction, mirrorSurface, hostSurface)
                transactionClass.getMethod("setLayer", surfaceClass, Int::class.javaPrimitiveType!!).invoke(transaction, mirrorSurface, Int.MAX_VALUE)
                val viewport = getInputViewportGeometry()
                val viewportOrientation = viewport.getOrNull(0) ?: -1
                val logicalWidth = viewport.getOrNull(1) ?: 0
                val logicalHeight = viewport.getOrNull(2) ?: 0
                val bufferWidth = sourceDisplay.mode.physicalWidth
                val bufferHeight = sourceDisplay.mode.physicalHeight
                if (viewportOrientation !in 0..3 || logicalWidth <= 0 || logicalHeight <= 0 ||
                    bufferWidth <= 0 || bufferHeight <= 0
                ) {
                    stopSurfaceMirrorLocked()
                    return@synchronized "错误：无法读取 Display 0 的有效缓冲区/逻辑视口尺寸，已停止猜测画面变换。"
                }
                // mirrorDisplay() exposes the source display's logical layer-stack space,
                // not the panel's native mode buffer. On the folded Z Flip 5 these differ:
                // panel mode can remain 1080x2640 while the active layer-stack rect is 2640x1080.
                // Applying the panel rotation to this already-rotated logical layer rotates it
                // a second time and places the image in the wrong corner. Fit the mirror root
                // directly from the authoritative InputDispatcher logical viewport.
                val layerWidth = logicalWidth
                val layerHeight = logicalHeight
                val transform = SurfaceMirrorTransform.create(
                    layerWidth, layerHeight, logicalWidth, logicalHeight,
                    0, hostWidth, hostHeight
                )
                mirrorSourceWidth = logicalWidth
                mirrorSourceHeight = logicalHeight
                mirrorHostWidth = hostWidth
                mirrorHostHeight = hostHeight
                mirrorTransformInfo = "panelMode=${bufferWidth}x${bufferHeight} layerSpace=${layerWidth}x${layerHeight} viewport=${logicalWidth}x${logicalHeight} inputOrientation=${viewportOrientation} appliedRotation=0 host=${hostWidth}x${hostHeight} image=${"%.1f".format(java.util.Locale.US, transform.displayedWidth)}x${"%.1f".format(java.util.Locale.US, transform.displayedHeight)} matrix=[${transform.dsdx},${transform.dsdy};${transform.dtdx},${transform.dtdy}] pos=(${transform.positionX},${transform.positionY})"
                val setMatrix = transactionClass.getMethod(
                    "setMatrix", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                )
                setMatrix.invoke(
                    transaction, mirrorSurface,
                    transform.dsdx, transform.dtdx, transform.dsdy, transform.dtdy
                )
                transactionClass.getMethod(
                    "setPosition", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                ).invoke(transaction, mirrorSurface, transform.positionX, transform.positionY)
                transactionClass.getMethod("show", surfaceClass).invoke(transaction, mirrorSurface)
                transactionClass.getMethod("apply").invoke(transaction)
                "内屏画面镜像已附加。\\n面板模式：${bufferWidth}×${bufferHeight}\\n镜像图层坐标：${layerWidth}×${layerHeight} 输入方向=${viewportOrientation} 图层额外旋转=0°\\n外屏承载区：${hostWidth}×${hostHeight}\\n画面区域：${"%.1f".format(java.util.Locale.US, transform.displayedWidth)}×${"%.1f".format(java.util.Locale.US, transform.displayedHeight)}\\nMatrix=[${transform.dsdx},${transform.dsdy};${transform.dtdx},${transform.dtdy}] Position=(${"%.1f".format(java.util.Locale.US, transform.positionX)},${"%.1f".format(java.util.Locale.US, transform.positionY)})"
            } catch (t: Throwable) {
                stopSurfaceMirrorLocked()
                val cause = t.cause ?: t
                "镜像创建失败：${cause.javaClass.simpleName}: ${cause.message}"
            }
        }

    /** Apply the same live scale/translation used by CoverMirrorActivity's inverse touch mapping. */
    override fun updateMirrorTransform(scale: Float, positionX: Float, positionY: Float): Boolean =
        synchronized(mirrorLock) {
            val mirror = activeMirrorSurface ?: return@synchronized false
            if (!mirror.isValid || !scale.isFinite() || scale <= 0f ||
                !positionX.isFinite() || !positionY.isFinite() ||
                mirrorSourceWidth <= 0 || mirrorSourceHeight <= 0 ||
                mirrorHostWidth <= 0 || mirrorHostHeight <= 0
            ) return@synchronized false
            try {
                val surfaceClass = SurfaceControl::class.java
                val transactionClass = Class.forName("android.view.SurfaceControl\$Transaction")
                val transaction = transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                transactionClass.getMethod(
                    "setMatrix", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                ).invoke(transaction, mirror, scale, 0f, 0f, scale)
                transactionClass.getMethod(
                    "setPosition", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                ).invoke(transaction, mirror, positionX, positionY)
                transactionClass.getMethod("apply").invoke(transaction)
                mirrorTransformInfo = "interactive scale=$scale source=${mirrorSourceWidth}x${mirrorSourceHeight} host=${mirrorHostWidth}x${mirrorHostHeight} pos=(${positionX},${positionY})"
                true
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                lastTouchResult = "更新镜像位置/缩放失败：${cause.javaClass.simpleName}: ${cause.message}"
                false
            }
        }

    /**
     * Record one cover stroke and replay it with Android's shell input command.
     * The platform command chooses a real touchscreen device and waits for input dispatch.
     * Tap, long-press and straight drag/swipe are replayed after ACTION_UP.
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
        val physicalWidth = mode.physicalWidth
        val physicalHeight = mode.physicalHeight
        if (physicalWidth <= 0 || physicalHeight <= 0) return@synchronized false

        // The mirror layer uses physical mode pixels; shell input uses logical display coordinates.
        val metrics = DisplayMetrics()
        runCatching { display.getRealMetrics(metrics) }
        val logicalWidth = metrics.widthPixels.takeIf { it > 0 } ?: physicalWidth
        val logicalHeight = metrics.heightPixels.takeIf { it > 0 } ?: physicalHeight
        val scale = minOf(hostWidth.toFloat() / physicalWidth, hostHeight.toFloat() / physicalHeight)
        val offsetX = (hostWidth - physicalWidth * scale) / 2f
        val offsetY = (hostHeight - physicalHeight * scale) / 2f
        val rawX = (x - offsetX) / scale
        val rawY = (y - offsetY) / scale
        if (action == android.view.MotionEvent.ACTION_DOWN &&
            (rawX < 0f || rawY < 0f || rawX >= physicalWidth || rawY >= physicalHeight)
        ) {
            replayGestureActive = false
            return@synchronized false
        }
        val physicalX = rawX.coerceIn(0f, (physicalWidth - 1).toFloat())
        val physicalY = rawY.coerceIn(0f, (physicalHeight - 1).toFloat())
        val inputX = (physicalX * logicalWidth / physicalWidth).coerceIn(0f, (logicalWidth - 1).toFloat())
        val inputY = (physicalY * logicalHeight / physicalHeight).coerceIn(0f, (logicalHeight - 1).toFloat())

        when (action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                replayGestureActive = true
                replayDownX = inputX
                replayDownY = inputY
                replayLastX = inputX
                replayLastY = inputY
                replayDownTime = if (downTime > 0L) downTime else eventTime
                true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!replayGestureActive) return@synchronized false
                replayLastX = inputX
                replayLastY = inputY
                true
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (!replayGestureActive) return@synchronized false
                replayLastX = inputX
                replayLastY = inputY
                replayGestureActive = false
                val x1 = replayDownX.roundToInt()
                val y1 = replayDownY.roundToInt()
                val x2 = replayLastX.roundToInt()
                val y2 = replayLastY.roundToInt()
                val duration = (eventTime - replayDownTime).coerceIn(1L, 60_000L)
                val distance = hypot((replayLastX - replayDownX).toDouble(), (replayLastY - replayDownY).toDouble()).toFloat()
                val isTap = distance < 14f && duration < 500L
                val generation = replayGeneration
                try {
                    touchReplayExecutor.execute {
                        if (generation != replayGeneration) return@execute
                        val result = if (isTap) {
                            runCommand("/system/bin/input", "-d", SOURCE_DISPLAY_ID.toString(), "tap", x2.toString(), y2.toString())
                        } else {
                            val replayDuration = duration.coerceAtLeast(80L)
                            runCommand(
                                "/system/bin/input", "-d", SOURCE_DISPLAY_ID.toString(), "swipe",
                                x1.toString(), y1.toString(), x2.toString(), y2.toString(), replayDuration.toString()
                            )
                        }
                        lastTouchResult = if (result.startsWith("exit=0")) {
                            if (isTap) "Inner display tap executed" else "Inner display swipe/long-press executed"
                        } else {
                            "Inner display input command failed: ${result.take(240)}"
                        }
                        Log.i("ZFlip5MirrorInput", lastTouchResult)
                    }
                    true
                } catch (t: Throwable) {
                    lastTouchResult = "Touch replay queue failed: ${t.javaClass.simpleName}: ${t.message}"
                    false
                }
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                replayGestureActive = false
                true
            }
            else -> false
        }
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
                                if (fields[1] == "1") serverAckCount.incrementAndGet() else serverRejectCount.incrementAndGet()
                                lastServerAck = line
                                if (firstServerAck == "尚无首个输入 ACK") firstServerAck = line
                                lastTouchResult = if (fields[1] == "1") "系统输入注入成功：" + fields[2] else "系统输入注入失败：" + fields[2]
                            } else if (line.startsWith("INFO|")) {
                                serverInfo = line.removePrefix("INFO|")
                            } else {
                                Log.d("ZFlip5MirrorInput", line)
                                if (line.startsWith("ERR|")) lastServerAck = line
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

    override fun sendTouchEvent(
        action: Int, x: Float, y: Float, coverX: Float, coverY: Float,
        coverWidth: Int, coverHeight: Int, rotation: Int,
        physicalWidth: Int, physicalHeight: Int, logicalWidth: Int, logicalHeight: Int,
        downTime: Long, eventTime: Long
    ): Boolean = synchronized(touchLock) {
        val kind = when (action) {
            android.view.MotionEvent.ACTION_DOWN -> 'D'
            android.view.MotionEvent.ACTION_MOVE -> 'M'
            android.view.MotionEvent.ACTION_UP -> 'U'
            android.view.MotionEvent.ACTION_CANCEL -> 'C'
            else -> return@synchronized false
        }
        if (kind == 'D' && !ensureTouchServerLocked()) return@synchronized false
        if (kind == 'D') activeGestureMode = if (diagnosticModeArmed) 2 else 0
        coverEventCount.incrementAndGet()
        touchMappingInfo = "viewportOrientation=" + rotation + " viewport=" + physicalWidth + "x" + physicalHeight + " touchTarget=" + logicalWidth + "x" + logicalHeight
        lastCoverEvent = "kind=" + kind + " cover=(" + coverX + "," + coverY + ")/" + coverWidth + "x" + coverHeight + " mapped=(" + x + "," + y + ") display=0 mode=" + activeGestureMode
        if (touchWriter == null || touchProcess?.isAlive != true) {
            lastTouchResult = "实时触摸进程未就绪，事件 $kind 未发送"
            return@synchronized false
        }
        val queued = writeTouchLocked(kind, x, y, downTime, eventTime)
        if (kind == 'U' || kind == 'C') {
            if (activeGestureMode == 2) diagnosticModeArmed = false
            activeGestureMode = 0
        }
        queued
    }

    private fun writeTouchLocked(kind: Char, x: Float, y: Float, downTime: Long, eventTime: Long): Boolean {
        val writer = touchWriter
        if (writer == null || touchProcess?.isAlive != true) {
            lastTouchResult = "实时输入进程未运行，事件 $kind 未发送"
            return false
        }
        val line = "$kind 0 0:$x:$y $activeGestureMode $downTime $eventTime"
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
        replayGeneration++
        replayGestureActive = false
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
        // Clear ownership before invoking hidden SurfaceControl APIs so a failed
        // remove cannot leave this service believing an obsolete layer is active.
        val mirror = activeMirrorSurface
        activeMirrorSurface = null
        mirrorSourceWidth = 0
        mirrorSourceHeight = 0
        mirrorHostWidth = 0
        mirrorHostHeight = 0
        if (mirror != null) {
            val surfaceClass = SurfaceControl::class.java
            val transactionClass = Class.forName("android.view.SurfaceControl\$Transaction")
            val transaction = runCatching {
                transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            }.getOrNull()
            try {
                if (transaction != null) {
                    runCatching {
                        transactionClass.getMethod("remove", surfaceClass).invoke(transaction, mirror)
                        transactionClass.getMethod("apply").invoke(transaction)
                    }
                }
            } finally {
                runCatching { transactionClass.getMethod("close").invoke(transaction) }
                runCatching { surfaceClass.getMethod("release").invoke(mirror) }
            }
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
