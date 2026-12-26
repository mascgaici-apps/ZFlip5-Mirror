package com.zflip5.mirror

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import rikka.shizuku.Shizuku

/** Cover OS discovers these standard Android Quick Settings tiles. */
abstract class MirrorWindowTileService : TileService() {
    protected enum class Command { LOCK, UNLOCK, RESET }
    protected abstract val command: Command

    private val mainHandler: Handler = Handler(Looper.getMainLooper())
    private var remote: IPrivilegedShell? = null
    private var bindingRequested = false
    private var commandPending = false
    private var destroyed = false

    private val args: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(true)
            .tag("zflip5-mirror-shell-v1")
            .processNameSuffix("display_control")
            .version(35)
    }

    private val bindTimeout: Runnable = Runnable {
        if (bindingRequested && commandPending && !destroyed) {
            Log.e(TAG, "Tile service bind timed out: $command")
            commandPending = false
            bindingRequested = false
            showMessage("连接镜像控制服务超时，请先打开主应用")
            runCatching { Shizuku.unbindUserService(args, connection, false) }
        }
    }

    private val connection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            mainHandler.removeCallbacks(bindTimeout)
            bindingRequested = false
            remote = runCatching { IPrivilegedShell.Stub.asInterface(service) }
                .onFailure { Log.e(TAG, "Cannot create tile binder interface", it) }
                .getOrNull()
            if (destroyed) {
                releaseBinding()
                return
            }
            if (commandPending) executePendingCommand()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            mainHandler.removeCallbacks(bindTimeout)
            remote = null
            bindingRequested = false
            if (commandPending) {
                commandPending = false
                showMessage("镜像控制服务已断开，请重试")
            }
        }

        override fun onBindingDied(name: ComponentName) {
            mainHandler.removeCallbacks(bindTimeout)
            remote = null
            bindingRequested = false
            commandPending = false
            Log.e(TAG, "Tile service binding died: $command")
            showMessage("镜像控制服务已停止，请重新打开镜像后再试")
        }

        override fun onNullBinding(name: ComponentName) {
            mainHandler.removeCallbacks(bindTimeout)
            remote = null
            bindingRequested = false
            commandPending = false
            Log.e(TAG, "Tile service received null binding: $command")
            showMessage("镜像控制服务没有返回连接")
        }
    }

    override fun onClick() {
        super.onClick()
        if (destroyed) return
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            showMessage("Shizuku 尚未运行，请先打开 ZFlip5-Mirror")
            return
        }
        val permission = runCatching { Shizuku.checkSelfPermission() }
            .getOrDefault(PackageManager.PERMISSION_DENIED)
        if (permission != PackageManager.PERMISSION_GRANTED) {
            showMessage("请先在 ZFlip5-Mirror 主界面完成 Shizuku 授权")
            return
        }

        commandPending = true
        if (remote != null) {
            executePendingCommand()
            return
        }
        if (bindingRequested) return

        try {
            bindingRequested = true
            Shizuku.bindUserService(args, connection)
            mainHandler.removeCallbacks(bindTimeout)
            mainHandler.postDelayed(bindTimeout, BIND_TIMEOUT_MS)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to bind mirror control service for $command", t)
            bindingRequested = false
            commandPending = false
            mainHandler.removeCallbacks(bindTimeout)
            showMessage("连接镜像控制服务失败：${t.javaClass.simpleName}")
        }
    }

    private fun executePendingCommand() {
        val bridge = remote ?: return
        if (!commandPending || destroyed) return
        commandPending = false

        val result = runCatching {
            when (command) {
                Command.LOCK -> bridge.hasActiveMirror() && bridge.setMirrorWindowLocked(true)
                Command.UNLOCK -> bridge.hasActiveMirror() && bridge.setMirrorWindowLocked(false)
                Command.RESET -> bridge.resetMirrorTransform()
            }
        }
        val success = result.getOrDefault(false)
        result.exceptionOrNull()?.let { Log.e(TAG, "Tile command failed: $command", it) }

        if (success && command == Command.RESET) {
            runCatching { getSharedPreferences("mirror_transform", MODE_PRIVATE).edit().clear().apply() }
                .onFailure { Log.e(TAG, "Could not clear saved mirror transform", it) }
        }
        if (success) {
            qsTile?.state = if (command == Command.LOCK) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            qsTile?.updateTile()
            val message = when (command) {
                Command.LOCK -> "镜像窗口已固定；双指操作将传给内屏"
                Command.UNLOCK -> "已取消窗口固定"
                Command.RESET -> "镜像窗口已还原到初始位置和大小"
            }
            showMessage(message)
        } else {
            showMessage(
                if (result.isFailure) "磁贴执行异常，已记录错误；请检查主应用"
                else "当前没有可控制的镜像窗口，或操作未成功"
            )
        }
        releaseBinding()
    }

    private fun showMessage(message: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        } else {
            mainHandler.post {
                if (!destroyed) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun releaseBinding() {
        mainHandler.removeCallbacks(bindTimeout)
        if (bindingRequested || remote != null) {
            runCatching { Shizuku.unbindUserService(args, connection, false) }
                .onFailure { Log.w(TAG, "Unable to unbind tile service", it) }
        }
        bindingRequested = false
        remote = null
    }

    override fun onDestroy() {
        destroyed = true
        commandPending = false
        releaseBinding()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "MirrorWindowTile"
        const val BIND_TIMEOUT_MS = 8_000L
    }
}

class MirrorWindowLockTileService : MirrorWindowTileService() {
    override val command = Command.LOCK
}
class MirrorWindowUnlockTileService : MirrorWindowTileService() {
    override val command = Command.UNLOCK
}
class MirrorWindowResetTileService : MirrorWindowTileService() {
    override val command = Command.RESET
}
