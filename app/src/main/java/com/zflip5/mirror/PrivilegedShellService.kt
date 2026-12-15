package com.zflip5.mirror

import android.os.Process
import java.util.concurrent.TimeUnit

/** Shizuku UserService command bridge. Device-state writes are restricted to validated numeric IDs/reset. */
class PrivilegedShellService : IPrivilegedShell.Stub() {
    override fun getUid(): Int = Process.myUid()

    override fun execute(command: String): String {
        if (!isAllowedCommand(command)) {
            return "拒绝执行：命令不在显示状态引擎白名单中。"
        }
        return try {
            val child = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            // Drain output concurrently: dumpsys can fill the pipe buffer before the process exits.
            val output = StringBuilder()
            val reader = Thread {
                runCatching {
                    child.inputStream.bufferedReader().use { output.append(it.readText()) }
                }
            }.apply {
                isDaemon = true
                start()
            }
            if (!child.waitFor(10, TimeUnit.SECONDS)) {
                child.destroyForcibly()
                reader.join(500)
                return "exit=124\n命令超时：$command\n$output"
            }
            reader.join(1500)
            "exit=${child.exitValue()}\n${output.toString().trim()}"
        } catch (t: Throwable) {
            "exit=125\n执行失败：${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun isAllowedCommand(command: String): Boolean =
        command.matches(Regex("""wm (size|density) -d [0-9]+""")) ||
            command == "cmd device_state print-state" ||
            command == "cmd device_state print-states" ||
            command == "cmd device_state state" ||
            command.matches(Regex("""cmd device_state state [0-9]+""")) ||
            command == "cmd device_state state reset" ||
            command == "dumpsys display" ||
            command == "dumpsys window displays" ||
            command == "dumpsys SurfaceFlinger --display-id" ||
            command == "dumpsys input" ||
            command == "dumpsys device_state" ||
            command == "dumpsys usb" ||
            command == "dumpsys SurfaceFlinger --list" ||
            command == "cmd display help" ||
            command == "screenrecord --help" ||
            command == "screencap -h" ||
            command in setOf(
                "cmd package check-permission android.permission.READ_FRAME_BUFFER com.android.shell",
                "cmd package check-permission android.permission.CAPTURE_VIDEO_OUTPUT com.android.shell",
                "cmd package check-permission android.permission.ADD_MIRROR_DISPLAY com.android.shell",
                "cmd package check-permission android.permission.ACCESS_SURFACE_FLINGER com.android.shell",
                "cmd package check-permission android.permission.MANAGE_DISPLAYS com.android.shell",
                "cmd package check-permission android.permission.MONITOR_INPUT com.android.shell",
                "cmd package check-permission android.permission.INJECT_EVENTS com.android.shell",
                "cmd package check-permission android.permission.CONTROL_DEVICE_STATE com.android.shell"
            ) ||
            command.matches(Regex("""service call SurfaceFlinger 1044 i64 [012]( i64 [0-9]+){0,2}""")) ||
            command == "id"
}