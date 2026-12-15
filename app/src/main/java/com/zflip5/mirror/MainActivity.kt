package com.zflip5.mirror

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import java.io.File
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-purpose entry point. Opening the app starts the display-routing flow;
 * permissions are requested only when needed. Touch interception is deliberately
 * not registered in this release after reports of system-wide input latency.
 */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private var shell: IPrivilegedShell? = null
    private val started = AtomicBoolean(false)
    private val binding = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bindTimeout = Runnable {
        if (binding.compareAndSet(true, false) && shell == null) {
            showStatus("Shizuku 已授权，但显示控制服务在 15 秒内没有启动。请确认 Shizuku 服务正在运行；本次没有修改屏幕状态。")
        }
    }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(false)
            .tag("zflip5-mirror-shell-v1")
            .processNameSuffix("display_control")
            .version(4)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            mainHandler.removeCallbacks(bindTimeout)
            binding.set(false)
            if (!service.isBinderAlive || !service.pingBinder()) {
                shell = null
                showStatus("Shizuku 已返回服务连接，但 Binder 已失效；没有执行显示控制命令。")
                return
            }
            val remote = IPrivilegedShell.Stub.asInterface(service)
            shell = remote
            val uid = runCatching { remote.getUid() }.getOrElse {
                shell = null
                showStatus("显示控制服务已连接，但无法验证服务身份：${it.javaClass.simpleName}: ${it.message}")
                return
            }
            if (uid != 2000 && uid != 0) {
                shell = null
                showStatus("显示控制服务身份异常（UID=$uid），已停止操作以保护系统。需要 Shizuku ADB Shell 或 Root 后端。")
                return
            }
            startDisplayFlow()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            mainHandler.removeCallbacks(bindTimeout)
            binding.set(false)
            shell = null
            showStatus("Shizuku 显示控制服务连接已断开。没有继续发送显示或触控命令。")
            started.set(false)
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) bindShell()
            else showStatus("尚未获得 Shizuku 授权。请允许授权后重新进入本应用。")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashRecorder()
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        status = TextView(this).apply {
            textSize = 16f
            setTextIsSelectable(true)
            setPadding(28, 28, 28, 28)
            text = "Z Flip5 Mirror\n\n正在检查显示路由和必要授权……"
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            addView(status, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(ScrollView(this).apply { addView(content) })
        val previousCrash = runCatching { File(filesDir, "last_crash.txt").takeIf { it.exists() }?.readText() }.getOrNull()
        if (!previousCrash.isNullOrBlank()) {
            status.text = "检测到上次启动发生崩溃。为避免重复闪退，本次暂不自动启动显示控制。请把下面的崩溃信息截图或复制发给开发：\\n\\n$previousCrash"
            return
        }
        beginPermissionFlow()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        mainHandler.removeCallbacks(bindTimeout)
        if (isFinishing && (binding.get() || shell != null)) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            binding.set(false)
        }
        super.onDestroy()
    }

    private fun beginPermissionFlow() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            showStatus("需要 Shizuku 提供系统显示控制授权。\n\n请先启动手机上的 Shizuku；启动后返回本应用，本功能会自动继续。")
            AlertDialog.Builder(this)
                .setTitle("需要启动 Shizuku")
                .setMessage("本功能需要 ADB Shell 级显示控制权限。请启动 Shizuku 服务后返回。")
                .setPositiveButton("打开 Shizuku") { _, _ ->
                    val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (launch != null) startActivity(launch)
                    else showStatus("未找到 Shizuku。请先安装并启动 Shizuku，然后重新打开本应用。")
                }
                .setNegativeButton("稍后", null)
                .show()
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            showStatus("正在请求 Shizuku 授权……")
            Shizuku.requestPermission(REQUEST_CODE)
        } else bindShell()
    }

    private fun bindShell() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            showStatus("Shizuku 服务当前不可用。请启动 Shizuku 后重新打开本应用。")
            return
        }
        showStatus("授权已具备，正在连接系统显示控制通道……")
        if (!binding.compareAndSet(false, true)) return
        try {
            Shizuku.bindUserService(userServiceArgs, connection)
            mainHandler.removeCallbacks(bindTimeout)
            mainHandler.postDelayed(bindTimeout, 15_000L)
        } catch (t: Throwable) {
            binding.set(false)
            mainHandler.removeCallbacks(bindTimeout)
            val detail = when (t) {
                is NullPointerException -> "Shizuku 参数不完整：${t.message ?: "空参数"}"
                is SecurityException -> "Shizuku 拒绝启动服务：${t.message ?: "权限不足"}"
                else -> "${t.javaClass.simpleName}: ${t.message ?: "无详细信息"}"
            }
            showStatus("连接显示控制通道失败：$detail\n\n本次没有启动触控拦截，也没有继续执行显示修改。")
        }
    }

    private fun startDisplayFlow() {
        if (!started.compareAndSet(false, true)) return
        Thread {
            val privileged = shell
            if (privileged == null) {
                started.set(false)
                showStatus("系统显示控制通道尚未就绪。")
                return@Thread
            }

            val log = StringBuilder()
            log.appendLine("Z Flip5 Mirror · 内屏画面外显")
            log.appendLine("正在自动检查双屏状态……")
            log.appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")

            val states = privileged.execute("cmd device_state print-states")
            val current = privileged.execute("cmd device_state state")
            log.appendLine("\n设备折叠状态列表：\n$states")
            log.appendLine("当前设备状态：\n$current")

            val candidates = SupportedDeviceState.parse(states).filter { it.isUnfoldedCandidate }
            var stateReady = false
            if (states.startsWith("exit=0\n") && candidates.size == 1) {
                val target = candidates.single()
                val snapshot = DeviceStateSnapshot.parse(current, target.id)
                if (snapshot.committedStateId != null) {
                    if (DeviceStateSnapshot.load(this@MainActivity) == null) {
                        DeviceStateSnapshot.save(this@MainActivity, snapshot)
                    }
                    if (snapshot.committedStateId == target.id) {
                        stateReady = true
                        log.appendLine("系统已处于展开显示状态：${target.name} (ID ${target.id})")
                    } else {
                        val changed = privileged.execute("cmd device_state state ${target.id}")
                        Thread.sleep(1600)
                        val after = privileged.execute("cmd device_state state")
                        stateReady = changed.startsWith("exit=0\n") &&
                            Regex("""Committed state:.*?identifier=(\d+)""")
                                .find(after)?.groupValues?.get(1)?.toIntOrNull() == target.id
                        log.appendLine("\n请求系统进入展开显示状态：${target.name} (ID ${target.id})")
                        log.appendLine("切换命令：\n$changed")
                        log.appendLine("切换后状态：\n$after")
                    }
                } else {
                    log.appendLine("\n无法读取当前设备状态，出于安全考虑不修改折叠状态。")
                }
            } else {
                log.appendLine("\n无法唯一识别系统展开状态（候选数：${candidates.size}），未修改设备状态。")
            }

            val displays = getSystemService(DisplayManager::class.java).displays
            log.appendLine("\nAndroid 当前逻辑显示器：")
            displays.forEach { display ->
                val size = android.graphics.Point()
                @Suppress("DEPRECATION")
                display.getRealSize(size)
                log.appendLine("Display ${display.displayId}: ${display.name}, ${size.x}×${size.y}, rotation=${display.rotation}, state=${display.state}")
            }

            val physical = privileged.execute("dumpsys SurfaceFlinger --display-id")
            log.appendLine("\nSurfaceFlinger 物理显示器：\n$physical")
            val ids = Regex("""(?m)^\s*Display\s+(\d+)\b""")
                .findAll(physical)
                .mapNotNull { it.groupValues[1].toLongOrNull() }
                .distinct()
                .toList()

            if (stateReady && physical.startsWith("exit=0\n") && ids.size >= 2) {
                val source = ids[0]
                val target = ids[1]
                val mirror = privileged.execute("service call SurfaceFlinger 1044 i64 0 i64 $source i64 $target")
                val accepted = mirror.startsWith("exit=0\n") && !mirror.contains("SecurityException", true)
                val prefs = getSharedPreferences("physical_display_mirror", MODE_PRIVATE)
                if (accepted) prefs.edit().putLong("target_display_id", target).apply()
                else prefs.edit().remove("target_display_id").apply()
                log.appendLine("\n物理显示镜像请求：$source → $target")
                log.appendLine("执行结果：\n$mirror")
                log.appendLine(if (accepted) "镜像请求已送达系统；仍需确认外屏实际出现内屏画面。" else "系统未接受镜像请求，未启用触控转发。")
            } else {
                log.appendLine("\n尚未满足安全的镜像条件：需要系统展开状态成功，并且识别到至少两个物理显示器。")
                if (!stateReady) log.appendLine("当前未确认系统进入展开状态，因此没有继续发送镜像请求。")
                if (ids.size < 2) log.appendLine("当前可识别的物理显示器数量不足两个。")
            }

            log.appendLine("\n安全保护：本版本已完全停用辅助触控拦截，不会接管内屏触摸、通知栏手势或系统导航手势。")
            log.appendLine("当前仅自动尝试系统显示状态与物理显示镜像；没有确认外屏画面前，不会开启触控映射。")
            showStatus(log.toString())
        }.start()
    }

    /** Persist the exact uncaught exception so a crash can be diagnosed without ADB. */
    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val report = buildString {
                    appendLine("ZFlip5-Mirror crash report")
                    appendLine("version=1.4.9 / versionCode=39")
                    appendLine("thread=${thread.name}")
                    appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
                    appendLine("exception=${error.javaClass.name}: ${error.message}")
                    val trace = java.io.StringWriter()
                    error.printStackTrace(java.io.PrintWriter(trace))
                    append(trace.toString())
                }
                File(filesDir, "last_crash.txt").writeText(report)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun showStatus(message: String) {
        runOnUiThread { if (::status.isInitialized) status.text = message }
    }

    companion object {
        private const val REQUEST_CODE = 4205
    }
}
