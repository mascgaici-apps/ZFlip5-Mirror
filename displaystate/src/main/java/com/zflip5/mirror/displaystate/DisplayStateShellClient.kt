package com.zflip5.mirror.displaystate

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Client for the isolated read-only display-state UserService.
 *
 * It uses Shizuku's supported UserService mechanism rather than the deprecated,
 * private Shizuku.newProcess shell API.
 */
class DisplayStateShellClient(
    context: Context,
    private val onConnectionChanged: (Boolean, String) -> Unit = { _, _ -> }
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val binding = AtomicBoolean(false)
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

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binding.set(false)
            if (!service.isBinderAlive || !service.pingBinder()) {
                remote = null
                onConnectionChanged(false, "显示状态诊断服务返回了无效 Binder。")
                return
            }

            val candidate = IDisplayStateShell.Stub.asInterface(service)
            val uid = runCatching { candidate.getUid() }.getOrElse {
                onConnectionChanged(false, "无法验证显示状态服务身份：${it.message}")
                return
            }
            if (uid != 2000 && uid != 0) {
                onConnectionChanged(false, "Shizuku 服务身份异常（UID=$uid），拒绝执行诊断。")
                return
            }

            remote = candidate
            onConnectionChanged(true, "独立显示状态诊断服务已连接（UID=$uid）。")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            binding.set(false)
            onConnectionChanged(false, "独立显示状态诊断服务已断开。")
        }
    }

    fun bind(): Boolean {
        if (remote != null || !binding.compareAndSet(false, true)) return remote != null
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            binding.set(false)
            onConnectionChanged(false, "Shizuku 服务未运行。")
            return false
        }
        val permission = runCatching { Shizuku.checkSelfPermission() }
            .getOrDefault(PackageManager.PERMISSION_DENIED)
        if (permission != PackageManager.PERMISSION_GRANTED) {
            binding.set(false)
            onConnectionChanged(false, "尚未授予本应用 Shizuku 权限。")
            return false
        }
        return try {
            Shizuku.bindUserService(args, connection)
            true
        } catch (t: Throwable) {
            binding.set(false)
            onConnectionChanged(false, "绑定独立显示状态服务失败：${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    fun inspect(callback: (Result<String>) -> Unit) {
        worker.execute {
            val service = remote
            if (service == null) {
                callback(Result.failure(IllegalStateException("显示状态诊断服务尚未连接。")))
                return@execute
            }
            callback(runCatching { service.inspectDeviceState() })
        }
    }

    override fun close() {
        remote = null
        binding.set(false)
        runCatching { Shizuku.unbindUserService(args, connection, true) }
        worker.shutdownNow()
    }

    companion object {
        private const val USER_SERVICE_VERSION = 1
    }
}
