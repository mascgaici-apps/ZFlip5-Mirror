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
            "当前系统默认 HOME 解析结果（只读）",
            "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME",
            null,
            20
        )
        appendCommand(
            out,
            "系统 Secondary HOME 解析结果（只读）",
            "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME",
            null,
            20
        )
        appendCommand(
            out,
            "三星 One UI Home 包信息（只读）",
            "dumpsys package com.sec.android.app.launcher",
            Regex("(?i)(Package \\[|Activity|android.intent.action.MAIN|android.intent.category.HOME|exported=|enabled=|resizeable|taskAffinity|launchMode|permission)"),
            80
        )
        appendCommand(
            out,
            "SystemUI 外屏 HOME / Cover Service 组件（只读）",
            "dumpsys package com.android.systemui",
            Regex("(?i)(SubHomeActivity|SubScreenFallback|SysUICoverService|SECONDARY_HOME|BIND_COVER_SERVICE|sublauncher|CoverService|Package \\[|Activity|Service|Receiver|permission)"),
            160
        )
        appendCommand(
            out,
            "Secondary HOME 所有候选 Activity（只读）",
            "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME",
            null,
            60
        )
        appendCommand(
            out,
            "设备折叠状态与 DeviceState（只读）",
            "dumpsys device_state",
            Regex("(?i)(identifier=|name=|state=|CLOSED|OPENED|TENT|HALF_OPENED|CONCURRENT|baseState|committed|supported|fold|hinge)"),
            100
        )
        // DeviceState shell interface: inventory and current values only.
        // No state override is issued in this diagnostic build.
        appendCommand(
            out,
            "DeviceState 支持状态清单（只读）",
            "cmd device_state print-states",
            null,
            80
        )
        appendCommand(
            out,
            "DeviceState 当前覆盖状态（只读）",
            "cmd device_state state",
            null,
            40
        )
        appendCommand(
            out,
            "DeviceState 当前基础状态（只读）",
            "cmd device_state base-state",
            null,
            40
        )
        appendCommand(
            out,
            "DeviceState shell 命令帮助（只读）",
            "cmd device_state help",
            null,
            100
        )
        appendCommand(
            out,
            "Activity Manager shell 命令帮助（任务迁移能力核验，只读）",
            "am help",
            Regex("(?i)(task|stack|display|move|focus|start|resize|windowing)"),
            100
        )
        appendCommand(
            out,
            "三星 Flip 外屏电源策略（只读）",
            "dumpsys power",
            Regex("(?i)(SEC_FEATURE_FLIP_COVER_DISPLAY|SEC_FEATURE_FOLD_COVER_DISPLAY|mIsCoverClosed|mCoverType|mWakefulness|mWakefulnessRaw|mDisplayReady|mInteractive|mLidOpen|cover|doze|display)"),
            120
        )
        appendCommand(
            out,
            "cmd statusbar help（系统状态栏命令能力，只读）",
            "cmd statusbar help",
            null,
            100
        )
        appendCommand(
            out,
            "cmd window help（显示尺寸/密度命令能力）",
            "cmd window help",
            Regex("(?i)(size|density|reset|scaling|display_id|display id)"),
            40
        )
        appendCommand(
            out,
            "wm help（检查 wm 命令是否支持显示器选择器，只读）",
            "wm help",
            Regex("(?i)(size|density|DISPLAY_ID|display_id|scaling)"),
            60
        )
        // Query the modern WindowManager shell interface separately from the legacy wm client.
        // Some Android builds accept -d for queries but route writes to the default display.
        for (displayId in 0..7) {
            appendCommand(
                out,
                "cmd window size -d $displayId（现代接口只读查询）",
                "cmd window size -d $displayId",
                Regex("(?i)(physical size|override size|error|exception|usage)"),
                20
            )
            appendCommand(
                out,
                "cmd window density -d $displayId（现代接口只读查询）",
                "cmd window density -d $displayId",
                Regex("(?i)(physical density|override density|error|exception|usage)"),
                20
            )
        }
        // Legacy wm client queries retained for comparison; no size or density values are supplied.
        for (displayId in 0..7) {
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
            "SubHomeActivity 任务可见性与生命周期（只读）",
            "dumpsys activity activities | grep -E -C 4 'SubHomeActivity|SubScreenFallback|com.android.systemui'",
            null,
            120
        )
        appendCommand(
            out,
            "SurfaceFlinger 外屏物理显示与图层（只读）",
            "dumpsys SurfaceFlinger",
            Regex("(?i)(HWC display|physicalPort|port=|activeMode|Display [0-9]|SubHomeActivity|SubScreenFallback|SysUICoverService|powerMode)"),
            100
        )
        appendCommand(
            out,
            "dumpsys activity activities（任务/Activity 与 Display 关联）",
            "dumpsys activity activities",
            Regex("(?i)(mResumedActivity|topResumedActivity|Task\\{|displayId|mDisplayId|mTaskId|mRootTaskId|Display #|com\\.sec\\.android\\.app\\.launcher|com\\.android\\.systemui|HOME)"),
            100
        )
        appendCommand(
            out,
            "dumpsys window displays（窗口与显示器关联）",
            "dumpsys window displays",
            Regex("(?i)(Display:|mDisplayId|mCurrentFocus|mFocusedApp|mBaseDisplayInfo|mDisplayInfo|mCurrentDisplayRect|displayId|Window\\{|com\\.sec\\.android\\.app\\.launcher|com\\.android\\.systemui|shouldShowSystemDecors|supportsSystemDecorations|SystemDecor|mHasStatusBar|mHasNavigationBar|mDisplayPolicy|mImeInputTarget)"),
            100
        )
        appendCommand(
            out,
            "dumpsys window policy（系统栏/窗口策略，只读）",
            "dumpsys window policy",
            Regex("(?i)(display|statusbar|navigationbar|notification|keyguard|system decor|systemdecor|mDisplayId|mHasStatusBar|mHasNavigationBar)"),
            100
        )
        appendCommand(
            out,
            "dumpsys statusbar（状态栏/通知面板服务状态，只读）",
            "dumpsys statusbar",
            Regex("(?i)(display|notification|shade|panel|expanded|statusbar|keyguard|barState|mState|mDisplayId|mCurrentUser)"),
            100
        )
        appendCommand(
            out,
            "dumpsys display（系统显示设备状态）",
            "dumpsys display",
            Regex("(?i)(DisplayDeviceInfo|mDisplayInfo|mDisplayId|mState|mFlags|mName|mDisplayAddress|logicalDisplay|mDisplayState|mScreenState|mActualState|mPendingState|mDisplayPolicy|mIsEnabled|mHasContent|DOZE|powerMode)"),
            100
        )
        appendCommand(
            out,
            "dumpsys input（触摸设备与显示关联，只读）",
            "dumpsys input",
            Regex("(?i)(Display Id|displayId|Viewport|Touch|Device:\\s|Surface|orientation|logicalFrame|physicalFrame)"),
            100
        )
        return out.toString().take(48000)
    }

    override fun collectTaskInventory(): String {
        return runShell("am stack list; dumpsys activity activities | grep -E -C 5 'TaskProbeActivity|com\\.zflip5\\.mirror|mResumedActivity|topResumedActivity'; dumpsys window windows | grep -E -C 3 'TaskProbeActivity|com\\.zflip5\\.mirror|mCurrentFocus|mFocusedApp'; cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME", 12).take(18000)
    }

    override fun moveOwnTaskToDisplay(taskId: Int, displayId: Int): String {
        if (taskId <= 0 || displayId !in 1..7) return "拒绝迁移：Task/Display ID 无效。"
        val dump = runShell("dumpsys activity activities | grep -E -B 3 -A 6 TaskProbeActivity", 8)
        if (!Regex("Task\\{[^\\n]*#" + taskId + "\\b").containsMatchIn(dump) || !dump.contains("TaskProbeActivity")) return "拒绝迁移：未确认本应用独立 TaskProbeActivity，未执行。"
        val size = runShell("cmd window size -d " + displayId, 5)
        if (!Regex("(?i)(physical|override) size:\\s*[1-9][0-9]*x[1-9][0-9]*").containsMatchIn(size)) return "拒绝迁移：目标 Display 尺寸预检失败。\\n" + size
        val line = Regex("Task\\{[^\\n]*#" + taskId + "\\b[^\\n]*").find(dump)?.value ?: ""
        val rootId = Regex("rootTaskId=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: taskId
        val moved = runShell("am display move-stack " + rootId + " " + displayId, 8)
        Thread.sleep(900)
        val after = runShell("dumpsys activity activities | grep -E -C 6 'TaskProbeActivity|com\\.zflip5\\.mirror|mResumedActivity'", 8)
        return "仅操作独立测试任务。Task=" + taskId + " RootTask=" + rootId + " Display=" + displayId + "\\n命令：\\n" + moved + "\\n迁移后：\\n" + after + "\\n请在外屏确认可见性和触摸；命令成功不等于验证通过。"
    }

    override fun requestConcurrentStateWithWatchdog(seconds: Int): String {
        val bounded = seconds.coerceIn(15, 60)
        val states = runShell("cmd device_state print-states", 5)
        val match = Regex("identifier=(\\d+), name='CONCURRENT_INNER_DEFAULT'").find(states) ?: return "未找到 CONCURRENT_INNER_DEFAULT；未修改状态。\\n" + states
        val stateId = match.groupValues[1].toInt()
        val watchdog = runShell("nohup sh -c 'sleep " + bounded + "; cmd device_state state reset' >/dev/null 2>&1 </dev/null & echo watchdog_scheduled", 3)
        if (!watchdog.contains("watchdog_scheduled")) return "看门狗未确认启动；未请求状态。\\n" + watchdog
        val result = runShell("cmd device_state state " + stateId, 5)
        if (result.contains("Error:") || result.contains("Exception")) return "请求失败，尝试恢复：\\n" + result + "\\n" + runShell("cmd device_state state reset", 5)
        return "已请求 CONCURRENT_INNER_DEFAULT ID=" + stateId + "；约 " + bounded + " 秒后自动 reset。\\n" + result + "\\n这只测试设备状态，不保证桌面/SystemUI 路由。"
    }

    override fun restoreDeviceState(): String = runShell("cmd device_state state reset", 5)

    private fun runShell(command: String, timeoutSeconds: Long): String {
        var process: Process? = null
        return try {
            process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            val completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                val partial = runCatching { process.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
                return "命令超时：" + command + "\n" + partial
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            "exit=" + process.exitValue() + "\\n" + output
        } catch (error: Throwable) {
            process?.destroyForcibly()
            "命令异常：" + error.javaClass.simpleName + ": " + (error.message ?: "无详细信息")
        }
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
