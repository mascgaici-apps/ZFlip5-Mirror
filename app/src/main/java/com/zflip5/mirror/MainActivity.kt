package com.zflip5.mirror

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.os.IBinder
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.hardware.display.DisplayManager
import rikka.shizuku.Shizuku

class MainActivity : Activity() {
    private lateinit var report: TextView
    private var privilegedShell: IPrivilegedShell? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(false)
            .tag("zflip5-mirror-shell-v1")
            .version(2)
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            privilegedShell = IPrivilegedShell.Stub.asInterface(service)
            runOnUiThread {
                report.text = DisplayInventory(this@MainActivity).buildReport() +
                    "\n\nShizuku UserService：已连接\n服务 UID：${runCatching { privilegedShell?.getUid() }.getOrNull()}"
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            privilegedShell = null
            runOnUiThread { report.append("\n\nShizuku UserService：连接已断开") }
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) bindPrivilegedService()
            else report.append("\n\nShizuku 权限未授予。")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(permissionListener)

        val refresh = Button(this).apply {
            text = "刷新设备与显示器信息"
            setOnClickListener { refreshReport() }
        }
        val connect = Button(this).apply {
            text = "连接 Shizuku / 请求授权"
            setOnClickListener { connectShizuku() }
        }
        val capture = Button(this).apply {
            text = "采集系统显示路由基线并保存快照"
            setOnClickListener { captureShellSnapshot() }
        }
        val unfold = Button(this).apply {
            text = "切换为系统展开状态（双屏点亮）"
            setOnClickListener { requestUnfoldedState() }
        }
        val mirror = Button(this).apply {
            text = "尝试物理屏幕镜像（第一屏 → 第二屏）"
            setOnClickListener { startPhysicalDisplayMirror() }
        }
        val stopMirror = Button(this).apply {
            text = "停止物理屏幕镜像"
            setOnClickListener { stopPhysicalDisplayMirror() }
        }
        val restore = Button(this).apply {
            text = "恢复进入前的设备状态"
            setOnClickListener { restorePreviousDeviceState() }
        }

        val touchForward = Button(this).apply {
            text = "配置/启停外屏触控映射"
            setOnClickListener {
                val component = ComponentName(this@MainActivity, CoverTouchForwarderService::class.java)
                val enabled = Settings.Secure.getString(
                    contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )?.split(':')?.any { ComponentName.unflattenFromString(it) == component } == true

                if (!enabled) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("先启用外屏触控服务")
                        .setMessage("请在无障碍设置中启用 Z Flip5 Mirror 服务。服务使用按逻辑显示器绑定的触控控制器，只注册面积较小的外屏；未开启映射模式时会把触摸交还系统。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("打开设置") { _, _ ->
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                        .show()
                } else {
                    val mirrorTarget = getSharedPreferences("physical_display_mirror", MODE_PRIVATE)
                        .getLong("target_display_id", Long.MIN_VALUE)
                    if (mirrorTarget == Long.MIN_VALUE) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("尚无镜像目标")
                            .setMessage("请先尝试建立物理屏幕镜像，并确认外屏确实显示了内屏画面，再开启触控映射。")
                            .setPositiveButton("知道了", null)
                            .show()
                    } else {
                        val prefs = getSharedPreferences("cover_touch", MODE_PRIVATE)
                        val active = !prefs.getBoolean("forwarding_active", false)
                        prefs.edit().putBoolean("forwarding_active", active).apply()
                        text = if (active) "停用外屏触控映射" else "启用外屏触控映射"
                        report.append("\n\n外屏触控映射：${if (active) "已开启（实验）" else "已停用"}。")
                    }
                }
            }
        }
        report = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(24, 16, 24, 24)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(12, 12, 12, 12)
            addView(refresh, LinearLayout.LayoutParams(-1, -2))
            addView(connect, LinearLayout.LayoutParams(-1, -2))
            addView(capture, LinearLayout.LayoutParams(-1, -2))
            addView(unfold, LinearLayout.LayoutParams(-1, -2))
            addView(mirror, LinearLayout.LayoutParams(-1, -2))
            addView(stopMirror, LinearLayout.LayoutParams(-1, -2))
            addView(touchForward, LinearLayout.LayoutParams(-1, -2))
            addView(restore, LinearLayout.LayoutParams(-1, -2))
            addView(report, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(ScrollView(this).apply { addView(content) })
        refreshReport()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        super.onDestroy()
    }

    private fun refreshReport() {
        report.text = DisplayInventory(this).buildReport() + "\n\n" + shizukuStatus()
    }

    private fun shizukuStatus(): String = buildString {
        appendLine("Shizuku 状态")
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        appendLine("服务端 Binder：${if (alive) "在线" else "未连接"}")
        if (alive) {
            val uid = runCatching { Shizuku.getUid() }.getOrNull()
            appendLine("服务端 UID：$uid (${when (uid) { 0 -> "Root"; 2000 -> "ADB Shell"; null -> "未知"; else -> "其他身份" }})")
            appendLine("应用授权：${if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) "已授权" else "未授权"}")
        } else {
            appendLine("请先启动 Shizuku；非 Root 设备可通过 Android 无线调试启动。")
        }
        appendLine("已保存显示快照：${DisplayOverrideSnapshot.load(this@MainActivity).size} 个显示器")
        appendLine("设备状态快照：${if (DeviceStateSnapshot.load(this@MainActivity) == null) "无待恢复状态" else "存在待恢复状态"}")
    }

    private fun connectShizuku() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            report.text = shizukuStatus() + "\n\n请先启动 Shizuku 服务。"
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(REQUEST_CODE)
        } else bindPrivilegedService()
    }

    private fun bindPrivilegedService() {
        runCatching {
            Shizuku.bindUserService(userServiceArgs, userServiceConnection)
        }.onFailure {
            report.append("\n\n连接 UserService 失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun captureShellSnapshot() {
        val shell = privilegedShell ?: return appendMessage("尚未连接特权 Shell。请先连接 Shizuku。")
        report.text = "正在读取 Shell 显示参数……"
        Thread {
            val displays = getSystemService(DisplayManager::class.java).displays
            val snapshots = displays.map { display ->
                val id = display.displayId
                DisplayOverrideSnapshot(id, shell.execute("wm size -d $id"), shell.execute("wm density -d $id"))
            }
            DisplayOverrideSnapshot.save(this, snapshots)
            val deviceStates = shell.execute("cmd device_state print-states")
            val currentState = shell.execute("cmd device_state state")
            val displayDump = shell.execute("dumpsys display")
            val surfaceFlinger = shell.execute("dumpsys SurfaceFlinger --display-id")
            val inputDump = shell.execute("dumpsys input")
            val deviceStateDump = shell.execute("dumpsys device_state")
            val usbDump = shell.execute("dumpsys usb")
            val displayShellHelp = shell.execute("cmd display help")
            val surfaceFlingerLayers = shell.execute("dumpsys SurfaceFlinger --list")
            val screenRecordHelp = shell.execute("screenrecord --help")
            val screenCapHelp = shell.execute("screencap -h")
            val mirrorPermissions = listOf(
                "android.permission.READ_FRAME_BUFFER",
                "android.permission.CAPTURE_VIDEO_OUTPUT",
                "android.permission.ADD_MIRROR_DISPLAY",
                "android.permission.ACCESS_SURFACE_FLINGER",
                "android.permission.MANAGE_DISPLAYS",
                "android.permission.MONITOR_INPUT",
                "android.permission.INJECT_EVENTS",
                "android.permission.CONTROL_DEVICE_STATE"
            ).associateWith { permission ->
                shell.execute("cmd package check-permission $permission com.android.shell")
            }
            runOnUiThread {
                report.text = buildString {
                    append(DisplayInventory(this@MainActivity).buildReport())
                    appendLine()
                    appendLine("Shizuku Shell 读取结果")
                    appendLine("执行身份 UID：${runCatching { shell.getUid() }.getOrNull()}")
                    snapshots.forEach { snapshot ->
                        appendLine()
                        appendLine("Display ${snapshot.displayId}")
                        appendLine("wm size：${snapshot.sizeOutput}")
                        appendLine("wm density：${snapshot.densityOutput}")
                        appendLine("恢复命令预览：")
                        snapshot.restoreCommands().forEach { appendLine("  $it") }
                    }
                    appendLine()
                    appendLine("支持的设备状态：")
                    appendLine(deviceStates)
                    appendLine("当前设备状态：")
                    appendLine(currentState)
                    appendLine()
                    appendLine("系统逻辑显示布局 / DisplayManager：")
                    appendLine(displayDump)
                    appendLine("SurfaceFlinger 物理显示器 ID：")
                    appendLine(surfaceFlinger)
                    appendLine("InputManager 触控设备与 Display viewport：")
                    appendLine(inputDump)
                    appendLine("DeviceStateManager 内部状态：")
                    appendLine(deviceStateDump)
                    appendLine("USB / Type-C 当前连接与角色：")
                    appendLine(usbDump)
                    appendLine("系统 cmd display 支持的命令：")
                    appendLine(displayShellHelp)
                    appendLine("SurfaceFlinger 合成层列表：")
                    appendLine(surfaceFlingerLayers)
                    appendLine("系统 screenrecord 支持的显示捕获参数：")
                    appendLine(screenRecordHelp)
                    appendLine("系统 screencap 支持的显示参数：")
                    appendLine(screenCapHelp)
                    appendLine("ADB Shell 原生镜像 / 触控所需权限探测：")
                    mirrorPermissions.forEach { (permission, result) ->
                        appendLine("$permission：$result")
                    }
                    appendLine()
                    appendLine("本次只读取并保存参数，没有修改显示设置。")
                }
            }
        }.start()
    }

    private fun requestUnfoldedState() {
        val shell = privilegedShell ?: return appendMessage("尚未连接特权 Shell。请先连接 Shizuku。")
        report.text = "正在读取设备支持状态并识别展开状态……"
        Thread {
            val statesOutput = shell.execute("cmd device_state print-states")
            val currentOutput = shell.execute("cmd device_state state")
            val supported = SupportedDeviceState.parse(statesOutput)
            val candidates = supported.filter { it.isUnfoldedCandidate }
            runOnUiThread {
                if (!statesOutput.startsWith("exit=0\n")) {
                    report.text = "读取设备状态失败，未执行切换。\n$statesOutput"
                    return@runOnUiThread
                }
                if (candidates.size != 1) {
                    report.text = buildString {
                        appendLine("没有找到唯一、可安全识别的展开状态，因此未执行切换。")
                        appendLine("检测到的状态列表：")
                        supported.forEach { appendLine("ID ${it.id}: ${it.name}") }
                        appendLine("请不要猜测状态编号；后续将补充三星状态名映射。")
                    }
                    return@runOnUiThread
                }
                val target = candidates.single()
                val snapshot = DeviceStateSnapshot.parse(currentOutput, target.id)
                if (!currentOutput.startsWith("exit=0\n") || snapshot.committedStateId == null) {
                    report.text = "无法可靠读取当前设备状态，未执行切换。\n$currentOutput"
                    return@runOnUiThread
                }
                DeviceStateSnapshot.save(this, snapshot)
                val result = shell.execute("cmd device_state state ${target.id}")
                Thread.sleep(1800)
                val after = shell.execute("cmd device_state state")
                val displayDump = shell.execute("dumpsys display")
                val windowDump = shell.execute("dumpsys window displays")
                val surfaceFlinger = shell.execute("dumpsys SurfaceFlinger --display-id")
                val inputDump = shell.execute("dumpsys input")
                val deviceStateDump = shell.execute("dumpsys device_state")
                val usbDump = shell.execute("dumpsys usb")
                val displayShellHelp = shell.execute("cmd display help")
                runOnUiThread {
                    report.text = buildString {
                        appendLine("展开状态切换结果")
                        appendLine("目标状态：${target.name} (ID ${target.id})")
                        appendLine("执行命令结果：")
                        appendLine(result)
                        appendLine("切换后系统状态：")
                        appendLine(after)
                        appendLine()
                        appendLine("切换后的 DisplayManager 实时枚举：")
                        appendLine(DisplayInventory(this@MainActivity).buildReport())
                        appendLine("系统 DisplayManager dumpsys：")
                        appendLine(displayDump)
                        appendLine("系统 WindowManager displays：")
                        appendLine(windowDump)
                        appendLine("SurfaceFlinger 物理显示器 ID：")
                        appendLine(surfaceFlinger)
                        appendLine("InputManager 触控设备与 Display viewport：")
                        appendLine(inputDump)
                        appendLine("DeviceStateManager 内部状态：")
                        appendLine(deviceStateDump)
                        appendLine("USB / Type-C 当前连接与角色：")
                        appendLine(usbDump)
                        appendLine("系统 cmd display 支持的命令：")
                        appendLine(displayShellHelp)
                        val committedAfter = Regex("""Committed state:.*?identifier=(\d+)""")
                            .find(after)?.groupValues?.get(1)?.toIntOrNull()
                        val applied = result.startsWith("exit=0\n") && committedAfter == target.id
                        if (applied) {
                            appendLine("系统已确认进入目标状态；原始状态快照保留，可随时恢复。")
                        } else {
                            appendLine("系统尚未确认进入目标状态；原始快照保留，请先恢复或检查权限。")
                        }
                        appendLine("请观察折叠机身是否仍保持折叠，以及内屏、外屏是否同时点亮。")
                        appendLine("若显示异常，点击“恢复进入前的设备状态”。")
                    }
                }
            }
        }.start()
    }


    /**
     * Android 16 SurfaceFlinger transaction 1044 mirrors one physical display to another.
     * IDs are read at runtime; the user confirms the observed enumeration order before mutation.
     */
    private fun startPhysicalDisplayMirror() {
        val shell = privilegedShell ?: return appendMessage("尚未连接特权 Shell。请先连接 Shizuku。")
        report.text = "正在读取 SurfaceFlinger 物理显示器 ID……"
        Thread {
            val output = shell.execute("dumpsys SurfaceFlinger --display-id")
            val ids = Regex("""(?m)^\s*Display\s+(\d+)\b""")
                .findAll(output)
                .mapNotNull { it.groupValues.getOrNull(1)?.toLongOrNull() }
                .distinct()
                .toList()
            runOnUiThread {
                if (!output.startsWith("exit=0\n")) {
                    report.text = "读取物理显示器 ID 失败，未执行镜像。\n$output"
                    return@runOnUiThread
                }
                if (ids.size < 2) {
                    report.text = "当前只识别到 ${ids.size} 个物理显示器，至少需要两个处于可用状态的物理显示器。\n$output"
                    return@runOnUiThread
                }
                val source = ids[0]
                val target = ids[1]
                AlertDialog.Builder(this)
                    .setTitle("确认物理显示器镜像")
                    .setMessage(
                        "将按 SurfaceFlinger 当前枚举顺序尝试：\n" +
                            "源显示器（第一项）：$source\n" +
                            "目标显示器（第二项）：$target\n\n" +
                            "系统枚举顺序不一定等于内屏/外屏顺序。请确认设备当前处于你希望测试的状态。\n" +
                            "若画面异常，可立即点击“停止物理屏幕镜像”。该实验不修改 wm 分辨率或密度。"
                    )
                    .setNegativeButton("取消", null)
                    .setPositiveButton("开始镜像") { _, _ ->
                        report.text = "正在请求 SurfaceFlinger 建立物理显示器镜像……"
                        Thread {
                            val command = "service call SurfaceFlinger 1044 i64 0 i64 $source i64 $target"
                            val result = shell.execute(command)
                            // Persist a mirror target only when the request was accepted by the shell.
                            val mirrorRequestAccepted = result.startsWith("exit=0\\n") &&
                                !result.contains("SecurityException", true)
                            val mirrorPrefs = getSharedPreferences("physical_display_mirror", MODE_PRIVATE)
                            if (mirrorRequestAccepted) {
                                mirrorPrefs.edit().putLong("target_display_id", target).apply()
                            } else {
                                mirrorPrefs.edit().remove("target_display_id").apply()
                            }
                            getSharedPreferences("cover_touch", MODE_PRIVATE)
                                .edit().putBoolean("forwarding_active", false).apply()
                            Thread.sleep(900)
                            val after = shell.execute("dumpsys SurfaceFlinger --display-id")
                            runOnUiThread {
                                report.text = buildString {
                                    appendLine("SurfaceFlinger 物理显示器镜像实验")
                                    appendLine("源物理显示器 ID：$source")
                                    appendLine("目标物理显示器 ID：$target")
                                    appendLine("执行命令：$command")
                                    appendLine("执行返回：")
                                    appendLine(result)
                                    appendLine("执行后物理显示器状态：")
                                    appendLine(after)
                                    appendLine()
                                    appendLine(
                                        if (result.startsWith("exit=0\n") && !result.contains("SecurityException", true))
                                            "命令已送达 SurfaceFlinger；这不等于画面已成功显示，请观察外屏是否出现内屏画面。"
                                        else
                                            "系统拒绝或不支持该镜像事务；没有宣称镜像成功。"
                                    )
                                    appendLine("停止方式：点击“停止物理屏幕镜像”。")
                                }
                            }
                        }.start()
                    }
                    .show()
            }
        }.start()
    }

    private fun stopPhysicalDisplayMirror() {
        val shell = privilegedShell ?: return appendMessage("尚未连接特权 Shell。请先连接 Shizuku。")
        val prefs = getSharedPreferences("physical_display_mirror", MODE_PRIVATE)
        val target = prefs.getLong("target_display_id", Long.MIN_VALUE)
        if (target == Long.MIN_VALUE) {
            return appendMessage("没有本应用记录的镜像目标显示器 ID。为避免误关闭系统或其他应用建立的镜像，本次不执行全局停止命令。")
        }
        getSharedPreferences("cover_touch", MODE_PRIVATE)
            .edit().putBoolean("forwarding_active", false).apply()
        report.text = "正在请求 SurfaceFlinger 停止目标显示器 $target 的镜像……"
        Thread {
            // AOSP transaction 1044 command 1 reads the physical destination ID to disable.
            val command = "service call SurfaceFlinger 1044 i64 1 i64 $target"
            val result = shell.execute(command)
            val after = shell.execute("dumpsys SurfaceFlinger --display-id")
            runOnUiThread {
                val sent = result.startsWith("exit=0\n") && !result.contains("SecurityException", true)
                if (sent) prefs.edit().remove("target_display_id").apply()
                report.text = "停止物理显示器镜像命令：\n$command\n\n执行结果：\n$result\n\n物理显示器状态：\n$after\n\n" +
                    if (sent) "停止请求已送达；请确认外屏已恢复原显示。" else "停止请求失败，保留目标 ID 以便重试。"
            }
        }.start()
    }

    private fun restorePreviousDeviceState() {
        val shell = privilegedShell ?: return appendMessage("尚未连接特权 Shell。请先连接 Shizuku。")
        val snapshot = DeviceStateSnapshot.load(this)
            ?: return appendMessage("没有待恢复的设备状态快照。")
        val command = snapshot.restoreCommand()
        report.text = "正在恢复原设备状态：$command"
        Thread {
            val result = shell.execute(command)
            Thread.sleep(1200)
            val after = shell.execute("cmd device_state state")
            runOnUiThread {
                val restoredOverride = DeviceStateSnapshot.parse(after, snapshot.requestedStateId).previousOverrideStateId
                val stateRestored = if (snapshot.previousOverrideStateId != null) {
                    restoredOverride == snapshot.previousOverrideStateId
                } else {
                    !after.contains("Override state:")
                }
                val success = result.startsWith("exit=0\n") && stateRestored
                if (success) DeviceStateSnapshot.clear(this)
                report.text = "恢复命令：$command\n执行结果：\n$result\n恢复后状态：\n$after\n" +
                    if (success) "原始设备状态已核验恢复。" else "恢复未确认成功；快照保留，可重试。"
            }
        }.start()
    }

    private fun appendMessage(message: String) {
        report.append("\n\n$message")
    }

    companion object {
        private const val REQUEST_CODE = 4205
    }
}
