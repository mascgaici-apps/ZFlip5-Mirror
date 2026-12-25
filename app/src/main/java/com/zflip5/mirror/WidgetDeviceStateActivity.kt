package com.zflip5.mirror

import android.app.Activity
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/** Applies a user-selected screen mode without changing the mirror implementation. */
class WidgetDeviceStateActivity : Activity() {
    private lateinit var status: TextView
    private val binding = AtomicBoolean(false)
    private var bound = false
    private var completed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestedState by lazy {
        intent.getIntExtra(EXTRA_STATE, INVALID_STATE)
    }

    private data class Target(val id: Int, val name: String, val label: String)

    private val target: Target?
        get() = when (requestedState) {
            STATE_INNER_ONLY -> Target(STATE_INNER_ONLY, "OPENED", "仅内屏")
            STATE_OUTER_ONLY -> Target(STATE_OUTER_ONLY, "CLOSED", "仅外屏")
            STATE_DUAL -> Target(STATE_DUAL, "CONCURRENT_INNER_DEFAULT", "双屏")
            else -> null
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
            bound = true
            val bridge = IPrivilegedShell.Stub.asInterface(service)
            val uid = runCatching { bridge.getUid() }.getOrDefault(-1)
            if (uid != 2000 && uid != 0) {
                finishWith("Shizuku 服务身份异常（UID=$uid），未执行屏幕模式切换。", false)
                return
            }
            Thread {
                val result = runCatching { applyDisplayMode(bridge) }
                    .getOrElse { "屏幕模式切换失败：${it.javaClass.simpleName}: ${it.message}" }
                runOnUiThread { finishWith(result, result.startsWith("成功：")) }
            }.start()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            binding.set(false)
            bound = false
            if (!completed) finishWith("Shizuku 显示控制服务已断开，未确认屏幕模式。", false)
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { connectOrRequestPermission() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { finishWith("Shizuku 已停止，请先启动 Shizuku。", false) }
    }
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) bindShell()
            else finishWith("未获得 Shizuku 授权，没有改变屏幕状态。", false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(28, 28, 28, 28)
            text = target?.let { "正在切换到${it.label}模式……" } ?: "无效的屏幕模式请求。"
        }
        setContentView(status)
        if (target == null) {
            finishWith("无效的屏幕模式请求。", false)
            return
        }
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        connectOrRequestPermission()
    }

    private fun connectOrRequestPermission() {
        if (completed || isFinishing) return
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            finishWith("Shizuku 尚未启动，请启动 Shizuku 后重试。", false)
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }
                .onFailure { finishWith("请求 Shizuku 授权失败：${it.message}", false) }
        } else bindShell()
    }

    private fun bindShell() {
        if (completed || !binding.compareAndSet(false, true)) return
        runCatching { Shizuku.bindUserService(userServiceArgs, connection) }
            .onFailure {
                binding.set(false)
                finishWith("连接 Shizuku 服务失败：${it.javaClass.simpleName}: ${it.message}", false)
            }
    }

    private fun applyDisplayMode(bridge: IPrivilegedShell): String {
        val selected = target ?: return "无效的屏幕模式请求。"

        // Do not let a screen-only mode silently tear down an active mirror session.
        val mirrorState = getSharedPreferences(MirrorWidgetState.PREFERENCES, MODE_PRIVATE)
            .getString(MirrorWidgetState.KEY_STATE, "unknown")
        if (selected.id != STATE_DUAL && (mirrorState == "running" || mirrorState == "starting")) {
            return "镜像正在运行或连接中。为保护原有投射镜像，请先停止镜像，再切换为单屏模式。"
        }

        val statesResult = bridge.execute("cmd device_state print-states")
        if (!statesResult.startsWith("exit=0")) return "读取设备支持状态失败：$statesResult"
        val states = Regex("identifier=(\\d+), name='([^']+)'")
            .findAll(statesResult.substringAfter('\n', ""))
            .associate { it.groupValues[2] to it.groupValues[1].toInt() }
        val discoveredId = states[selected.name]
            ?: return "当前系统没有公开 ${selected.name} 状态，未执行切换。"
        if (discoveredId != selected.id) {
            return "设备状态编号与 Z Flip5 已知映射不一致（${selected.name}=${discoveredId}），为避免误切换已停止。"
        }

        val commandResult = bridge.execute("cmd device_state state ${selected.id}")
        if (!commandResult.startsWith("exit=0")) return "系统拒绝切换屏幕模式：$commandResult"
        Thread.sleep(900)
        val actualResult = bridge.execute("cmd device_state print-state")
        if (!actualResult.startsWith("exit=0")) {
            return "模式请求已发送，但读取系统当前状态失败：$actualResult"
        }
        val actual = Regex("identifier=(\\d+)").find(actualResult)?.groupValues?.get(1)
            ?: actualResult.lineSequence().drop(1).firstOrNull()?.trim()
                .lineSequence().firstOrNull()?.takeIf { it.toIntOrNull() != null }
        if (actual != selected.id.toString()) {
            return "系统没有确认目标模式。请求=${selected.name}(${selected.id})，当前=${actual ?: "未知"}。系统读回：${actualResult.take(500)}"
        }
        return "成功：已切换为${selected.label}模式。"
    }

    private fun finishWith(message: String, success: Boolean) {
        if (completed) return
        completed = true
        if (::status.isInitialized) status.text = message
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        if (success) mainHandler.postDelayed({ if (!isFinishing) finish() }, 900L)
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        if (bound || binding.get()) runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
        binding.set(false)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_STATE = "device_state"
        const val STATE_OUTER_ONLY = 0
        const val STATE_INNER_ONLY = 3
        const val STATE_DUAL = 4
        private const val INVALID_STATE = -1
        private const val REQUEST_CODE = 4210
        private const val USER_SERVICE_VERSION = 33
    }
}
