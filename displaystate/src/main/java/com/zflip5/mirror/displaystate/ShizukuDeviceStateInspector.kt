package com.zflip5.mirror.displaystate

import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Read-only shell inspector, separate from the mirror UserService.
 *
 * This class deliberately exposes no state-changing command. It is safe to use for
 * diagnostics without acquiring ownership of the device-state override used by mirroring.
 */
class ShizukuDeviceStateInspector {
    fun inspect(): DeviceStateShellReport {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            return unavailable("Shizuku 服务未运行。")
        }
        if (runCatching { Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED }
                .getOrDefault(true)) {
            return unavailable("尚未授予本应用 Shizuku 权限。")
        }

        val current = runReadOnly("cmd device_state state")
        val supported = runReadOnly("cmd device_state print-states")
        val displays = runReadOnly("dumpsys display")

        val failures = listOf(current, supported, displays)
            .filterNot { it.startsWith("exit=0\n") }
        return DeviceStateShellReport(
            available = failures.isEmpty(),
            currentStateOutput = current,
            supportedStatesOutput = supported,
            displayDump = displays,
            error = failures.takeIf { it.isNotEmpty() }?.joinToString("\n")
        )
    }

    private fun runReadOnly(command: String): String = try {
        val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).use { input ->
                    input.lineSequence().forEach { output.appendLine(it) }
                }
            }
        }.apply { isDaemon = true; start() }

        if (!process.waitFor(8, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(500)
            "exit=124\n命令超时：$command"
        } else {
            reader.join(1000)
            "exit=${process.exitValue()}\n${output.toString().trim()}"
        }
    } catch (t: Throwable) {
        "exit=125\n${t.javaClass.simpleName}: ${t.message}"
    }

    private fun unavailable(reason: String) = DeviceStateShellReport(
        available = false,
        currentStateOutput = "",
        supportedStatesOutput = "",
        displayDump = "",
        error = reason
    )
}
