package com.zflip5.mirror

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Build
import com.zflip5.mirror.displaystate.DeviceStateParser
import com.zflip5.mirror.displaystate.DisplayMode
import com.zflip5.mirror.displaystate.DisplayStatePlanResult
import com.zflip5.mirror.displaystate.DisplayStateTransitionPlanner
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-purpose launcher. Accessibility is checked first because it is the
 * supported single-finger input route; Shizuku is checked only after the user
 * has enabled the service in Android Settings.
 */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private val binding = AtomicBoolean(false)
    private val permissionRequesting = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var remote: IPrivilegedShell? = null
    private var dialogShowing = false
    private var accessibilitySettingsOpened = false
    private var accessibilityWaitAttempts = 0
    private val accessibilityWaiter = object : Runnable {
        override fun run() {
            if (isFinishing || !::status.isInitialized) return
            if (!isAccessibilityServiceEnabled()) {
                beginPermissionFlow()
                return
            }
            if (MirrorTouchAccessibilityService.isConnected()) {
                accessibilityWaitAttempts = 0
                beginPermissionFlow()
                return
            }
            accessibilityWaitAttempts++
            if (accessibilityWaitAttempts < 20) {
                mainHandler.postDelayed(this, 1500L)
            } else {
                showStatus("系统无障碍开关仍为开启，但 Android 尚未连接外屏触控服务。请稍后重试；若持续如此，再到系统无障碍设置中关闭并重新开启“Z Flip5 Mirror 外屏触控”。")
            }
        }
    }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(true)
            .tag("zflip5-mirror-shell-v1")
            .processNameSuffix("display_control")
            .version(USER_SERVICE_VERSION)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binding.set(false)
            if (!service.isBinderAlive || !service.pingBinder()) {
                remote = null
                showStatus("系统显示控制通道返回了无效连接，请重新打开应用。")
                return
            }
            val bridge = IPrivilegedShell.Stub.asInterface(service)
            val uid = runCatching { bridge.getUid() }.getOrElse {
                showStatus("无法验证 Shizuku 服务身份：${it.javaClass.simpleName}: ${it.message}")
                return
            }
            if (uid != 2000 && uid != 0) {
                showStatus("Shizuku 服务身份异常（UID=$uid），已停止操作。")
                return
            }
            remote = bridge
            showStatus("控制服务已连接。镜像尚未启动，请点击“启动镜像”。")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            binding.set(false)
            remote = null
            showStatus("显示镜像通道已断开。")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { beginPermissionFlow() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            remote = null
            binding.set(false)
            showStatus("Shizuku 服务已停止。请重新启动 Shizuku。")
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE) {
            permissionRequesting.set(false)
            if (grantResult == PackageManager.PERMISSION_GRANTED) bindShell()
            else showStatus("未获得 Shizuku 授权。允许授权后会自动继续。")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashRecorder()
        super.onCreate(savedInstanceState)
        buildMainScreen()

        val crashFile = File(filesDir, CRASH_FILE)
        val previousCrash = runCatching { crashFile.takeIf { it.exists() }?.readText() }.getOrNull()
        if (!previousCrash.isNullOrBlank() && previousCrash.contains("version=$APP_VERSION")) {
            showStatus("检测到本版本上次启动崩溃。已暂停自动启动，请把以下报告发给开发：\n\n$previousCrash")
            return
        } else {
            runCatching { crashFile.delete() }
        }

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        beginPermissionFlow()
    }

    private fun buildMainScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
            setBackgroundColor(Color.rgb(243, 246, 251))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = rounded(Color.rgb(16, 31, 55), dp(24))
        }
        header.addView(TextView(this).apply {
            text = "COVER DISPLAY CONTROL"
            textSize = 10f
            letterSpacing = 0.16f
            setTextColor(Color.rgb(105, 224, 211))
            typeface = Typeface.DEFAULT_BOLD
        })
        header.addView(TextView(this).apply {
            text = "Z Flip5 Mirror"
            textSize = 25f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        })
        header.addView(TextView(this).apply {
            text = "外屏镜像控制中心  ·  稳定基线 1.5.50"
            textSize = 12f
            setTextColor(Color.rgb(190, 205, 224))
        })
        page.addView(header, matchWrap())
        page.addView(space(18))

        val launch = TextView(this).apply {
            text = "▶   启动镜像"
            textSize = 19f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(9, 35, 49))
            background = rounded(Color.rgb(102, 226, 211), dp(18))
            setPadding(dp(16), dp(19), dp(16), dp(19))
            isClickable = true
            isFocusable = true
            setOnClickListener { startMirrorFromButton(this) }
        }
        page.addView(launch, matchWrap())
        page.addView(space(12))

        val screenCard = card()
        screenCard.addView(TextView(this).apply {
            text = "屏幕状态"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(25, 42, 64))
        })
        screenCard.addView(TextView(this).apply {
            text = "选择双屏、仅外屏或仅内屏"
            textSize = 12f
            setTextColor(Color.rgb(105, 119, 139))
            setPadding(0, dp(5), 0, 0)
        })
        screenCard.setOnClickListener { showScreenModeMenu() }
        page.addView(screenCard, matchWrap())
        page.addView(space(12))

        val diagnosticCard = card()
        val diagTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        diagTop.addView(TextView(this).apply {
            text = "设备诊断"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(25, 42, 64))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        diagTop.addView(TextView(this).apply {
            text = "查看 / 复制完整报告  ›"
            textSize = 11f
            setTextColor(Color.rgb(28, 139, 145))
        })
        diagnosticCard.addView(diagTop)
        status = TextView(this).apply {
            text = "正在检查无障碍、Shizuku 与触控通道……"
            textSize = 12f
            setTextColor(Color.rgb(91, 108, 129))
            setPadding(0, dp(10), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        diagnosticCard.addView(status)
        diagnosticCard.setOnClickListener { readAndCopyDiagnostics() }
        page.addView(diagnosticCard, matchWrap())

        page.addView(TextView(this).apply {
            text = "镜像核心保持 1.5.50 稳定实现 · 独立测试界面"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(143, 154, 171))
            setPadding(0, dp(18), 0, 0)
        }, matchWrap())
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(243, 246, 251))
            addView(page)
        })
    }

    private fun startMirrorFromButton(button: TextView) {
        val bridge = remote
        if (bridge == null || !runCatching { bridge.asBinder().isBinderAlive && bridge.asBinder().pingBinder() }.getOrDefault(false)) {
            showStatus("显示控制服务尚未连接。请先确认无障碍与 Shizuku 已就绪，稍后再试。")
            beginPermissionFlow()
            return
        }
        button.isEnabled = false
        button.text = "正在启动镜像……"
        Thread {
            val result = runCatching { bridge.startInnerMirror() }
                .getOrElse { "启动镜像失败：${it.javaClass.simpleName}: ${it.message}" }
            runOnUiThread {
                button.isEnabled = true
                button.text = "▶   启动镜像"
                showStatus(result)
            }
        }.start()
    }

    private fun showScreenModeMenu() {
        val choices = arrayOf("双屏", "仅外屏", "仅内屏")
        val modes = arrayOf(DisplayMode.DUAL, DisplayMode.OUTER_ONLY, DisplayMode.INNER_ONLY)
        AlertDialog.Builder(this)
            .setTitle("屏幕状态")
            .setItems(choices) { _, which -> inspectDisplayModePlan(choices[which], modes[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * Read-only preflight for the selected mode. It intentionally does not apply a plan.
     * Uses only commands already on the mirror UserService read-only allowlist.
     */
    private fun inspectDisplayModePlan(label: String, mode: DisplayMode) {
        val bridge = remote
        if (bridge == null || !runCatching {
                bridge.asBinder().isBinderAlive && bridge.asBinder().pingBinder()
            }.getOrDefault(false)) {
            showStatus("显示控制服务未连接，无法读取设备状态；没有执行切换。")
            return
        }

        showStatus("正在读取设备折叠状态与镜像占用情况……")
        Thread {
            val report = runCatching {
                val shizukuAvailable = Shizuku.pingBinder() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                val mirrorActive = bridge.isMirrorRuntimeActive()
                val currentOutput = bridge.execute("cmd device_state state")
                val supportedOutput = bridge.execute("cmd device_state print-states")
                val current = DeviceStateParser.parseCurrentState(currentOutput)
                val supported = DeviceStateParser.parseSupportedStates(supportedOutput)

                if (mirrorActive && mode == DisplayMode.DUAL) {
                    "$label：当前镜像服务已占用双屏状态。\n\n结果：已满足，不会重复发送系统命令。"
                } else {
                    when (val plan = DisplayStateTransitionPlanner.plan(
                        model = Build.MODEL,
                        mode = mode,
                        currentState = current,
                        supportedStates = supported,
                        mirrorReleased = !mirrorActive,
                        shizukuAvailable = shizukuAvailable
                    )) {
                        is DisplayStatePlanResult.Ready -> {
                            val p = plan.plan
                            "$label：已生成只读候选计划。\n\n" +
                                "当前状态：${current?.name ?: "无法识别"} (ID=${current?.identifier ?: "?"})\n" +
                                "目标状态：${p.targetStateName}\n" +
                                "目标 ID：${p.targetStateId ?: "不使用数字 ID"}\n" +
                                "动作：${p.action}\n\n" +
                                "说明：${p.reason}\n\n本测试版只检查，不会执行切换。"
                        }
                        is DisplayStatePlanResult.AlreadySatisfied ->
                            "$label：设备当前状态已经满足该模式。\n\n没有执行任何系统修改。"
                        is DisplayStatePlanResult.Rejected ->
                            "$label：安全检查未通过。\n\n${plan.reason}\n\n没有执行任何系统修改。"
                        is DisplayStatePlanResult.Unsupported ->
                            "$label：当前设备状态清单不足以支持该模式。\n\n${plan.reason}\n\n没有执行任何系统修改。"
                    }
                } + "\n\n检测机型：${Build.MODEL}\n当前状态原始输出：\n$currentOutput\n\n支持状态原始输出：\n$supportedOutput"
            }.getOrElse {
                "$label：读取设备状态失败。\n\n${it.javaClass.simpleName}: ${it.message}\n\n没有执行任何系统修改。"
            }
            runOnUiThread {
                showStatus(report.lineSequence().take(5).joinToString("\n"))
                AlertDialog.Builder(this)
                    .setTitle("$label · 状态检查")
                    .setMessage(report)
                    .setPositiveButton("知道了", null)
                    .setNeutralButton("复制报告") { _, _ ->
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("屏幕状态检查报告", report))
                        showStatus("屏幕状态检查报告已复制。")
                    }
                    .show()
            }
        }.start()
    }

    private fun readAndCopyDiagnostics() {
        val bridge = remote
        showStatus("正在采集完整诊断报告……")
        Thread {
            val mirrorReport = if (bridge != null) {
                runCatching { bridge.getTouchDiagnostics() }
                    .getOrElse { "读取镜像诊断失败：${it.javaClass.simpleName}: ${it.message}" }
            } else {
                "镜像诊断通道尚未连接。无障碍：${if (isAccessibilityServiceEnabled()) "已开启" else "未开启"}；Shizuku：${if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) "已连接" else "未连接"}。"
            }
            val deviceStateReport = DeviceStateInventory(this).buildReport()
            val report = mirrorReport + "\\n\\n" + deviceStateReport
            runOnUiThread {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("ZFlip5-Mirror 诊断报告", report))
                status.text = "完整报告已复制到剪贴板。\n\n${report.lineSequence().take(7).joinToString("\n")}\n\n点击卡片可再次查看并复制。"
                AlertDialog.Builder(this)
                    .setTitle("诊断报告已复制")
                    .setMessage(report)
                    .setPositiveButton("完成", null)
                    .setNeutralButton("再次复制") { _, _ ->
                        clipboard.setPrimaryClip(ClipData.newPlainText("ZFlip5-Mirror 诊断报告", report))
                    }
                    .show()
            }
        }.start()
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(17), dp(18), dp(17))
        background = rounded(Color.WHITE, dp(18))
        elevation = dp(2).toFloat()
        isClickable = true
        isFocusable = true
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun space(height: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(height)) }
    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)

    override fun onResume() {
        super.onResume()
        if (!::status.isInitialized || dialogShowing) return
        // Returning from Android's Accessibility page re-checks the real system state.
        beginPermissionFlow()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        mainHandler.removeCallbacksAndMessages(null)
        if (isFinishing && (binding.get() || remote != null)) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            binding.set(false)
        }
        super.onDestroy()
    }

    private fun accessibilityComponent(): ComponentName =
        ComponentName(this, MirrorTouchAccessibilityService::class.java)

    private fun isAccessibilityServiceInstalled(): Boolean {
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val expected = accessibilityComponent()
        return runCatching {
            manager.installedAccessibilityServiceList.any { info ->
                val service = info.resolveInfo.serviceInfo
                ComponentName(service.packageName, service.name) == expected
            }
        }.getOrDefault(false)
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val expected = accessibilityComponent()
        return runCatching {
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { info ->
                    val service = info.resolveInfo.serviceInfo
                    ComponentName(service.packageName, service.name) == expected
                }
        }.getOrDefault(false)
    }

    private fun promptAccessibilitySettings(installed: Boolean) {
        if (dialogShowing || isFinishing) return
        dialogShowing = true
        val message = if (installed) {
            "系统已经识别到“Z Flip5 Mirror 外屏触控”，但它还没有启用。请在无障碍已安装的应用中找到该服务并打开开关。返回本应用后会自动检查并继续。"
        } else {
            "系统当前没有列出本应用的外屏触控服务。新版已补齐服务注册信息。请打开无障碍设置检查“已安装的应用”列表；如果仍然找不到“Z Flip5 Mirror 外屏触控”，请返回本应用并把当前页面显示的诊断信息发给我，不要反复尝试触摸。"
        }
        AlertDialog.Builder(this)
            .setTitle(if (installed) "需要开启外屏触控服务" else "系统尚未识别无障碍服务")
            .setMessage(message)
            .setPositiveButton("前往无障碍设置") { _, _ ->
                dialogShowing = false
                accessibilitySettingsOpened = true
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .onFailure { showStatus("无法打开无障碍设置：${it.message}") }
            }
            .setNegativeButton("稍后") { _, _ -> dialogShowing = false }
            .setOnCancelListener { dialogShowing = false }
            .show()
    }

    private fun beginPermissionFlow() {
        if (isFinishing || !::status.isInitialized || dialogShowing) return

        val installed = isAccessibilityServiceInstalled()
        val enabled = installed && isAccessibilityServiceEnabled()
        if (!enabled) {
            val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            val installedCount = runCatching { manager.installedAccessibilityServiceList.size }.getOrDefault(-1)
            val enabledCount = runCatching {
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).size
            }.getOrDefault(-1)
            val component = accessibilityComponent().flattenToShortString()
            showStatus(
                "外屏触控服务尚未就绪。\n" +
                    "服务注册：${if (installed) "系统已识别" else "系统未识别"}\n" +
                    "服务开关：${if (enabled) "已开启" else "未开启"}\n" +
                    "系统已安装无障碍服务数：$installedCount\n" +
                    "当前已启用服务数：$enabledCount\n" +
                    "服务组件：$component\n\n" +
                    "请先完成无障碍服务设置，镜像和触控不会在此之前启动。"
            )
            promptAccessibilitySettings(installed)
            return
        }

        if (!MirrorTouchAccessibilityService.isConnected()) {
            showStatus("无障碍开关已开启，正在等待 Android 实际连接外屏触控服务……")
            if (accessibilityWaitAttempts == 0) {
                accessibilityWaitAttempts = 0
                mainHandler.removeCallbacks(accessibilityWaiter)
                mainHandler.postDelayed(accessibilityWaiter, 500L)
            }
            return
        }
        mainHandler.removeCallbacks(accessibilityWaiter)
        accessibilityWaitAttempts = 0
        accessibilitySettingsOpened = false
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            showStatus("外屏触控已授权。还需要启动 Shizuku 提供内屏显示控制，请启动 Shizuku 后返回本应用。")
            if (!dialogShowing) {
                dialogShowing = true
                AlertDialog.Builder(this)
                    .setTitle("需要启动 Shizuku")
                    .setMessage("外屏触控服务已开启。首次使用还需要 Shizuku ADB Shell 授权；启动 Shizuku 后返回本应用即可自动继续。")
                    .setPositiveButton("打开 Shizuku") { _, _ ->
                        dialogShowing = false
                        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                        if (launch != null) startActivity(launch)
                        else showStatus("未找到 Shizuku，请先安装并启动它。")
                    }
                    .setNegativeButton("稍后") { _, _ -> dialogShowing = false }
                    .setOnCancelListener { dialogShowing = false }
                    .show()
            }
            return
        }

        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            if (permissionRequesting.compareAndSet(false, true)) {
                showStatus("外屏触控已开启，正在请求 Shizuku 授权……")
                runCatching { Shizuku.requestPermission(REQUEST_CODE) }
                    .onFailure {
                        permissionRequesting.set(false)
                        showStatus("请求 Shizuku 授权失败：${it.message}")
                    }
            }
        } else {
            bindShell()
        }
    }

    private fun bindShell() {
        if (remote != null || !binding.compareAndSet(false, true)) return
        showStatus("权限已具备，正在连接显示镜像服务……")
        try {
            Shizuku.bindUserService(userServiceArgs, connection)
        } catch (t: Throwable) {
            binding.set(false)
            showStatus("连接显示镜像服务失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = StringWriter()
                error.printStackTrace(PrintWriter(trace))
                val report = buildString {
                    appendLine("ZFlip5-Mirror crash report")
                    appendLine("version=$APP_VERSION")
                    appendLine("thread=${thread.name}")
                    appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
                    appendLine("exception=${error.javaClass.name}: ${error.message}")
                    append(trace.toString())
                }
                File(filesDir, CRASH_FILE).writeText(report)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun showStatus(message: String) {
        runOnUiThread {
            if (::status.isInitialized) {
                val accessibility = if (isAccessibilityServiceEnabled()) "已开启" else "未开启"
                val shizuku = if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) "已连接" else "未连接"
                val shell = if (remote != null) "已连接" else "未连接"
                status.text = "无障碍：$accessibility   ·   Shizuku：$shizuku\n显示控制：$shell\n$message"
            }
        }
    }

    companion object {
        private const val REQUEST_CODE = 4205
        private const val USER_SERVICE_VERSION = 32
        private const val APP_VERSION = "1.5.50-ui-polish-test"
        private const val CRASH_FILE = "last_crash.txt"
    }
}
