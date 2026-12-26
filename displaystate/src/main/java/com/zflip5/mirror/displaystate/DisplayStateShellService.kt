package com.zflip5.mirror.displaystate

import android.content.Context
import android.os.Process
import java.util.concurrent.TimeUnit

/**
 * Shizuku UserService dedicated to display-state diagnostics.
 *
 * This service has no state-changing method and accepts no caller-provided command.
 * It cannot start/stop mirroring, modify SurfaceControl, or change device-state overrides.
 */
class DisplayStateShellService : IDisplayStateShell.Stub {
    constructor() : super()
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    override fun getUid(): Int = Process.myUid()

    override fun inspectDeviceState(): String {
        if (Process.myUid() != 2000 && Process.myUid() != 0) {
            return "error: expected Shizuku shell uid 2000, actual uid=${Process.myUid()}"
        }

        val model = runReadOnly("/system/bin/getprop", "ro.product.model")
        val android = runReadOnly("/system/bin/getprop", "ro.build.version.release")
        val oneUi = runReadOnly("/system/bin/getprop", "ro.build.version.oneui")
        val current = runReadOnly("/system/bin/cmd", "device_state", "state")
        val supported = runReadOnly("/system/bin/cmd", "device_state", "print-states")
        val display = runReadOnly("/system/bin/dumpsys", "display")

        return buildString {
            appendLine("uid=${Process.myUid()}")
            appendLine("model=${model.output}")
            appendLine("android=${android.output}")
            appendLine("oneui=${oneUi.output}")
            appendLine("[current-device-state]")
            appendLine(current.output)
            appendLine("[supported-device-states]")
            appendLine(supported.output)
            appendLine("[display-service]")
            appendLine(display.output)
            val failures = listOf(model, android, oneUi, current, supported, display)
                .filter { it.exitCode != 0 }
            if (failures.isNotEmpty()) {
                appendLine("[read-errors]")
                failures.forEach { appendLine(it.error.ifBlank { "exit=${it.exitCode}" }) }
            }
        }.take(MAX_REPORT_CHARS)
    }

    private fun runReadOnly(vararg args: String): CommandResult {
        return try {
            val process = ProcessBuilder(*args).redirectErrorStream(false).start()
            val stdout = StringBuilder()
            val stderr = StringBuilder()
            val outThread = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { reader ->
                        val buffer = CharArray(4096)
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            synchronized(stdout) {
                                if (stdout.length < MAX_COMMAND_CHARS) {
                                    stdout.append(buffer, 0, minOf(count, MAX_COMMAND_CHARS - stdout.length))
                                }
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val errThread = Thread {
                runCatching {
                    process.errorStream.bufferedReader().use { reader ->
                        val buffer = CharArray(2048)
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            synchronized(stderr) {
                                if (stderr.length < MAX_COMMAND_CHARS) {
                                    stderr.append(buffer, 0, minOf(count, MAX_COMMAND_CHARS - stderr.length))
                                }
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                outThread.join(300)
                errThread.join(300)
                return CommandResult(124, stdout.toString(), "timeout")
            }
            outThread.join(500)
            errThread.join(500)
            CommandResult(
                process.exitValue(),
                stdout.toString().trim(),
                stderr.toString().trim()
            )
        } catch (t: Throwable) {
            CommandResult(125, "", "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private data class CommandResult(
        val exitCode: Int,
        val output: String,
        val error: String
    )

    companion object {
        private const val COMMAND_TIMEOUT_SECONDS = 5L
        private const val MAX_COMMAND_CHARS = 24_000
        private const val MAX_REPORT_CHARS = 72_000
    }
}
