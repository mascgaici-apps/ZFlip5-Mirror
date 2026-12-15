package com.zflip5.mirror

import android.app.Activity
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.hardware.display.DisplayManager
import rikka.shizuku.Shizuku

class MainActivity : Activity() {
    private lateinit var report: TextView
    private var privilegedShell: IPrivilegedShell? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(false)
            .tag("zflip5-mirror-shell-v1")
            .version(1)
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            privilegedShell = IPrivilegedShell.Stub.asInterface(service)
            runOnUiThread {
                report.text = DisplayInventory(this@MainActivity).buildReport() +
                    "\n\nShizuku UserService：已连接\n服务 UID：${runCatching { privilegedShell?.getUid() }.getOrNull()}"
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            privilegedShell = null
            runOnUiThread { report.append("\n\nShizuku UserService：连接已断开") }
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindPrivilegedService()
            } else {
                report.append("\n\nShizuku 权限未授予。")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(permissionListener)

        val connect = Button(this).apply {
            text = "连接 Shizuku / 请求授权"
            setOnClickListener { connectShizuku() }
        }
        val capture = Button(this).apply {
            text = "读取 Shell 显示参数并保存快照"
            setOnClickListener { captureShellSnapshot() }
        }
        val refresh = Button(this).apply {
            text = "刷新设备与显示器信息"
            setOnClickListener { refreshReport() }
        }
        report = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(24, 16, 24, 24)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(12, 12, 12, 12)
            addView(refresh, LinearLayout.LayoutParams(-1, -2))
            addView(connect, LinearLayout.LayoutParams(-1, -2))
            addView(capture, LinearLayout.LayoutParams(-1, -2))
            addView(report, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(ScrollView(this).apply { addView(content) })
        refreshReport()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        super.onDestroy()
    }

    private fun refreshReport() {
        report.text = DisplayInventory(this).buildReport() + "\n\n" + shizukuStatus()
    }

    private fun shizukuStatus(): String = buildString {
        appendLine("Shizuku 状态")
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        appendLine("服务端 Binder：${if (alive) "在线" else "未连接"}")
        if (alive) {
            val uid = runCatching { Shizuku.getUid() }.getOrNull()
            appendLine("服务端 UID：$uid (${when (uid) { 0 -> "Root"; 2000 -> "ADB Shell"; null -> "未知"; else -> "其他身份" }})")
            appendLine("应用授权：${if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) "已授权" else "未授权"}")
        } else {
            appendLine("请先启动 Shizuku；非 Root 设备可通过 Android 无线调试启动。")
        }
        appendLine("已保存快照：${DisplayOverrideSnapshot.load(this@MainActivity).size} 个显示器")
    }

    private fun connectShizuku() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            report.text = shizukuStatus() + "\n\n请先启动 Shizuku 服务。"
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(REQUEST_CODE)
        } else {
            bindPrivilegedService()
        }
    }

    private fun bindPrivilegedService() {
        runCatching {
            Shizuku.bindUserService(userServiceArgs, userServiceConnection)
        }.onFailure {
            report.append("\n\n连接 UserService 失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun captureShellSnapshot() {
        val shell = privilegedShell
        if (shell == null) {
            report.append("\n\n尚未连接特权 Shell。请先连接 Shizuku。")
            return
        }
        report.append("\n\n正在读取 Shell 显示参数……")
        Thread {
            val displays = getSystemService(DisplayManager::class.java).displays
            val snapshots = displays.map { display ->
                val id = display.displayId
                val size = shell.execute("wm size -d $id")
                val density = shell.execute("wm density -d $id")
                DisplayOverrideSnapshot(id, size, density)
            }
            DisplayOverrideSnapshot.save(this, snapshots)
            val deviceStates = shell.execute("cmd device_state print-states")
            val currentState = shell.execute("cmd device_state print-state")
            runOnUiThread {
                report.text = buildString {
                    append(DisplayInventory(this@MainActivity).buildReport())
                    appendLine()
                    appendLine("Shizuku Shell 读取结果")
                    appendLine("执行身份 UID：${runCatching { shell.getUid() }.getOrNull()}")
                    snapshots.forEach { snapshot ->
                        appendLine()
                        appendLine("Display ${snapshot.displayId}")
                        appendLine("wm size：${snapshot.sizeOutput}")
                        appendLine("wm density：${snapshot.densityOutput}")
                        appendLine("预生成恢复命令（当前尚未执行任何修改）：")
                        snapshot.restoreCommands().forEach { appendLine("  $it") }
                    }
                    appendLine()
                    appendLine("设备状态列表：")
                    appendLine(deviceStates)
                    appendLine("当前设备状态：")
                    appendLine(currentState)
                    appendLine()
                    appendLine("快照已保存到本机。当前版本只读取，不修改分辨率、密度或折叠状态。")
                }
            }
        }.start()
    }

    companion object {
        private const val REQUEST_CODE = 4205
    }
}
