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
            if (!child.waitFor(10, TimeUnit.SECONDS)) {
                child.destroyForcibly()
                return "exit=124\n命令超时：$command"
            }
            val output = child.inputStream.bufferedReader().use { it.readText() }.trim()
            "exit=${child.exitValue()}\n$output"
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
            command == "id"
}