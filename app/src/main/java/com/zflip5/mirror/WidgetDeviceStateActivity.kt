package com.zflip5.mirror

import android.app.Activity
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.content.pm.PackageManager
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/** Applies an explicit folded/unfolded device-state override from the Flex Window widget. */
class WidgetDeviceStateActivity : Activity() {
    private lateinit var status: TextView
    private val binding = AtomicBoolean(false)
    private var bound = false
    private var completed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestedState by lazy {
        val extra = intent.getIntExtra(EXTRA_STATE, INVALID_STATE)
        if (extra == STATE_OPENED || extra == STATE_CLOSED) extra
        else when (intent.action) {
            ACTION_FORCE_OPEN -> STATE_OPENED
            ACTION_FORCE_CLOSED -> STATE_CLOSED
            else -> INVALID_STATE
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
            bound = true
            val bridge = IPrivilegedShell.Stub.asInterface(service)
            val uid = runCatching { bridge.getUid() }.getOrDefault(-1)
            if (uid != 2000 && uid != 0) {
                finishWith("Shizuku 服务身份异常（UID=$uid），未执行状态切换。", false)
                return
            }
            Thread {
                val result = runCatching { applyDeviceState(bridge) }
                    .getOrElse { "状态切换失败：${it.javaClass.simpleName}: ${it.message}" }
                runOnUiThread { finishWith(result, result.startsWith("成功：")) }
            }.start()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            binding.set(false)
            bound = false
            if (!completed) finishWith("Shizuku 显示控制服务已断开，未确认状态切换。", false)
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
            else finishWith("未获得 Shizuku 授权，没有改变设备状态。", false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(28, 28, 28, 28)
            text = when (requestedState) {
                STATE_OPENED -> "正在请求系统识别为展开状态……"
                STATE_CLOSED -> "正在请求系统识别为折叠状态……"
                else -> "无效的设备状态请求。"
            }
        }
        setContentView(status)
        if (requestedState != STATE_OPENED && requestedState != STATE_CLOSED) {
            finishWith("无效的设备状态请求。", false)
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

    private fun applyDeviceState(bridge: IPrivilegedShell): String {
        val statesResult = bridge.execute("cmd device_state print-states")
        if (!statesResult.startsWith("exit=0")) return "读取设备支持状态失败：$statesResult"
        val states = Regex("identifier=(\\d+), name='([^']+)'")
            .findAll(statesResult.substringAfter('\n', ""))
            .associate { it.groupValues[2] to it.groupValues[1].toInt() }
        val expectedName = if (requestedState == STATE_OPENED) "OPENED" else "CLOSED"
        val expectedId = if (requestedState == STATE_OPENED) STATE_OPENED else STATE_CLOSED
        val discoveredId = states[expectedName]
            ?: return "当前系统没有公开 $expectedName 设备状态，未执行切换。"
        if (discoveredId != expectedId) {
            return "设备状态编号与已验证的 Z Flip5 不一致（$expectedName=$discoveredId），为避免误切换已停止。"
        }
        val commandResult = bridge.execute("cmd device_state state $discoveredId")
        if (!commandResult.startsWith("exit=0")) return "系统拒绝切换设备状态：$commandResult"
        Thread.sleep(900)
        val actualResult = bridge.execute("cmd device_state print-state")
        if (!actualResult.startsWith("exit=0")) {
            return "状态请求已发送，但读取系统当前状态失败：$actualResult"
        }
        // Android 15/16 normally prints a decorated DeviceState line, not a bare ID.
        // Accept both the decorated form and a plain numeric response.
        val actual = Regex("identifier=(\\d+)").find(actualResult)?.groupValues?.get(1)
            ?: actualResult.substringAfter("exit=0\n", "").trim()
                .lineSequence().firstOrNull()?.takeIf { it.toIntOrNull() != null }
        if (actual != discoveredId.toString()) {
            return "系统没有确认目标状态。请求=$expectedName($discoveredId)，当前=${actual ?: "未知"}。系统读回内容：${actualResult.take(500)}"
        }
        return if (requestedState == STATE_OPENED) {
            "成功：系统当前识别为展开状态（实体铰链不会移动）。"
        } else {
            "成功：系统当前识别为折叠状态（实体铰链不会移动）。"
        }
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
        const val ACTION_FORCE_OPEN = "com.zflip5.mirror.widget.FORCE_OPEN"
        const val ACTION_FORCE_CLOSED = "com.zflip5.mirror.widget.FORCE_CLOSED"
        const val STATE_CLOSED = 0
        const val STATE_OPENED = 3
        private const val INVALID_STATE = -1
        private const val REQUEST_CODE = 4210
        private const val USER_SERVICE_VERSION = 32
    }
}
