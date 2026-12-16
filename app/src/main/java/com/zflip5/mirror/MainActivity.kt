package com.zflip5.mirror

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import android.widget.Switch
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-purpose launcher. Accessibility is checked first because it is the
 * required system service readiness gate; Shizuku provides the privileged display
 * and live input process. Their lifecycles are monitored independently.
 */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private val binding = AtomicBoolean(false)
    private val permissionRequesting = AtomicBoolean(false)
    private val mirrorStarting = AtomicBoolean(false)
    private val connectionGeneration = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var remote: IPrivilegedShell? = null
    private var shellDeathRecipient: IBinder.DeathRecipient? = null
    private var activityResumed = false
    private var dialogShowing = false
    private var accessibilitySettingsOpened = false

    private val accessibilityWatchdog = object : Runnable {
        override fun run() {
            if (!activityResumed || !::status.isInitialized) return
            val enabled = isAccessibilityServiceEnabled()
            val connected = MirrorTouchAccessibilityService.isConnected()
            if (enabled && !connected) {
                status.text = "无障碍开关已开启，但 Android 尚未连接服务实例。正在等待系统恢复……"
                schedulePermissionRecheck()
            } else if (connected) {
                val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                val permissionGranted = binderAlive && runCatching {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                val shellAlive = remote?.let { bridge ->
                    runCatching { bridge.asBinder().isBinderAlive && bridge.asBinder().pingBinder() }.getOrDefault(false)
                } ?: false
                if (binderAlive && permissionGranted && !shellAlive && !binding.get()) {
                    status.text = "无障碍服务已连接，Shizuku 授权有效，正在恢复特权服务连接……"
                    schedulePermissionRecheck()
                } else if (!binderAlive) {
                    status.text = "无障碍服务已连接，等待 Shizuku Binder 恢复……"
                } else if (!permissionGranted) {
                    status.text = "Shizuku 授权已失效，请返回主界面重新授权。"
                }
            }
            mainHandler.postDelayed(this, 2500L)
        }
    }

    private val permissionRecheck = Runnable {
        if (activityResumed && !isFinishing) beginPermissionFlow()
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
                showStatus("系统显示控制通道返回了无效连接，正在重新连接……")
                schedulePermissionRecheck()
                return
            }
            val bridge = IPrivilegedShell.Stub.asInterface(service)
            val uid = runCatching { bridge.getUid() }.getOrElse {
                remote = null
                showStatus("无法验证 Shizuku 服务身份：${it.javaClass.simpleName}: ${it.message}")
                schedulePermissionRecheck()
                return
            }
            if (uid != 2000 && uid != 0) {
                remote = null
                showStatus("Shizuku 服务身份异常（UID=$uid），已停止操作。")
                return
            }
            shellDeathRecipient?.let { runCatching { service.unlinkToDeath(it, 0) } }
            val death = IBinder.DeathRecipient {
                runOnUiThread { handleShellDisconnected("Shizuku 特权服务进程已退出，正在恢复连接……") }
            }
            shellDeathRecipient = death
            runCatching { service.linkToDeath(death, 0) }
            remote = bridge
            val generation = connectionGeneration.incrementAndGet()
            if (!mirrorStarting.compareAndSet(false, true)) {
                showStatus("特权服务已连接，正在等待当前初始化任务完成……")
                return
            }
            showStatus("Shizuku 授权有效，特权服务已连接；正在初始化内屏显示……")
            Thread {
                val result = runCatching { bridge.startInnerMirror() }
                    .getOrElse { "启动镜像失败：${it.javaClass.simpleName}: ${it.message}" }
                runOnUiThread {
                    mirrorStarting.set(false)
                    val current = remote
                    val stillCurrent = connectionGeneration.get() == generation &&
                        current?.asBinder() === service &&
                        runCatching { service.isBinderAlive && service.pingBinder() }.getOrDefault(false)
                    if (stillCurrent) {
                        showStatus(result)
                    }
                }
            }.start()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            handleShellDisconnected("显示控制服务已断开，正在恢复连接……")
        }

        override fun onBindingDied(name: ComponentName) {
            handleShellDisconnected("显示控制绑定已失效，正在重新绑定……")
        }

        override fun onNullBinding(name: ComponentName) {
            handleShellDisconnected("系统返回空的显示控制绑定，稍后重试……")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { beginPermissionFlow() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            handleShellDisconnected("Shizuku 服务已停止。等待 Shizuku 恢复后自动重新连接……")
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
        status = TextView(this).apply {
            textSize = 16f
            setTextIsSelectable(true)
            setPadding(28, 28, 28, 28)
            text = "Z Flip5 Mirror\n\n正在检查外屏触控权限……"
        }
        val wirelessDebugSwitch = Switch(this).apply {
            text = "一键开启无线调试"
            textSize = 16f
            setPadding(28, 18, 28, 18)
            setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    isEnabled = false
                    runWirelessDebugRecovery {
                        isEnabled = true
                        isChecked = false
                    }
                }
            }
        }
        val diagnosticsButton = Button(this).apply {
            text = "读取触摸诊断报告"
            setOnClickListener {
                val bridge = remote
                if (bridge == null) {
                    showStatus("触摸诊断暂不可用：Shizuku 显示控制服务未连接。")
                } else {
                    text = "正在读取……"
                    Thread {
                        val report = runCatching { bridge.getTouchDiagnostics() }
                            .getOrElse { "读取诊断失败：" + it.javaClass.simpleName + ": " + it.message }
                        val accessibilityEnabled = runCatching { isAccessibilityServiceEnabled() }.getOrDefault(false)
                        val accessibilityConnected = MirrorTouchAccessibilityService.isConnected()
                        val shizukuBinderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                        val shizukuPermission = runCatching {
                            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                        }.getOrDefault(false)
                        val serviceBinderAlive = runCatching {
                            bridge.asBinder().isBinderAlive && bridge.asBinder().pingBinder()
                        }.getOrDefault(false)
                        val combinedReport = buildString {
                            appendLine(report)
                            appendLine("--- 权限生命周期 ---")
                            appendLine("无障碍系统开关：" + if (accessibilityEnabled) "已开启" else "未开启")
                            appendLine("无障碍服务实例：" + if (accessibilityConnected) "已连接" else "未连接")
                            appendLine("Shizuku Binder：" + if (shizukuBinderAlive) "存活" else "未连接")
                            appendLine("Shizuku 应用授权：" + if (shizukuPermission) "已授权" else "未授权")
                            appendLine("特权服务 Binder：" + if (serviceBinderAlive) "存活" else "已断开")
                        }
                        runOnUiThread {
                            status.text = combinedReport
                            text = "读取触摸诊断报告"
                        }
                    }.start()
                }
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            addView(wirelessDebugSwitch, LinearLayout.LayoutParams(-1, -2))
            addView(diagnosticsButton, LinearLayout.LayoutParams(-1, -2))
            addView(status, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(ScrollView(this).apply { addView(content) })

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
        beginPermissionFlow()
    }

    override fun onResume() {
        super.onResume()
        if (!::status.isInitialized) return
        activityResumed = true
        mainHandler.removeCallbacks(accessibilityWatchdog)
        mainHandler.post(accessibilityWatchdog)
        if (!dialogShowing) beginPermissionFlow()
    }

    override fun onPause() {
        activityResumed = false
        mainHandler.removeCallbacks(accessibilityWatchdog)
        mainHandler.removeCallbacks(permissionRecheck)
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        mainHandler.removeCallbacksAndMessages(null)
        shellDeathRecipient?.let { death ->
            remote?.asBinder()?.let { binder -> runCatching { binder.unlinkToDeath(death, 0) } }
        }
        shellDeathRecipient = null
        connectionGeneration.incrementAndGet()
        mirrorStarting.set(false)
        if (binding.get() || remote != null) {
            // Release this Activity's client binding even on system recreation.
            // The daemon service remains available to another active Cover Activity.
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            binding.set(false)
            remote = null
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
            schedulePermissionRecheck()
            return
        }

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

    /** One-shot action: grant WRITE_SECURE_SETTINGS once through Shizuku, then use it after reboot. */
    private fun runWirelessDebugRecovery(onFinished: () -> Unit) {
        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiConnected = runCatching {
            connectivity.allNetworks.any { network ->
                connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrDefault(false)
        if (!wifiConnected) {
            showStatus("无法开启无线调试：请先连接 Wi-Fi，然后再点击开关。")
            onFinished()
            return
        }
        Thread {
            try {
                if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
                    val shell = remote
                    val alive = shell != null && runCatching { shell.asBinder().isBinderAlive && shell.asBinder().pingBinder() }.getOrDefault(false)
                    if (!alive) {
                        runOnUiThread {
                            showStatus("首次设置尚未完成：请先启动 Shizuku 并让 ZFlip5-Mirror 连接成功，再点击此开关一次。之后授予的系统设置权限会跨重启保留。")
                            onFinished()
                        }
                        return@Thread
                    }
                    val grant = runCatching { shell!!.execute("pm grant com.zflip5.mirror android.permission.WRITE_SECURE_SETTINGS") }
                        .getOrElse { "执行授权命令失败：${it.javaClass.simpleName}: ${it.message}" }
                    if (!grant.startsWith("exit=0") || checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
                        runOnUiThread {
                            showStatus("一次性系统设置授权失败：$grant\n请确认 Shizuku 已获得 ADB Shell 授权后重试。")
                            onFinished()
                        }
                        return@Thread
                    }
                }
                val writeOk = runCatching { Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 1) }.getOrDefault(false)
                val actual = runCatching { Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) }.getOrDefault(0)
                val message = if (writeOk && actual == 1) {
                    "无线调试开关已成功写入并验证为开启。注意：这不会自动启动 Shizuku 服务；如果 Shizuku 没有自行运行，仍需手动启动 Shizuku。"
                } else {
                    "系统未确认无线调试已开启（写入结果=$writeOk，adb_wifi_enabled=$actual）。可能受到 One UI / Android 系统策略或网络状态限制。"
                }
                runOnUiThread { showStatus(message); onFinished() }
            } catch (t: Throwable) {
                runOnUiThread { showStatus("开启无线调试失败：${t.javaClass.simpleName}: ${t.message}"); onFinished() }
            }
        }.apply { name = "wireless-debug-recovery"; isDaemon = true; start() }
    }

    private fun bindShell() {
        val current = remote
        if (current != null && runCatching { current.asBinder().isBinderAlive && current.asBinder().pingBinder() }.getOrDefault(false)) return
        remote = null
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            binding.set(false)
            showStatus("等待 Shizuku Binder 恢复……")
            return
        }
        if (!binding.compareAndSet(false, true)) return
        showStatus("Shizuku 授权有效，正在连接特权显示服务……")
        try {
            Shizuku.bindUserService(userServiceArgs, connection)
        } catch (t: Throwable) {
            binding.set(false)
            showStatus("连接显示镜像服务失败：${t.javaClass.simpleName}: ${t.message}")
            schedulePermissionRecheck()
        }
    }

    private fun handleShellDisconnected(message: String) {
        connectionGeneration.incrementAndGet()
        mirrorStarting.set(false)
        shellDeathRecipient?.let { death ->
            remote?.asBinder()?.let { binder -> runCatching { binder.unlinkToDeath(death, 0) } }
        }
        remote = null
        runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
        binding.set(false)
        shellDeathRecipient = null
        showStatus(message)
        schedulePermissionRecheck()
    }

    private fun schedulePermissionRecheck() {
        if (!activityResumed || isFinishing) return
        mainHandler.removeCallbacks(permissionRecheck)
        mainHandler.postDelayed(permissionRecheck, 1200L)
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
        private const val USER_SERVICE_VERSION = 36
        private const val APP_VERSION = "1.5.37-lifecycle-race-guard"
        private const val CRASH_FILE = "last_crash.txt"
    }
}
