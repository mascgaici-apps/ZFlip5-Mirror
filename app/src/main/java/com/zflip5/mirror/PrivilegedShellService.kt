package com.zflip5.mirror

import android.os.Process
import java.util.concurrent.TimeUnit

/** Read-only Shizuku UserService command bridge for the first privilege phase. */
class PrivilegedShellService : IPrivilegedShell.Stub() {
    override fun getUid(): Int = Process.myUid()

    override fun execute(command: String): String {
        if (!isAllowedReadOnlyCommand(command)) {
            return "拒绝执行：当前阶段只允许读取显示参数和设备状态。"
        }
        return try {
            val child = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            if (!child.waitFor(8, TimeUnit.SECONDS)) {
                child.destroyForcibly()
                return "命令超时：$command"
            }
            val output = child.inputStream.bufferedReader().use { it.readText() }.trim()
            "exit=${child.exitValue()}\n$output"
        } catch (t: Throwable) {
            "执行失败：${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun isAllowedReadOnlyCommand(command: String): Boolean =
        command.matches(Regex("""wm (size|density) -d [0-9]+""")) ||
            command == "cmd device_state print-state" ||
            command == "cmd device_state print-states" ||
            command == "id"
}