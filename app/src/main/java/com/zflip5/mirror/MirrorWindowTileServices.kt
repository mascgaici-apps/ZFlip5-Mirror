package com.zflip5.mirror

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast

/**
 * Tiles send a private ordered broadcast to the already-running mirror Activity.
 * They deliberately do not bind/unbind the shared Shizuku UserService.
 */
abstract class MirrorWindowTileService : TileService() {
    protected enum class Command(val wireValue: String) {
        LOCK("lock"), UNLOCK("unlock"), RESET("reset")
    }

    protected abstract val command: Command

    private val mainHandler = Handler(Looper.getMainLooper())
    private var commandPending = false
    private var destroyed = false

    override fun onClick() {
        super.onClick()
        if (destroyed || commandPending) return
        commandPending = true

        val request = Intent(CoverMirrorActivity.ACTION_TILE_CONTROL)
            .setPackage(packageName)
            .putExtra(CoverMirrorActivity.EXTRA_TILE_COMMAND, command.wireValue)

        try {
            sendOrderedBroadcast(
                request,
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (destroyed) return
                        commandPending = false
                        val success = resultCode == Activity.RESULT_OK
                        val message = resultData ?: if (success) "镜像控制命令已执行" else "镜像窗口未响应，请确认镜像仍在运行"
                        if (success) {
                            qsTile?.state = if (command == Command.LOCK) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                            qsTile?.updateTile()
                        }
                        Toast.makeText(this@MirrorWindowTileService, message, Toast.LENGTH_SHORT).show()
                        Log.i(TAG, "Tile command=$command success=$success result=$message")
                    }
                },
                mainHandler,
                Activity.RESULT_CANCELED,
                "镜像控制窗口未响应，请先保持镜像窗口运行",
                null
            )
        } catch (t: Throwable) {
            commandPending = false
            Log.e(TAG, "Unable to send in-app mirror control command: $command", t)
            Toast.makeText(this, "发送控制命令失败：${t.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        destroyed = true
        commandPending = false
        super.onDestroy()
    }

    private companion object {
        const val TAG = "MirrorWindowTile"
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
