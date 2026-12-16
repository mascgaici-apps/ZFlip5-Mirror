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

/**
 * Single-purpose launcher. Accessibility is checked first because it is the
 * supported single-finger input route; Shizuku is checked only after the user
 * has enabled the service in Android Settings.
 */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var wirelessRecoverySwitch: Switch
    private val binding = AtomicBoolean(false)
    private val permissionRequesting = AtomicBoolean(false)
    private val wirelessActionRunning = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var remote: IPrivilegedShell? = null
    private var dialogShowing = false
    private var accessibilitySettingsOpened = false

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
        wirelessRecoverySwitch = Switch(this).apply {
            text = "一键开启无线调试"
            // This is an action switch, not a persistent mirror/service toggle.
            // Always start unchecked so its state cannot be mistaken for actual ADB state.
            isChecked = false
            setPadding(28, 16, 28, 16)
            setOnCheckedChangeListener { _, checked ->
                handleWirelessRecoveryToggle(checked)
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            addView(wirelessRecoverySwitch, LinearLayout.LayoutParams(-1, -2))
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

    private fun handleWirelessRecoveryToggle(enabled: Boolean) {
        if (!enabled) {
            // Turning this action switch off must never disable system Wireless debugging.
            resetWirelessSwitch()
            return
        }
        // Prevent repeated taps from starting parallel permission grants or settings writes.
        if (!wirelessActionRunning.compareAndSet(false, true)) {
            resetWirelessSwitch()
            return
        }
        wirelessRecoverySwitch.isEnabled = false

        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val network = connectivity.activeNetwork
        val capabilities = network?.let { connectivity.getNetworkCapabilities(it) }
        if (capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) != true) {
            resetWirelessSwitch()
            showStatus("请先连接曾经配对并允许无线调试的 Wi‑Fi 网络，再执行开启。")
            return
        }

        val prefs = getSharedPreferences("wireless_recovery", MODE_PRIVATE)
        val permissionsVerified = prefs.getBoolean("permissions_verified", false)
        val bridge = remote

        // Verify/grant both sides whenever Shizuku is available. This avoids
        // assuming the manager permission exists merely because this app has it.
        if (bridge != null) {
            Thread {
                val grant = runCatching { bridge.prepareWirelessRecovery() }
                    .getOrElse { "ERROR: ${it.javaClass.simpleName}: ${it.message}" }
                runOnUiThread {
                    if (!grant.contains("OK: 两个权限均已验证")) {
                        resetWirelessSwitch()
                        showStatus("一次性权限配置失败：\n$grant")
                    } else {
                        // Bind the one-time manager grant to this exact installed package build.
                        // If Shizuku is reinstalled/updated, force a fresh privileged verification.
                        val managerStamp = shizukuManagerInstallStamp()
                        if (managerStamp == null) {
                            resetWirelessSwitch()
                            showStatus("无法读取 Shizuku 管理器安装信息；未保存一次性恢复配置。")
                        } else {
                            prefs.edit()
                                .putBoolean("permissions_verified", true)
                                .putString("shizuku_manager_install_stamp", managerStamp)
                                .apply()
                            enableWirelessAndVerify()
                        }
                    }
                }
            }.start()
        } else if (
            checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED &&
            permissionsVerified &&
            prefs.getString("shizuku_manager_install_stamp", null) == shizukuManagerInstallStamp()
        ) {
            enableWirelessAndVerify()
        } else {
            resetWirelessSwitch()
            showStatus("首次配置需要 Shizuku 服务正在运行。请先启动 Shizuku 并授权，再回来开启此开关。")
        }
    }

    private fun shizukuManagerInstallStamp(): String? = runCatching {
        val info = packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        "${info.longVersionCode}:${info.lastUpdateTime}"
    }.getOrNull()

    private fun enableWirelessAndVerify() {
        val writes = runCatching {
            val adb = Settings.Global.putInt(contentResolver, Settings.Global.ADB_ENABLED, 1)
            val wireless = Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 1)
            val timeout = Settings.Global.putLong(contentResolver, "adb_allowed_connection_time", 0L)
            adb && wireless && timeout
        }.getOrDefault(false)
        val adbEnabled = runCatching {
            Settings.Global.getInt(contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)
        val wirelessEnabled = runCatching {
            Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
        }.getOrDefault(false)
        val timeoutDisabled = runCatching {
            Settings.Global.getLong(contentResolver, "adb_allowed_connection_time", -1L) == 0L
        }.getOrDefault(false)

        if (!writes || !adbEnabled || !wirelessEnabled || !timeoutDisabled) {
            resetWirelessSwitch()
            showStatus(
                "系统没有完整接受 ADB / 无线调试设置。\n" +
                    "USB 调试=$adbEnabled，无线调试=$wirelessEnabled，授权超时关闭=$timeoutDisabled。"
            )
            return
        }

        resetWirelessSwitch()
        val shizukuOnline = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (shizukuOnline) {
            showStatus(
                "无线调试相关系统设置项已写入并回读成功；Shizuku Binder 当前在线。\n" +
                    "注意：设置项回读成功不等于系统实际连接已建立。"
            )
        } else {
            showStatus(
                "无线调试相关系统设置项已写入并回读成功。\n" +
                    "但 Shizuku Binder 当前离线：本开关不能通过 Android 公开接口强制启动 Shizuku 服务。\n" +
                    "请打开 Shizuku 管理器并按其提示启动服务；本开关不会伪报“Shizuku 已恢复”。"
            )
        }
    }

    private fun resetWirelessSwitch() {
        wirelessActionRunning.set(false)
        wirelessRecoverySwitch.setOnCheckedChangeListener(null)
        wirelessRecoverySwitch.isChecked = false
        wirelessRecoverySwitch.isEnabled = true
        wirelessRecoverySwitch.setOnCheckedChangeListener { _, checked ->
            handleWirelessRecoveryToggle(checked)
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
        private const val USER_SERVICE_VERSION = 33
        private const val APP_VERSION = "1.5.40-wireless-recovery-experiment"
        private const val CRASH_FILE = "last_crash.txt"
    }
}
