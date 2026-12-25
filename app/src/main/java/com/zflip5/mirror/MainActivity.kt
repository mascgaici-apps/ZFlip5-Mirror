package com.zflip5.mirror

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Bundle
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
    private var widgetSettingsOnly = false
    // Mirror starts only after an explicit user action (launcher button or widget button).
    private var mirrorStartRequested = false
    private var mirrorStartInProgress = false
    private var accessibilityWaitAttempts = 0
    private val accessibilityMonitor = object : Runnable {
        override fun run() {
            if (isFinishing || !::status.isInitialized || !mirrorStartRequested) return
            if (isAccessibilityServiceEnabled() && !MirrorTouchAccessibilityService.isConnected()) {
                beginPermissionFlow()
            }
            mainHandler.postDelayed(this, 5000L)
        }
    }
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
            if (!mirrorStartRequested) return
            startMirror(bridge)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            binding.set(false)
            remote = null
            showStatus("显示镜像通道已断开。")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { if (mirrorStartRequested) beginPermissionFlow() }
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
        widgetSettingsOnly = intent?.action == MirrorControlWidgetProvider.ACTION_WIDGET_SETTINGS
        mirrorStartRequested = intent?.action == MirrorControlWidgetProvider.ACTION_WIDGET_START
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(true)
        }
        window.statusBarColor = android.graphics.Color.rgb(18, 21, 28)
        window.navigationBarColor = android.graphics.Color.rgb(18, 21, 28)

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(dp(22), dp(24), dp(22), dp(24))
            setBackgroundColor(android.graphics.Color.rgb(18, 21, 28))
        }
        val heading = TextView(this).apply {
            text = "Z Flip5 Mirror"
            textSize = 25f
            setTextColor(android.graphics.Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(this).apply {
            text = "外屏触控 · 屏幕模式 · 镜像控制"
            textSize = 13f
            setTextColor(android.graphics.Color.rgb(160, 174, 196))
            setPadding(0, dp(5), 0, dp(18))
        }
        status = TextView(this).apply {
            textSize = 14f
            setTextColor(android.graphics.Color.rgb(225, 231, 241))
            setTextIsSelectable(true)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            text = "正在检查外屏触控权限……"
            background = roundedBackground(0xFF252B36.toInt(), dp(16))
            minHeight = dp(112)
        }
        val diagnosticsButton = Button(this).apply {
            text = "⌕   读取触摸诊断报告"
            textSize = 14f
            isAllCaps = false
            setTextColor(android.graphics.Color.WHITE)
            background = roundedBackground(0xFF303846.toInt(), dp(14))
            setOnClickListener {
                val bridge = remote
                if (bridge == null) {
                    showStatus("触摸诊断暂不可用：Shizuku 显示控制服务未连接。")
                } else {
                    text = "正在读取……"
                    Thread {
                        val report = runCatching { bridge.getTouchDiagnostics() }
                            .getOrElse { "读取诊断失败：" + it.javaClass.simpleName + ": " + it.message }
                        runOnUiThread {
                            status.text = report
                            text = "⌕   读取触摸诊断报告"
                        }
                    }.start()
                }
            }
        }
        val startMirrorButton = Button(this).apply {
            text = "▶   启动镜像"
            textSize = 17f
            isAllCaps = false
            setTextColor(android.graphics.Color.WHITE)
            background = roundedBackground(0xFF3769D5.toInt(), dp(18))
            setOnClickListener { requestMirrorStart() }
        }
        val spacer = android.view.View(this)
        page.addView(heading, LinearLayout.LayoutParams(-1, -2))
        page.addView(subtitle, LinearLayout.LayoutParams(-1, -2))
        page.addView(status, LinearLayout.LayoutParams(-1, -2))
        page.addView(spacer, LinearLayout.LayoutParams(-1, 0, 1f))
        page.addView(diagnosticsButton, LinearLayout.LayoutParams(-1, dp(54)).apply {
            bottomMargin = dp(10)
        })
        page.addView(startMirrorButton, LinearLayout.LayoutParams(-1, dp(62)))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(android.graphics.Color.rgb(18, 21, 28))
            addView(page, android.view.ViewGroup.LayoutParams(-1, -1))
        }
        setContentView(scroll)

        val crashFile = File(filesDir, CRASH_FILE)
        val previousCrash = runCatching { crashFile.takeIf { it.exists() }?.readText() }.getOrNull()
        if (!previousCrash.isNullOrBlank() && previousCrash.contains("version=$APP_VERSION")) {
            status.text = "检测到本版本上次启动崩溃。已暂停自动启动，请把以下报告发给开发：\n\n$previousCrash"
            return
        } else {
            runCatching { crashFile.delete() }
        }

        if (widgetSettingsOnly) {
            showStatus("Z Flip5 Mirror 设置与诊断入口\n\n这里可以查看触摸诊断、无障碍状态和现有运行选项。")
            return
        }
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        if (mirrorStartRequested) beginPermissionFlow()
    }

    override fun onResume() {
        super.onResume()
        if (!::status.isInitialized || dialogShowing || widgetSettingsOnly || !mirrorStartRequested) return
        // Resume permission checks only for an explicit, still-pending mirror request.
        if (accessibilitySettingsOpened) beginPermissionFlow()
        mainHandler.removeCallbacks(accessibilityMonitor)
        mainHandler.postDelayed(accessibilityMonitor, 5000L)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(accessibilityWaiter)
        mainHandler.removeCallbacks(accessibilityMonitor)
        super.onPause()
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
        if (isFinishing || !::status.isInitialized || dialogShowing || !mirrorStartRequested) return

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
            if (!mainHandler.hasCallbacks(accessibilityWaiter)) {
                accessibilityWaitAttempts = 0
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

    private fun requestMirrorStart() {
        if (mirrorStartInProgress || mirrorStartRequested) return
        mirrorStartRequested = true
        if (remote != null) startMirror(remote!!) else beginPermissionFlow()
    }

    private fun startMirror(bridge: IPrivilegedShell) {
        if (!mirrorStartRequested || mirrorStartInProgress) return
        mirrorStartRequested = false
        mirrorStartInProgress = true
        showStatus("用户已启动镜像，正在把内屏画面连接到外屏……")
        Thread {
            val result = runCatching { bridge.startInnerMirror() }
                .getOrElse { "启动镜像失败：${it.javaClass.simpleName}: ${it.message}" }
            runOnUiThread {
                mirrorStartInProgress = false
                showStatus(result)
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.action == MirrorControlWidgetProvider.ACTION_WIDGET_START) requestMirrorStart()
        else if (intent?.action == MirrorControlWidgetProvider.ACTION_WIDGET_SETTINGS) {
            widgetSettingsOnly = true
            showStatus("Z Flip5 Mirror 设置与诊断入口\\n\\n这里可以查看触摸诊断、无障碍状态和现有运行选项。")
        }
    }

    private fun bindShell() {
        if (remote != null) {
            if (mirrorStartRequested) startMirror(remote!!)
            return
        }
        if (!binding.compareAndSet(false, true)) return
        showStatus("权限已具备，正在连接显示镜像服务……")
        try {
            Shizuku.bindUserService(userServiceArgs, connection)
        } catch (t: Throwable) {
            binding.set(false)
            showStatus("连接显示镜像服务失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundedBackground(color: Int, radius: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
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
        runOnUiThread { if (::status.isInitialized) status.text = message }
    }

    companion object {
        private const val REQUEST_CODE = 4205
        private const val USER_SERVICE_VERSION = 32
        private const val APP_VERSION = "1.5.64-display-controls-ui"
        private const val CRASH_FILE = "last_crash.txt"
    }
}
