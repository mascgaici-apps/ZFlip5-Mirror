package com.zflip5.mirror.shizuku

import android.system.Os
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

class ReadOnlyDiagnosticsService : IReadOnlyDiagnostics.Stub() {
    override fun destroy() {
        System.exit(0)
    }

    override fun collectReadOnlyDiagnostics(): String {
        val out = StringBuilder()
        out.append("Shizuku UserService UID: ").append(runCatching { Os.getuid() }.getOrDefault(-1)).append('\n')
        out.append("采集说明：固定只读查询；不会执行任何系统修改命令。\n")
        appendCommand(out, "cmd activity help", "cmd activity help", null, 120)
        appendCommand(
            out,
            "cmd window help（显示尺寸/密度命令能力）",
            "cmd window help",
            Regex("(?i)(size|density|reset|scaling|display_id|display id)"),
            40
        )
        // Fixed read-only queries; no size or density values are ever supplied.
        for (displayId in 0..3) {
            appendCommand(
                out,
                "wm size -d $displayId（只读查询）",
                "wm size -d $displayId",
                Regex("(?i)(physical size|override size|error|exception)"),
                20
            )
            appendCommand(
                out,
                "wm density -d $displayId（只读查询）",
                "wm density -d $displayId",
                Regex("(?i)(physical density|override density|error|exception)"),
                20
            )
        }
        appendCommand(
            out,
            "dumpsys activity activities（任务/Activity 与 Display 关联）",
            "dumpsys activity activities",
            Regex("(?i)(mResumedActivity|topResumedActivity|Task\\{|displayId|mDisplayId|mTaskId|mRootTaskId|Display #)"),
            100
        )
        appendCommand(
            out,
            "dumpsys window displays（窗口与显示器关联）",
            "dumpsys window displays",
            Regex("(?i)(Display:|mDisplayId|mCurrentFocus|mFocusedApp|mBaseDisplayInfo|mDisplayInfo|mCurrentDisplayRect|displayId)"),
            100
        )
        appendCommand(
            out,
            "dumpsys display（系统显示设备状态）",
            "dumpsys display",
            Regex("(?i)(DisplayDeviceInfo|mDisplayInfo|mDisplayId|mState|mFlags|mName|mDisplayAddress|logicalDisplay)"),
            100
        )
        return out.toString().take(24000)
    }

    private fun appendCommand(
        target: StringBuilder,
        label: String,
        command: String,
        filter: Regex?,
        maxLines: Int
    ) {
        target.append("\n=== ").append(label).append(" ===\n")
        var process: Process? = null
        try {
            process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            val lines = ArrayList<String>()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (filter == null || filter.containsMatchIn(line)) {
                        if (lines.size < maxLines) lines.add(line)
                    }
                }
            }
            val completed = process.waitFor(8, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                target.append("查询超时（已终止）。\n")
            } else {
                target.append("退出码：").append(process.exitValue()).append('\n')
            }
            if (lines.isEmpty()) target.append("无匹配输出（可能是该命令不受当前固件支持）。\n")
            else lines.forEach { target.append(it).append('\n') }
            if (lines.size >= maxLines) target.append("……输出已按行数截断。\n")
        } catch (error: Throwable) {
            target.append("执行失败：").append(error.javaClass.simpleName).append(": ")
                .append(error.message ?: "无详细信息").append('\n')
            process?.destroyForcibly()
        }
    }
}
