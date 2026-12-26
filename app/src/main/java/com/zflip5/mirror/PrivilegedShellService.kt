package com.zflip5.mirror

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Process
import android.os.Binder
import android.util.Log
import android.view.SurfaceControl
import android.util.DisplayMetrics
import kotlin.math.hypot
import kotlin.math.roundToInt
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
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
    @Volatile private var mirrorViewportOrientation = -1
    @Volatile private var mirrorScale = 0f
    @Volatile private var mirrorPositionX = 0f
    @Volatile private var mirrorPositionY = 0f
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
    private var pendingMoveLine: String? = null
    private var moveDrainScheduled = false
    // One UI 8.5+ uses a lossless ordered MOVE stream; One UI 7.0 keeps legacy coalescing.
    @Volatile private var losslessTouchStream = false
    @Volatile private var selectedTouchPolicy = "UNINITIALIZED"
    @Volatile private var lastTouchResult = "尚未转发触摸"
    private val coverEventCount = AtomicLong()
    private val serverAckCount = AtomicLong()
    private val serverRejectCount = AtomicLong()
    private val moveCoalescedCount = AtomicLong()
    private val touchEventSequence = AtomicLong()
    @Volatile private var serverInfo = "输入进程信息尚未返回"
    @Volatile private var lastCoverEvent = "尚无外屏触摸事件"
    @Volatile private var lastServerAck = "尚无输入 ACK"
    @Volatile private var firstServerAck = "尚无首个输入 ACK"
    @Volatile private var touchMappingInfo = "尚无坐标映射信息"
    @Volatile private var mirrorTransformInfo = "尚无镜像变换信息"
    @Volatile private var diagnosticModeArmed = true
    @Volatile private var activeGestureMode = 0
    @Volatile private var deviceStateOverridden = false
    @Volatile private var displayTransitionReleaseInProgress = false
    @Volatile private var coverActivityCloseLatch: CountDownLatch? = null

    constructor() : super()
    constructor(context: Context) : super() { appContext = context.applicationContext }

    override fun getUid(): Int = Process.myUid()

    override fun acknowledgeCoverMirrorActivityClosed() {
        val expectedUid = appContext?.applicationInfo?.uid ?: return
        val callingUid = Binder.getCallingUid()
        if (callingUid != expectedUid) {
            Log.w("PrivilegedShellService", "Rejected cover Activity close acknowledgement from uid=$callingUid")
            return
        }
        coverActivityCloseLatch?.countDown()
    }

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

    /** [sourceWidth, sourceHeight, hostWidth, hostHeight, scale, left, top, viewportRotation]. */
    override fun getMirrorTransform(): FloatArray = synchronized(mirrorLock) {
        floatArrayOf(
            mirrorSourceWidth.toFloat(), mirrorSourceHeight.toFloat(),
            mirrorHostWidth.toFloat(), mirrorHostHeight.toFloat(),
            mirrorScale, mirrorPositionX, mirrorPositionY,
            mirrorViewportOrientation.toFloat()
        )
    }

    /** Detect Samsung software and both physical/logical display geometry at runtime. */
    override fun getRuntimeProfile(): String {
        val context = appContext
        val display = context?.getSystemService(DisplayManager::class.java)?.getDisplay(SOURCE_DISPLAY_ID)
        val metrics = DisplayMetrics()
        if (display != null) runCatching { display.getRealMetrics(metrics) }
        val viewport = getInputViewportGeometry()
        fun property(name: String): String =
            runCommand("/system/bin/getprop", name).substringAfter('\n', "").trim()
        return MirrorRuntimeProfile.create(
            model = property("ro.product.model").ifBlank { android.os.Build.MODEL },
            androidRelease = android.os.Build.VERSION.RELEASE.orEmpty(),
            sdkInt = android.os.Build.VERSION.SDK_INT,
            oneUiRaw = property("ro.build.version.oneui"),
            buildId = property("ro.build.id").ifBlank { android.os.Build.ID },
            panelWidth = display?.mode?.physicalWidth ?: 0,
            panelHeight = display?.mode?.physicalHeight ?: 0,
            logicalWidth = viewport.getOrNull(1) ?: metrics.widthPixels,
            logicalHeight = viewport.getOrNull(2) ?: metrics.heightPixels,
            inputRotation = viewport.getOrNull(0) ?: -1
        ).diagnosticSummary()
    }

    override fun getTouchDiagnostics(): String {
        val inputDump = runDiagnosticCommand("/system/bin/dumpsys", "input")
        val windowDump = runDiagnosticCommand("/system/bin/dumpsys", "window", "displays")
        val displayDump = runDiagnosticCommand("/system/bin/dumpsys", "display")
        val surfaceFlingerDump = runDiagnosticCommand("/system/bin/dumpsys", "SurfaceFlinger", "--display-id")
        val currentDeviceState = runDiagnosticCommand("/system/bin/cmd", "device_state", "state")
        val supportedDeviceStates = runDiagnosticCommand("/system/bin/cmd", "device_state", "print-states")
        val displayCommandHelp = runDiagnosticCommand("/system/bin/cmd", "display", "help")
        val shellDeviceStatePermission = runDiagnosticCommand(
            "/system/bin/cmd", "package", "check-permission",
            "android.permission.CONTROL_DEVICE_STATE", "com.android.shell", "0"
        )
        fun relevant(source: DiagnosticCommandResult, patterns: List<String>, limit: Int = 10): String {
            val found = source.stdout.lineSequence()
                .filter { line -> patterns.any { line.contains(it, ignoreCase = true) } }
                .take(limit).joinToString("\n").take(1800)
            return found.ifBlank { "未检索到相关字段" }
        }
        fun appendCommandResult(section: String, result: DiagnosticCommandResult, maxOutput: Int = 3000): String =
            buildString {
                appendLine("--- $section ---")
                appendLine("exit=" + result.exitCode)
                appendLine(result.stdout.take(maxOutput).ifBlank { "(stdout empty)" })
                if (result.stderr.isNotBlank()) appendLine("stderr=" + result.stderr.take(1600))
            }
        return buildString {
            appendLine("ZFlip5-Mirror 触摸诊断")
            val process = touchProcess
            val processAlive = process?.isAlive == true
            appendLine("Shizuku PID=" + Process.myPid() + " UID=" + Process.myUid() +
                " touchProcessAlive=" + processAlive +
                " touchProcessInfo=" + serverInfo)
            appendLine("输入服务：" + serverInfo)
            appendLine("触控策略：selected=" + selectedTouchPolicy + " active=" + (if (losslessTouchStream) "ONE_UI_8_5_LOSSLESS" else "LEGACY_COALESCED") + " processAlive=" + processAlive)
            appendLine("外屏事件：" + coverEventCount.get() + " MOVE合并丢弃：" + moveCoalescedCount.get() +
                " 输入ACK成功：" + serverAckCount.get() + " 输入ACK失败：" + serverRejectCount.get())
            appendLine("首个手势同步验证待触发：" + diagnosticModeArmed + "（WAIT_FOR_FINISH=2）")
            appendLine("运行环境：" + getRuntimeProfile())
            appendLine("镜像变换参数：" + mirrorTransformInfo)
            appendLine("坐标映射参数：" + touchMappingInfo)
            appendLine("首个系统 ACK：" + firstServerAck)
            appendLine("最近外屏事件：" + lastCoverEvent)
            appendLine("最近系统ACK：" + lastServerAck)
            appendLine("最近通道状态：" + lastTouchResult)
            append(appendCommandResult("dumpsys input", inputDump, 1800))
            appendLine("--- input focus summary ---")
            appendLine(relevant(inputDump, listOf("Focused", "focus", "displayId=0", "Injection", "Dispatching"), 12))
            appendLine("--- window display focus summary ---")
            appendLine(relevant(windowDump, listOf("Display #0", "mCurrentFocus", "mFocusedApp", "mInputMethodTarget"), 12))
            append(appendCommandResult("display manager (dumpsys display)", displayDump, 5000))
            appendLine("--- display manager relevant fields ---")
            appendLine(relevant(displayDump, listOf("DisplayDeviceInfo", "mDisplayId=", "Display ", "state=ON", "state=OFF", "mState="), 24))
            append(appendCommandResult("window manager displays", windowDump, 5000))
            appendLine("--- window manager relevant fields ---")
            appendLine(relevant(windowDump, listOf("Display #", "mCurrentFocus", "mFocusedApp", "mDisplayId", "state="), 24))
            append(appendCommandResult("SurfaceFlinger display ids", surfaceFlingerDump, 5000))
            append(appendCommandResult("current device state", currentDeviceState, 3000))
            append(appendCommandResult("supported device states", supportedDeviceStates, 6000))
            append(appendCommandResult("display command help (read-only)", displayCommandHelp, 3000))
            appendLine("--- shell CONTROL_DEVICE_STATE permission ---")
            appendLine("uid=" + Process.myUid() + " package=com.android.shell")
            append(appendCommandResult("shell permission query", shellDeviceStatePermission, 1000))
        }
    }

    override fun startInnerMirror(): String = synchronized(mirrorLock) {
        displayTransitionReleaseInProgress = false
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


    /**
     * True while any mirror-owned resource or device-state override is still held.
     * This deliberately treats partial startup as active so callers fail closed.
     */
    override fun isMirrorRuntimeActive(): Boolean = synchronized(mirrorLock) {
        deviceStateOverridden ||
            activeMirrorSurface != null ||
            synchronized(touchLock) { touchProcess?.isAlive == true || touchWriter != null }
    }

    /**
     * Atomic lifecycle release for the display-state coordinator.
     * Stop touch forwarding and detach the SurfaceControl mirror before resetting
     * only the override owned by this mirror service.
     */
    override fun releaseMirrorForDisplayTransition(): String {
        // Phase 1: stop new Surface attachments and release touch/Surface resources.
        // Keep the dual device state temporarily so the cover Activity remains addressable
        // on display 1 while its ACTION_CLOSE lifecycle callback is delivered.
        val prepared = synchronized(mirrorLock) {
            if (displayTransitionReleaseInProgress) {
                return "release=failed; transition already in progress"
            }
            displayTransitionReleaseInProgress = true
            val stopConfirmed = stopSurfaceMirrorLocked()
            val resourcesStopped = stopConfirmed && activeMirrorSurface == null &&
                synchronized(touchLock) { touchProcess?.isAlive != true && touchWriter == null }
            if (resourcesStopped) "release=prepared"
            else "release=failed; unable to stop touch or Surface resources"
        }
        if (prepared != "release=prepared") return prepared

        // Do not hold mirrorLock here: CoverMirrorActivity.onNewIntent/onDestroy call
        // detachCoverSurface()/restoreDeviceState() back into this Binder service.
        val closeAck = CountDownLatch(1)
        coverActivityCloseLatch = closeAck
        val closeActivity = runCommand(
            "/system/bin/am", "start", "--display", COVER_DISPLAY_ID,
            "-n", COVER_COMPONENT, "-a", ACTION_CLOSE
        )
        if (!closeActivity.startsWith("exit=0")) {
            coverActivityCloseLatch = null
            return "release=failed; resourcesStopped=true; coverActivityClose=${summarize(closeActivity)}"
        }
        val activityClosed = try {
            closeAck.await(2500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            coverActivityCloseLatch = null
        }
        if (!activityClosed) {
            return "release=failed; resourcesStopped=true; coverActivityClose=ack-timeout"
        }

        // Phase 2: after the Activity has been asked to close, reset only the override
        // owned by this mirror service. Its onDestroy may already have done this; reset
        // is therefore conditional and idempotent.
        val released = synchronized(mirrorLock) {
            val resourcesStopped = stopSurfaceMirrorLocked()
            val stateResult = if (!resourcesStopped) {
                "exit=125; mirror resources are not fully released"
            } else if (deviceStateOverridden) {
                runCommand("/system/bin/cmd", "device_state", "state", "reset")
            } else {
                "exit=0 (already restored by cover Activity)"
            }
            if (stateResult.startsWith("exit=0")) {
                deviceStateOverridden = false
            }

            val stillActive = deviceStateOverridden ||
                activeMirrorSurface != null ||
                synchronized(touchLock) { touchProcess?.isAlive == true || touchWriter != null }

            if (!stateResult.startsWith("exit=0") || stillActive) {
                "release=failed; state=${summarize(stateResult)}; stillActive=$stillActive"
            } else {
                "release=success; coverActivity=closed; touch=stopped; surface=detached; state=${summarize(stateResult)}"
            }
        }
        return released
    }

    override fun restoreDeviceState(): String = synchronized(mirrorLock) {
        if (!deviceStateOverridden) return@synchronized "无需恢复设备折叠状态。"
        val result = runCommand("/system/bin/cmd", "device_state", "state", "reset")
        if (result.startsWith("exit=0")) deviceStateOverridden = false
        "设备折叠状态恢复：${summarize(result)}"
    }

    override fun attachCoverSurface(hostSurface: SurfaceControl, hostWidth: Int, hostHeight: Int): String =
        synchronized(mirrorLock) {
            if (displayTransitionReleaseInProgress) {
                return@synchronized "屏幕状态切换正在释放镜像资源，暂不接受新的外屏镜像 Surface。"
            }
            if (!hostSurface.isValid) return@synchronized "错误：外屏承载窗口 Surface 无效。"
            if (hostWidth <= 0 || hostHeight <= 0) return@synchronized "错误：外屏窗口尺寸无效（${hostWidth}×${hostHeight}）。"
            val context = appContext ?: return@synchronized "错误：Shizuku 服务没有取得 Android Context。"
            val displayManager = context.getSystemService(DisplayManager::class.java)
                ?: return@synchronized "错误：系统 DisplayManager 不可用。"
            val sourceDisplay = displayManager.getDisplay(SOURCE_DISPLAY_ID)
                ?: return@synchronized "错误：找不到内屏逻辑显示器 Display 0。"
            // Replacing the mirror Surface must not tear down the independent input process.
            if (!removeMirrorSurfaceLocked()) {
                return@synchronized "错误：旧镜像 Surface 未能确认解除，拒绝创建新镜像层。"
            }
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
                // mirrorDisplay exposes the active logical layer-stack viewport here.
                // Use the same transform value object as the Activity's inverse touch mapping.
                val transform = DisplayContentTransform.fitCenter(
                    hostWidth, hostHeight, logicalWidth, logicalHeight
                )
                mirrorSourceWidth = logicalWidth
                mirrorSourceHeight = logicalHeight
                mirrorHostWidth = hostWidth
                mirrorHostHeight = hostHeight
                mirrorViewportOrientation = viewportOrientation
                mirrorScale = transform.scale
                mirrorPositionX = transform.left
                mirrorPositionY = transform.top
                mirrorTransformInfo = "panelMode=${bufferWidth}x${bufferHeight} viewport=${logicalWidth}x${logicalHeight} orientation=${viewportOrientation} host=${hostWidth}x${hostHeight} image=${"%.1f".format(java.util.Locale.US, transform.contentWidth)}x${"%.1f".format(java.util.Locale.US, transform.contentHeight)} scale=${transform.scale} position=(${transform.left},${transform.top})"
                transactionClass.getMethod(
                    "setMatrix", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                ).invoke(transaction, mirrorSurface, transform.scale, 0f, 0f, transform.scale)
                transactionClass.getMethod(
                    "setPosition", surfaceClass,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
                ).invoke(transaction, mirrorSurface, transform.left, transform.top)
                transactionClass.getMethod("show", surfaceClass).invoke(transaction, mirrorSurface)
                transactionClass.getMethod("apply").invoke(transaction)
                val inputReady = synchronized(touchLock) { ensureTouchServerLocked() }
                if (!inputReady) {
                    val surfaceRemoved = removeMirrorSurfaceLocked()
                    return@synchronized "镜像层已创建，但触摸输入进程启动失败；Surface解除确认=$surfaceRemoved：" + lastTouchResult
                }
                "内屏画面镜像已附加。\\n面板模式：${bufferWidth}×${bufferHeight}\\n逻辑视口：${logicalWidth}×${logicalHeight}（输入方向=${viewportOrientation}）\\n外屏承载区：${hostWidth}×${hostHeight}\\n画面区域：${"%.1f".format(java.util.Locale.US, transform.contentWidth)}×${"%.1f".format(java.util.Locale.US, transform.contentHeight)}\\nScale=${transform.scale} Position=(${"%.1f".format(java.util.Locale.US, transform.left)},${"%.1f".format(java.util.Locale.US, transform.top)})"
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
                mirrorScale = scale
                mirrorPositionX = positionX
                mirrorPositionY = positionY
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
        if (!stopTouchServerLocked()) {
            lastTouchResult = "旧触控进程停止未确认，拒绝启动第二个输入进程"
            return false
        }
        val apk = appContext?.applicationInfo?.sourceDir ?: run {
            lastTouchResult = "无法取得 APK 路径"
            return false
        }
        return try {
            val quotedApk = "'" + apk.replace("'", "'\\''") + "'"
            val profile = getRuntimeProfile()
            losslessTouchStream = profile.contains("profile=ONE_UI_8_5_PLUS")
            selectedTouchPolicy = if (losslessTouchStream) "ONE_UI_8_5_LOSSLESS" else "LEGACY_COALESCED"
            val policyArg = if (losslessTouchStream) "strict" else "legacy"
            val command = "CLASSPATH=$quotedApk exec /system/bin/app_process / com.zflip5.mirror.TouchServer 0 $policyArg"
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
            serverInfo = "输入进程已启动，等待 INFO"
            firstServerAck = "当前输入进程尚无首个 ACK"
            lastServerAck = "当前输入进程尚无 ACK"
            serverAckCount.set(0)
            serverRejectCount.set(0)
            moveCoalescedCount.set(0)
            val readerGeneration = touchGeneration
            Thread {
                try {
                    reader.useLines { lines ->
                        lines.forEach { line ->
                            synchronized(touchLock) {
                                // Ignore output from a process that belongs to an older server generation.
                                if (readerGeneration != touchGeneration) return@synchronized
                                val fields = line.split('|', limit = 3)
                                if (fields.size == 3 && fields[0] == "ACK") {
                                    if (fields[1] == "1") serverAckCount.incrementAndGet() else serverRejectCount.incrementAndGet()
                                    lastServerAck = line
                                    if (firstServerAck == "当前输入进程尚无首个 ACK") firstServerAck = line
                                    lastTouchResult = if (fields[1] == "1")
                                        "输入注入 ACK 成功（仅表示系统注入通道接受/完成，不代表目标应用已执行点击）：" + fields[2]
                                    else "输入注入 ACK 失败：" + fields[2]
                                } else if (line.startsWith("INFO|")) {
                                    serverInfo = line.removePrefix("INFO|")
                                } else {
                                    Log.d("ZFlip5MirrorInput", line)
                                    if (line.startsWith("ERR|")) lastServerAck = line
                                }
                            }
                        }
                    }
                } catch (_: Throwable) { }
            }.apply { isDaemon = true; name = "mirror-touch-output"; start() }
            lastTouchResult = if (losslessTouchStream)
                "One UI 8.5+ 无损有序触控通道已就绪（保留全部 MOVE；Display 0）"
            else "实时 MotionEvent 注入进程已就绪；事件将异步送入 Display 0（旧版 MOVE 合并策略）"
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
        val sequence = touchEventSequence.incrementAndGet()
        touchMappingInfo = "viewportOrientation=" + rotation + " viewport=" + physicalWidth + "x" + physicalHeight + " touchTarget=" + logicalWidth + "x" + logicalHeight
        lastCoverEvent = "seq=" + sequence + " kind=" + kind + " cover=(" + coverX + "," + coverY + ")/" + coverWidth + "x" + coverHeight + " mapped=(" + x + "," + y + ") display=0 mode=" + activeGestureMode
        if (touchWriter == null || touchProcess?.isAlive != true) {
            lastTouchResult = "实时触摸进程未就绪，事件 $kind 未发送"
            return@synchronized false
        }
        val queued = writeTouchLocked(kind, x, y, downTime, eventTime, sequence)
        if (kind == 'U' || kind == 'C') {
            if (activeGestureMode == 2) diagnosticModeArmed = false
            activeGestureMode = 0
        }
        queued
    }

    private fun writeTouchLocked(kind: Char, x: Float, y: Float, downTime: Long, eventTime: Long, sequence: Long): Boolean {
        val writer = touchWriter
        if (writer == null || touchProcess?.isAlive != true) {
            lastTouchResult = "实时输入进程未运行，事件 $kind 未发送"
            return false
        }
        val line = "$kind 0 0:$x:$y $activeGestureMode $downTime $eventTime $sequence"
        val generation = touchGeneration
        return try {
            if (kind == 'M' && !losslessTouchStream) {
                // One UI 7.0 retains the previously shipped MOVE coalescing behavior.
                // One UI 8.5+ queues every MOVE below to preserve gesture timing/velocity.
                // If the writer falls behind the display refresh rate, keep the newest
                // pending coordinate instead of building an unbounded MOVE backlog.
                if (pendingMoveLine != null) moveCoalescedCount.incrementAndGet()
                pendingMoveLine = line
                if (!moveDrainScheduled) {
                    moveDrainScheduled = true
                    touchWriteExecutor.execute {
                        synchronized(touchLock) {
                            // A drain queued by an old service generation must never
                            // consume MOVE data belonging to a newly started gesture.
                            if (generation != touchGeneration) return@synchronized
                            val latest = pendingMoveLine
                            pendingMoveLine = null
                            moveDrainScheduled = false
                            if (latest != null) writeTouchLineLocked(latest, generation, 'M')
                        }
                    }
                }
                lastTouchResult = "MOVE 已进入合并队列；保留最新坐标，手势边界事件保持原序"
                true
            } else {
                // The single-thread executor guarantees any scheduled MOVE drain runs
                // before UP/CANCEL, so the final position is never reordered past release.
                touchWriteExecutor.execute {
                    synchronized(touchLock) {
                        writeTouchLineLocked(line, generation, kind)
                    }
                }
                lastTouchResult = "事件 $kind 已加入有序触控队列（Display 0）"
                true
            }
        } catch (t: Throwable) {
            lastTouchResult = "触控队列不可用：${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    private fun writeTouchLineLocked(line: String, generation: Long, kind: Char) {
        if (generation != touchGeneration) return
        val activeWriter = touchWriter ?: return
        if (touchProcess?.isAlive != true) return
        try {
            activeWriter.write(line)
            activeWriter.newLine()
            activeWriter.flush()
            lastTouchResult = "事件 $kind 已写入实时输入进程（Display 0）；等待带序号的系统 ACK"
        } catch (t: Throwable) {
            lastTouchResult = "异步发送事件 $kind 失败：${t.javaClass.simpleName}: ${t.message}"
            stopTouchServerLocked()
        }
    }

    private fun stopTouchServerLocked(): Boolean {
        touchGeneration++
        replayGeneration++
        pendingMoveLine = null
        moveDrainScheduled = false
        losslessTouchStream = false
        replayGestureActive = false
        runCatching { touchWriter?.close() }
        touchWriter = null

        val process = touchProcess
        if (process != null) {
            runCatching { process.destroy() }
            val stopped = try {
                process.waitFor(800, TimeUnit.MILLISECONDS) ||
                    run {
                        process.destroyForcibly()
                        process.waitFor(1200, TimeUnit.MILLISECONDS)
                    }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (stopped || !process.isAlive) touchProcess = null
        }

        val stopped = touchProcess?.isAlive != true && touchWriter == null
        serverInfo = if (stopped) "输入进程已停止" else "输入进程停止未确认，仍保留进程引用"
        coverPointerActive = false
        return stopped
    }

    override fun detachCoverSurface(): String = synchronized(mirrorLock) {
        if (stopSurfaceMirrorLocked()) "外屏镜像已解除（触控进程已退出，Surface解除已确认）。"
        else "外屏镜像解除未完成：触控进程或Surface资源仍未能确认释放。"
    }

    private fun stopSurfaceMirrorLocked(): Boolean {
        val touchStopped = synchronized(touchLock) { stopTouchServerLocked() }
        val surfaceStopped = removeMirrorSurfaceLocked()
        return touchStopped && surfaceStopped
    }

    /** Remove only the SurfaceControl layer; retain ownership if removal cannot be confirmed. */
    private fun removeMirrorSurfaceLocked(): Boolean {
        val mirror = activeMirrorSurface ?: return true
        val surfaceClass = SurfaceControl::class.java
        val transactionClass = Class.forName("android.view.SurfaceControl\$Transaction")
        var transaction: Any? = null
        val removed = try {
            transaction = transactionClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            transactionClass.getMethod("remove", surfaceClass).invoke(transaction, mirror)
            transactionClass.getMethod("apply").invoke(transaction)
            true
        } catch (t: Throwable) {
            Log.e("PrivilegedShellService", "Unable to remove mirror SurfaceControl layer", t)
            false
        } finally {
            runCatching { transaction?.let { transactionClass.getMethod("close").invoke(it) } }
        }

        if (removed) {
            activeMirrorSurface = null
            mirrorSourceWidth = 0
            mirrorSourceHeight = 0
            mirrorHostWidth = 0
            mirrorHostHeight = 0
            mirrorViewportOrientation = -1
            mirrorScale = 0f
            mirrorPositionX = 0f
            mirrorPositionY = 0f
            runCatching { surfaceClass.getMethod("release").invoke(mirror) }
        }
        return removed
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

    private data class DiagnosticCommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    private fun runDiagnosticCommand(vararg args: String): DiagnosticCommandResult {
        return try {
            val process = ProcessBuilder(*args).redirectErrorStream(false).start()
            val stdout = StringBuilder()
            val stderr = StringBuilder()
            fun drain(stream: java.io.InputStream, target: StringBuilder, maxChars: Int) {
                stream.bufferedReader().use { reader ->
                    val buffer = CharArray(2048)
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        synchronized(target) {
                            if (target.length < maxChars) {
                                target.append(buffer, 0, minOf(count, maxChars - target.length))
                            }
                        }
                    }
                }
            }
            val outThread = Thread { runCatching { drain(process.inputStream, stdout, 12000) } }
                .apply { isDaemon = true; start() }
            val errThread = Thread { runCatching { drain(process.errorStream, stderr, 4000) } }
                .apply { isDaemon = true; start() }
            if (!process.waitFor(6, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                outThread.join(400)
                errThread.join(400)
                return DiagnosticCommandResult(124, stdout.toString(), stderr.toString().ifBlank { "timeout" })
            }
            outThread.join(500)
            errThread.join(500)
            DiagnosticCommandResult(process.exitValue(), stdout.toString().trim(), stderr.toString().trim())
        } catch (t: Throwable) {
            DiagnosticCommandResult(125, "", t.javaClass.simpleName + ": " + t.message)
        }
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
        private const val ACTION_CLOSE = "com.zflip5.mirror.action.CLOSE_COVER_MIRROR"
        private const val COVER_COMPONENT = "com.zflip5.mirror/.CoverMirrorActivity"
    }
}
