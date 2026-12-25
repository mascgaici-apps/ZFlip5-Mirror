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

/** Changes only the requested device state; it never starts or reconnects mirroring. */
class WidgetDeviceStateActivity : Activity() {
    private lateinit var status: TextView
    private val binding = AtomicBoolean(false)
    private var bound = false
    private var completed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestedState by lazy { intent.getIntExtra(EXTRA_STATE, INVALID_STATE) }

    private data class Target(val name: String, val label: String, val inner: String, val outer: String)

    private val target: Target?
        get() = when (requestedState) {
            STATE_INNER_ONLY -> Target("OPENED", "仅内屏", "ON", "OFF")
            STATE_OUTER_ONLY -> Target("CLOSED", "仅外屏", "OFF", "ON")
            STATE_DUAL -> Target("CONCURRENT_INNER_DEFAULT", "双屏", "ON", "ON")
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
            if (!service.isBinderAlive || !service.pingBinder()) {
                finishWith("Shizuku 返回的服务 Binder 无效，未切换屏幕。", false)
                return
            }
            val bridge = IPrivilegedShell.Stub.asInterface(service)
            val uid = runCatching { bridge.getUid() }.getOrDefault(-1)
            if (uid != 2000 && uid != 0) {
                finishWith("Shizuku 服务身份异常（UID=" + uid + "），未执行屏幕模式切换。", false)
                return
            }
            Thread {
                val result = runCatching { applyDisplayMode(bridge) }
                    .getOrElse { "屏幕模式切换失败：" + it.javaClass.simpleName + ": " + it.message }
                runOnUiThread { finishWith(result, result.startsWith("已确认：")) }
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
        runOnUiThread { finishWith("Shizuku 已停止；没有确认屏幕模式。", false) }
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
            text = target?.let { "正在请求" + it.label + "模式……\\n随后核对 Display 0/1 的实际亮灭状态。" }
                ?: "无效的屏幕模式请求。"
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
                .onFailure { finishWith("请求 Shizuku 授权失败：" + it.message, false) }
        } else bindShell()
    }

    private fun bindShell() {
        if (completed || !binding.compareAndSet(false, true)) return
        runCatching { Shizuku.bindUserService(userServiceArgs, connection) }
            .onFailure {
                binding.set(false)
                finishWith("连接 Shizuku 服务失败：" + it.javaClass.simpleName + ": " + it.message, false)
            }
    }

    private fun applyDisplayMode(bridge: IPrivilegedShell): String {
        val selected = target ?: return "无效的屏幕模式请求。"
        val statesResult = bridge.execute("cmd device_state print-states")
        if (!statesResult.startsWith("exit=0")) return "读取系统支持的设备状态失败：" + statesResult
        val states = Regex("identifier=(\\d+), name='([^']+)'")
            .findAll(statesResult.substringAfter('\n', ""))
            .associate { it.groupValues[2] to it.groupValues[1].toInt() }
        val discoveredId = states[selected.name]
            ?: return "当前固件没有公开 " + selected.name + " 状态；未执行切换。\\n支持状态：" + statesResult

        val commandResult = bridge.execute("cmd device_state state " + discoveredId)
        if (!commandResult.startsWith("exit=0")) return "系统拒绝切换屏幕模式：" + commandResult

        var lastDeviceState = "尚未读取"
        var lastDisplays = "尚未读取"
        var lastDisplayMap = emptyMap<Int, String>()
        repeat(14) {
            Thread.sleep(350L)
            val stateResult = bridge.execute("cmd device_state print-state")
            lastDeviceState = stateResult
            val currentId = Regex("identifier=(\\d+)").find(stateResult)?.groupValues?.get(1)
                ?: stateResult.substringAfter('\n', "").trim().lineSequence().firstOrNull()?.trim()
            lastDisplays = runCatching { bridge.getDisplayStateSnapshot() }
                .getOrElse { "DisplayManager 读取失败：" + it.javaClass.simpleName + ": " + it.message }
            lastDisplayMap = Regex("Display id=(\\d+), name=.*?, state=([A-Z_]+)")
                .findAll(lastDisplays)
                .associate { it.groupValues[1].toInt() to it.groupValues[2] }

            val inner = lastDisplayMap[INNER_DISPLAY_ID]
            val outer = lastDisplayMap[OUTER_DISPLAY_ID]
            if (currentId == discoveredId.toString() && inner == selected.inner && outer == selected.outer) {
                return "已确认：" + selected.label + "模式。\\n" +
                    "DeviceState=" + selected.name + "(" + discoveredId + ")；Display 0=" + inner + "，Display 1=" + outer + "。\\n" +
                    "镜像服务未启动、未停止，也未重连。"
            }
        }

        return "未能确认" + selected.label + "模式，不能仅凭 DeviceState 编号报告成功。\\n" +
            "目标：DeviceState=" + selected.name + "(" + discoveredId + ")，Display 0=" + selected.inner + "，Display 1=" + selected.outer + "\\n" +
            "当前 DeviceState：" + lastDeviceState + "\\n" +
            "当前逻辑显示器：\\n" + lastDisplays + "\\n" +
            "请在软件内读取并分享完整诊断报告。"
    }

    private fun finishWith(message: String, success: Boolean) {
        if (completed) return
        completed = true
        if (::status.isInitialized) status.text = message
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        if (success) mainHandler.postDelayed({ if (!isFinishing) finish() }, 1800L)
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
        private const val USER_SERVICE_VERSION = 34
        private const val INNER_DISPLAY_ID = 0
        private const val OUTER_DISPLAY_ID = 1
    }
}
