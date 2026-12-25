package com.zflip5.mirror

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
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
            showStatus("权限已具备，正在把内屏画面连接到外屏……")
            Thread {
                val result = runCatching { bridge.startInnerMirror() }
                    .getOrElse { "启动镜像失败：${it.javaClass.simpleName}: ${it.message}" }
                showStatus(result)
            }.start()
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
        widgetSettingsOnly = intent?.action == MirrorControlWidgetProvider.ACTION_WIDGET_SETTINGS
        status = TextView(this).apply {
            textSize = 16f
            setTextIsSelectable(true)
            setPadding(28, 28, 28, 28)
            text = "Z Flip5 Mirror\n\n正在检查外屏触控权限……"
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
                        runOnUiThread {
                            status.text = report
                            text = "读取触摸诊断报告"
                        }
                    }.start()
                }
            }
        }
        val wirelessRecoveryButton = Button(this).apply {
            val prefs = getSharedPreferences("wireless_recovery", MODE_PRIVATE)
            text = if (prefs.getBoolean("enabled", false)) "无线调试自动恢复：已开启" else "开启无线调试自动恢复"
            setOnClickListener {
                val enabled = prefs.getBoolean("enabled", false)
                if (enabled) {
                    prefs.edit().putBoolean("enabled", false).apply()
                    WirelessDebuggingRecoveryScheduler.cancel(this@MainActivity)
                    text = "开启无线调试自动恢复"
                    showStatus("无线调试自动恢复已关闭。")
                    return@setOnClickListener
                }
                val bridge = remote
                if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED) {
                    prefs.edit().putBoolean("enabled", true).apply()
                    WirelessDebuggingRecoveryScheduler.schedule(this@MainActivity)
                    text = "无线调试自动恢复：已开启"
                    showStatus("已开启自动恢复。重启后会自动等待 Wi-Fi 并尝试恢复无线调试；Android 仍可能要求系统网络信任确认。")
                } else if (bridge != null) {
                    text = "正在完成授权……"
                    Thread {
                        val grant = runCatching { bridge.grantWirelessRecoveryPermission(packageName) }
                            .getOrElse { "exit=125\\n" + it.javaClass.simpleName + ": " + it.message }
                        runOnUiThread {
                            if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED) {
                                prefs.edit().putBoolean("enabled", true).apply()
                                WirelessDebuggingRecoveryScheduler.schedule(this@MainActivity)
                                text = "无线调试自动恢复：已开启"
                                showStatus("授权完成，自动恢复已开启。")
                            } else {
                                text = "开启无线调试自动恢复"
                                showStatus("Shizuku 未能完成系统授权：\n" + grant + "\n请确认 Shizuku 已通过 ADB 正常启动并授权本应用。")
                            }
                        }
                    }.start()
                } else {
                    showStatus("请先启动 Shizuku 并允许 Z Flip5 Mirror 使用 Shizuku。返回本应用后再点这一个开关即可继续；无需手动执行 ADB 命令。")
                    val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (launch != null) runCatching { startActivity(launch) }
                }
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            addView(wirelessRecoveryButton, LinearLayout.LayoutParams(-1, -2))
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

        if (widgetSettingsOnly) {
            showStatus("Z Flip5 Mirror 设置与诊断入口\\n\\n这里可以查看触摸诊断、无障碍状态和现有运行选项。")
            return
        }
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        beginPermissionFlow()
    }

    override fun onResume() {
        super.onResume()
        if (!::status.isInitialized || dialogShowing || widgetSettingsOnly) return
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
        runOnUiThread { if (::status.isInitialized) status.text = message }
    }

    companion object {
        private const val REQUEST_CODE = 4205
        private const val USER_SERVICE_VERSION = 32
        private const val APP_VERSION = "1.5.49-wireless-recovery-one-switch"
        private const val CRASH_FILE = "last_crash.txt"
    }
}


/**
 * User-opt-in boot recovery attempt. This does not bypass Android/Samsung
 * wireless-debugging network trust or authorization requirements.
 */
class WirelessDebuggingRecoveryReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("wireless_recovery", android.content.Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return
        if (context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putString("last_result", "missing_write_secure_settings").apply()
            return
        }
        val devOptions = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        if (!devOptions) {
            prefs.edit().putString("last_result", "developer_options_disabled").apply()
            return
        }
        WirelessDebuggingRecoveryScheduler.schedule(context)
    }
}

/** Persisted network-aware retry: wait for network rather than giving up at boot. */
private object WirelessDebuggingRecoveryScheduler {
    private const val JOB_ID = 1547001
    fun cancel(context: android.content.Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
    }
    fun schedule(context: android.content.Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, WirelessDebuggingRecoveryJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build()
        scheduler.schedule(job)
    }
}

class WirelessDebuggingRecoveryJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val prefs = getSharedPreferences("wireless_recovery", MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) {
            jobFinished(params, false)
            return false
        }
        if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putString("last_result", "missing_write_secure_settings").apply()
            jobFinished(params, false)
            return false
        }
        val developerOptions = runCatching {
            Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        if (!developerOptions) {
            prefs.edit().putString("last_result", "developer_options_disabled").apply()
            jobFinished(params, false)
            return false
        }
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val wifiReady = runCatching {
            connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)
        if (!wifiReady) {
            prefs.edit().putString("last_result", "waiting_for_wifi").apply()
            jobFinished(params, true)
            return false
        }
        val accepted = runCatching {
            Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 1)
        }.getOrDefault(false)
        android.os.Handler(mainLooper).postDelayed({
            val actual = runCatching {
                Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
            }.getOrDefault(false)
            prefs.edit()
                .putString("last_result", when {
                    actual -> "setting_enabled_check_network_trust"
                    accepted -> "setting_reset_or_rejected_check_trusted_wifi"
                    else -> "setting_write_rejected"
                })
                .putLong("last_attempt", System.currentTimeMillis())
                .apply()
            jobFinished(params, false)
        }, 2500L)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}
