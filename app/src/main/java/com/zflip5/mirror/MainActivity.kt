package com.zflip5.mirror

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
    private var widgetSettingsOnly = false
    private var mirrorStartRequested = false
    private var mirrorStartInProgress = false
    private var lastDiagnosticsReport: String = ""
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
            if (mirrorStartRequested) startMirror(bridge)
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
        status = TextView(this).apply {
            textSize = 16f
            setTextIsSelectable(true)
            setPadding(28, 28, 28, 28)
            text = "Z Flip5 Mirror\n\n正在检查外屏触控权限……"
        }
        val startMirrorButton = Button(this).apply {
            text = "启动镜像"
            setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_media_play, 0, 0, 0)
            compoundDrawablePadding = (12 * resources.displayMetrics.density).toInt()
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { requestMirrorStart() }
        }
        val screenModeButton = Button(this).apply {
            text = "屏幕状态设置"
            setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_view, 0, 0, 0)
            compoundDrawablePadding = (12 * resources.displayMetrics.density).toInt()
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { showScreenModeDialog() }
        }
        val diagnosticsButton = Button(this).apply {
            text = "读取诊断报告（无需 Shizuku）"
            setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_info_details, 0, 0, 0)
            compoundDrawablePadding = (12 * resources.displayMetrics.density).toInt()
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                val bridgeAtClick = remote
                val canBindForDiagnostics = runCatching {
                    Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                if (bridgeAtClick == null && canBindForDiagnostics) bindShell()
                val localReport = buildLocalDiagnosticsReport()
                text = "正在整理诊断……"
                isEnabled = false
                Thread {
                    var bridge = bridgeAtClick
                    if (bridge == null && canBindForDiagnostics) {
                        for (attempt in 0 until 20) {
                            bridge = remote
                            if (bridge != null) break
                            Thread.sleep(150L)
                        }
                    }
                    val enhanced = if (bridge != null) {
                        runCatching { bridge!!.getTouchDiagnostics() }
                            .fold(
                                { "\n\n=== Shizuku 增强诊断 ===\n$it" },
                                { "\n\n=== Shizuku 增强诊断读取失败 ===\n${it.javaClass.simpleName}: ${it.message}" }
                            )
                    } else {
                        "\n\n=== Shizuku 增强诊断 ===\n未获取：UserService 当前未连接。基础诊断已正常生成；请检查报告中的 Binder 和授权状态。"
                    }
                    val report = localReport + enhanced
                    runOnUiThread {
                        lastDiagnosticsReport = report
                        status.text = report
                        text = "重新读取诊断报告"
                        isEnabled = true
                    }
                }.start()
            }
        }
        val density = resources.displayMetrics.density
        val horizontalInset = (20 * density).toInt()
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(startMirrorButton, LinearLayout.LayoutParams(-1, (56 * density).toInt()).apply {
                bottomMargin = (14 * density).toInt()
            })
            addView(screenModeButton, LinearLayout.LayoutParams(-1, (56 * density).toInt()).apply {
                bottomMargin = (14 * density).toInt()
            })
            addView(diagnosticsButton, LinearLayout.LayoutParams(-1, (56 * density).toInt()))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(horizontalInset, 0, horizontalInset, (24 * density).toInt())
            minimumHeight = resources.displayMetrics.heightPixels
            addView(actions, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(status, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        })

        val crashFile = File(filesDir, CRASH_FILE)
        val previousCrash = runCatching { crashFile.takeIf { it.exists() }?.readText() }.getOrNull()
        if (!previousCrash.isNullOrBlank() && previousCrash.contains("version=$APP_VERSION")) {
            status.text = "检测到本版本上次启动崩溃。已暂停自动启动，请把以下报告发给开发：\n\n$previousCrash"
            return
        } else {
            runCatching { crashFile.delete() }
        }

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        if (mirrorStartRequested) beginPermissionFlow()
        else showStatus(if (widgetSettingsOnly) {
            "软件设置与诊断入口已打开。屏幕模式控制不会启动或重连镜像。"
        } else {
            "应用已就绪。只有点击“启动镜像”才会连接内屏画面；诊断报告可在 Shizuku 未连接时读取。"
        })
    }

    override fun onResume() {
        super.onResume()
        if (!::status.isInitialized || dialogShowing || !mirrorStartRequested) return
        // Only continue permission checks for a user-requested mirror start.
        beginPermissionFlow()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        mainHandler.removeCallbacksAndMessages(null)
        if (isFinishing && (binding.get() || remote != null)) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, false) }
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

    private fun buildLocalDiagnosticsReport(): String {
        val accessibilityManager = getSystemService(ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val installed = runCatching { isAccessibilityServiceInstalled() }.getOrDefault(false)
        val enabled = runCatching { isAccessibilityServiceEnabled() }.getOrDefault(false)
        val connected = runCatching { MirrorTouchAccessibilityService.isConnected() }.getOrDefault(false)
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val permission = if (!binderAlive) {
            "无法检查（Shizuku Binder 不可用）"
        } else {
            runCatching {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) "已授权" else "未授权"
            }.getOrElse { "检查失败：${it.javaClass.simpleName}: ${it.message}" }
        }
        val userService = when {
            remote == null -> "未连接"
            runCatching { remote?.asBinder()?.isBinderAlive == true }.getOrDefault(false) -> "已连接且 Binder 存活"
            else -> "对象存在但 Binder 已死亡"
        }
        val oneUi = runCatching {
            val type = Class.forName("android.os.SystemProperties")
            type.getMethod("get", String::class.java).invoke(null, "ro.build.version.oneui") as? String
        }.getOrNull().orEmpty().ifBlank { "系统未公开该属性" }
        val displays = runCatching {
            val manager = getSystemService(DisplayManager::class.java)
            manager?.displays?.joinToString("\n") { display ->
                val state = when (display.state) {
                    Display.STATE_ON -> "ON"
                    Display.STATE_OFF -> "OFF"
                    Display.STATE_DOZE -> "DOZE"
                    Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
                    Display.STATE_UNKNOWN -> "UNKNOWN"
                    else -> display.state.toString()
                }
                val mode = display.mode
                "Display id=${display.displayId}, name=${display.name}, state=$state, rotation=${display.rotation}, " +
                    "valid=${display.isValid}, flags=0x${display.flags.toString(16)}, " +
                    "mode=${mode?.physicalWidth ?: 0}x${mode?.physicalHeight ?: 0}"
            }.orEmpty().ifBlank { "系统未返回显示器列表" }
        }.getOrElse { "读取显示器列表失败：${it.javaClass.simpleName}: ${it.message}" }
        val packageVersion = runCatching {
            val info = packageManager.getPackageInfo(packageName, 0)
            val versionCode = if (Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName} (versionCode=$versionCode)"
        }.getOrElse { "读取失败：${it.message}" }
        return buildString {
            appendLine("ZFlip5-Mirror 本地基础诊断")
            appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("应用版本：$packageVersion")
            appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android：${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            appendLine("One UI 属性：$oneUi")
            appendLine("Build ID：${Build.ID}")
            appendLine("Build fingerprint：${Build.FINGERPRINT}")
            appendLine("--- 无障碍服务 ---")
            appendLine("服务已安装：$installed")
            appendLine("系统开关已开启：$enabled")
            appendLine("服务进程已连接：$connected")
            appendLine("系统已安装无障碍服务数：${runCatching { accessibilityManager?.installedAccessibilityServiceList?.size ?: -1 }.getOrDefault(-1)}")
            appendLine("--- Shizuku 状态（分项）---")
            appendLine("Binder 存活：$binderAlive")
            appendLine("应用授权：$permission")
            appendLine("UserService：$userService")
            appendLine("当前应用进程 PID：${android.os.Process.myPid()} UID：${android.os.Process.myUid()}")
            appendLine("正在绑定 UserService：${binding.get()}")
            appendLine("--- 当前显示器（系统公开信息）---")
            appendLine(displays)
            appendLine("--- 说明 ---")
            appendLine("本报告不依赖 Shizuku；显示器状态为 Android DisplayManager 可见信息，不将其单独等同于物理内外屏模式。")
        }
    }

    /**
     * Opens the three mutually-exclusive display modes from inside the app.
     * The selected action only requests a DeviceState change; it never starts,
     * stops, or reconnects the mirroring service.
     */
    private fun showScreenModeDialog() {
        val labels = arrayOf("双屏", "仅外屏", "仅内屏")
        val states = intArrayOf(
            WidgetDeviceStateActivity.STATE_DUAL,
            WidgetDeviceStateActivity.STATE_OUTER_ONLY,
            WidgetDeviceStateActivity.STATE_INNER_ONLY
        )
        AlertDialog.Builder(this)
            .setTitle("屏幕状态设置")
            .setSingleChoiceItems(labels, -1) { dialog, which ->
                dialog.dismiss()
                val intent = Intent(this, WidgetDeviceStateActivity::class.java)
                    .putExtra(WidgetDeviceStateActivity.EXTRA_STATE, states[which])
                startActivity(intent)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun requestMirrorStart() {
        if (mirrorStartInProgress || mirrorStartRequested) return
        widgetSettingsOnly = false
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
                .getOrElse { "启动镜像失败：" + it.javaClass.simpleName + ": " + it.message }
            runOnUiThread {
                mirrorStartInProgress = false
                showStatus(result)
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        when (intent?.action) {
            MirrorControlWidgetProvider.ACTION_WIDGET_START -> requestMirrorStart()
            MirrorControlWidgetProvider.ACTION_WIDGET_SETTINGS -> {
                widgetSettingsOnly = true
                mirrorStartRequested = false
                showStatus("软件设置与诊断入口已打开。屏幕模式控制不会启动或重连镜像。")
            }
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
        runOnUiThread { if (::status.isInitialized) status.text = message }
    }

    companion object {
        private const val REQUEST_CODE = 4205
        private const val USER_SERVICE_VERSION = 34
        private const val APP_VERSION = "1.5.66-main-screen-ui"
        private const val CRASH_FILE = "last_crash.txt"
    }
}
