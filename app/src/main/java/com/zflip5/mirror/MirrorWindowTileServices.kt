package com.zflip5.mirror

import android.content.ComponentName
import android.content.pm.PackageManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import rikka.shizuku.Shizuku

/** Cover OS discovers these standard Android Quick Settings tiles. */
abstract class MirrorWindowTileService : TileService() {
    protected enum class Command { LOCK, UNLOCK, RESET }
    protected abstract val command: Command
    private var remote: IPrivilegedShell? = null
    private var bindingRequested = false
    private var commandPending = false

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(true)
            .tag("zflip5-mirror-shell-v1")
            .processNameSuffix("display_control")
            .version(35)
    }

    private val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: android.os.IBinder) {
            bindingRequested = false
            remote = IPrivilegedShell.Stub.asInterface(service)
            if (commandPending) executePendingCommand()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            bindingRequested = false
        }
    }

    override fun onClick() {
        super.onClick()
        if (!Shizuku.pingBinder()) {
            showMessage("Shizuku 尚未运行，请先打开 ZFlip5-Mirror")
            return
        }
        if (runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED) !=
            PackageManager.PERMISSION_GRANTED
        ) {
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
        } catch (_: Throwable) {
            bindingRequested = false
            commandPending = false
            showMessage("连接镜像控制服务失败")
        }
    }

    private fun executePendingCommand() {
        val bridge = remote ?: return
        commandPending = false
        val success = runCatching {
            when (command) {
                Command.LOCK -> bridge.hasActiveMirror() && bridge.setMirrorWindowLocked(true)
                Command.UNLOCK -> bridge.hasActiveMirror() && bridge.setMirrorWindowLocked(false)
                Command.RESET -> bridge.resetMirrorTransform()
            }
        }.getOrDefault(false)

        if (success && command == Command.RESET) {
            getSharedPreferences("mirror_transform", MODE_PRIVATE).edit().clear().apply()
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
            showMessage("当前没有可控制的镜像窗口，或操作未成功")
        }
        releaseBinding()
    }

    private fun showMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun releaseBinding() {
        if (bindingRequested || remote != null) {
            runCatching { Shizuku.unbindUserService(args, connection, false) }
        }
        bindingRequested = false
        remote = null
    }

    override fun onDestroy() {
        commandPending = false
        releaseBinding()
        super.onDestroy()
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
