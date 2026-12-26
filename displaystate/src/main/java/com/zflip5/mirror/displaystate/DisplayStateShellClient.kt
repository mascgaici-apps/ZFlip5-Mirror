package com.zflip5.mirror.displaystate

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Client for the isolated read-only display-state UserService.
 *
 * It uses Shizuku's supported UserService mechanism rather than the deprecated,
 * private Shizuku.newProcess shell API. A closed instance is terminal: callers
 * must create a new client instead of attempting to reuse a shut-down executor.
 */
class DisplayStateShellClient(
    context: Context,
    private val onConnectionChanged: (Boolean, String) -> Unit = { _, _ -> }
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val binding = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "display-state-inspector").apply { isDaemon = true }
    }

    @Volatile
    private var remote: IDisplayStateShell? = null

    private val args by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(appContext, DisplayStateShellService::class.java)
        )
            .daemon(true)
            .tag("zflip5-display-state-readonly-v1")
            .processNameSuffix("display_state")
            .version(USER_SERVICE_VERSION)
    }

    private fun notifyConnection(connected: Boolean, message: String) {
        runCatching { onConnectionChanged(connected, message) }
    }

    private fun rejectConnection(message: String) {
        remote = null
        binding.set(false)
        runCatching { Shizuku.unbindUserService(args, connection, true) }
        notifyConnection(false, message)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binding.set(false)
            if (closed.get()) {
                remote = null
                runCatching { Shizuku.unbindUserService(args, this, true) }
                return
            }
            if (!service.isBinderAlive || !service.pingBinder()) {
                rejectConnection("显示状态诊断服务返回了无效 Binder。")
                return
            }

            val candidate = IDisplayStateShell.Stub.asInterface(service)
            val uid = runCatching { candidate.getUid() }.getOrElse {
                rejectConnection("无法验证显示状态服务身份：${it.javaClass.simpleName}: ${it.message}")
                return
            }
            if (uid != 2000 && uid != 0) {
                rejectConnection("Shizuku 服务身份异常（UID=$uid），拒绝执行诊断。")
                return
            }

            remote = candidate
            notifyConnection(true, "独立显示状态诊断服务已连接（UID=$uid）。")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            binding.set(false)
            notifyConnection(false, "独立显示状态诊断服务已断开。")
        }

        override fun onBindingDied(name: ComponentName) {
            remote = null
            binding.set(false)
            runCatching { Shizuku.unbindUserService(args, this, true) }
            notifyConnection(false, "独立显示状态服务绑定已失效，请重新创建诊断连接。")
        }

        override fun onNullBinding(name: ComponentName) {
            rejectConnection("Shizuku 返回空的显示状态服务绑定。")
        }
    }

    fun bind(): Boolean {
        if (closed.get()) {
            notifyConnection(false, "该诊断客户端已关闭，请重新创建客户端。")
            return false
        }
        if (remote != null) return true
        if (!binding.compareAndSet(false, true)) return false

        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            binding.set(false)
            notifyConnection(false, "Shizuku 服务未运行。")
            return false
        }
        val permission = runCatching { Shizuku.checkSelfPermission() }
            .getOrDefault(PackageManager.PERMISSION_DENIED)
        if (permission != PackageManager.PERMISSION_GRANTED) {
            binding.set(false)
            notifyConnection(false, "尚未授予本应用 Shizuku 权限。")
            return false
        }
        return try {
            Shizuku.bindUserService(args, connection)
            true
        } catch (t: Throwable) {
            binding.set(false)
            notifyConnection(false, "绑定独立显示状态服务失败：${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    fun inspect(callback: (Result<String>) -> Unit) {
        if (closed.get()) {
            runCatching { callback(Result.failure(IllegalStateException("显示状态诊断客户端已关闭。"))) }
            return
        }
        try {
            worker.execute {
                val service = remote
                val result = if (service == null || closed.get()) {
                    Result.failure(IllegalStateException("显示状态诊断服务尚未连接。"))
                } else {
                    runCatching {
                        if (!service.asBinder().isBinderAlive || !service.asBinder().pingBinder()) {
                            throw IllegalStateException("显示状态诊断 Binder 已失效。")
                        }
                        service.inspectDeviceState()
                    }
                }
                runCatching { callback(result) }
            }
        } catch (_: RejectedExecutionException) {
            runCatching { callback(Result.failure(IllegalStateException("显示状态诊断客户端已关闭。"))) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        remote = null
        binding.set(false)
        runCatching { Shizuku.unbindUserService(args, connection, true) }
        worker.shutdownNow()
    }

    companion object {
        private const val USER_SERVICE_VERSION = 1
    }
}
