package com.zflip5.mirror

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ComponentName
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.view.Display
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import rikka.shizuku.Shizuku
import com.zflip5.mirror.shizuku.IReadOnlyDiagnostics

class MainActivity : Activity(), DisplayManager.DisplayListener, SensorEventListener {
    companion object {
        private const val EXTRA_ROUTE_PROBE = "route_probe"
        private const val EXTRA_REQUESTED_DISPLAY = "requested_display"
        private const val APP_VERSION = "1.0.0-task-state-controlled-experiment"
        private const val SHIZUKU_PERMISSION_REQUEST = 8108
    }

    private lateinit var diagnostics: TextView
    private var routeTestResult = "尚未执行外屏启动测试"
    private var routePreflightResult = "尚未执行路由预检"
    private var shizukuDiagnosticResult = "尚未执行 Shizuku 扩展诊断"
    private var shizukuBinding = false
    private var shizukuResultReceived = false
    private var latestDiagnosticText = ""
    private var experimentResult = "尚未执行受控实验"
    private var pendingExperimentAction: String? = null
    private var pendingExperimentTaskId = -1
    private var pendingExperimentDisplayId = -1
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var sensorManager: SensorManager
    private var hingeSensor: Sensor? = null
    private var hingeAngleDegrees: Float? = null
    private var hingeSensorStatus = "尚未检测"
    private var lastHingeRefreshAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        hingeSensor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
        } else null
        hingeSensorStatus = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> "系统版本不支持公开铰链角度传感器接口"
            hingeSensor == null -> "设备未向第三方应用公开 TYPE_HINGE_ANGLE"
            else -> "已发现：${hingeSensor?.name ?: "Hinge angle"}（${hingeSensor?.vendor ?: "未知厂商"}）"
        }

        if (intent.getBooleanExtra(EXTRA_ROUTE_PROBE, false)) {
            val requested = intent.getIntExtra(EXTRA_REQUESTED_DISPLAY, Display.INVALID_DISPLAY)
            val actual = currentActivityDisplayId()
            routeTestResult = "请求 Display $requested；实际运行于 Display $actual；" +
                if (requested == actual) "系统已按请求放置本 Activity" else "系统未按请求放置本 Activity"
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(18))
        }
        root.addView(TextView(this).apply {
            text = "ZFlip5 Mirror"
            textSize = 25f
        })
        root.addView(TextView(this).apply {
            text = "1.0.0 · 任务迁移与双屏状态受控实验"
            textSize = 14f
            setPadding(0, dp(5), 0, dp(12))
        })

        diagnostics = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(0xFFEFF2F6.toInt())
        }
        root.addView(diagnostics, LinearLayout.LayoutParams(-1, 0, 1f))

        root.addView(Button(this).apply {
            text = "刷新诊断（含外屏参数接口对照）"
            setOnClickListener { refreshDiagnostics(); requestExtendedDiagnostics() }
        })
        root.addView(Button(this).apply {
            text = "复制全部诊断信息"
            setOnClickListener { copyDiagnostics() }
        })
        root.addView(TextView(this).apply {
            text = "原生 One UI HOME 路由在当前 One UI 7.0 实测会被系统退回；本版本不重复触发。新增只读核验 DeviceState 支持状态、当前折叠状态，以及 Activity Manager 的任务/显示命令能力；不会切换屏幕状态或移动任务。"
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = "五项受控实验：只迁移本应用独立测试任务；双屏状态请求带自动恢复。"
            textSize = 13f
            setPadding(0, dp(10), 0, dp(5))
        })
        root.addView(Button(this).apply {
            text = "1. 读取 Task / RootTask / Display 清单"
            setOnClickListener { requestExperimentAction("inventory") }
        })
        root.addView(Button(this).apply {
            text = "2. 创建独立测试任务"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, TaskProbeActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                ))
            }
        })
        root.addView(Button(this).apply {
            text = "3. 请求并发双屏状态（30秒自动恢复）"
            setOnClickListener { requestExperimentAction("state") }
        })
        root.addView(Button(this).apply {
            text = "4. 将独立测试任务迁移到外屏"
            setOnClickListener {
                val task = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).appTasks
                    .firstOrNull { it.taskInfo.baseActivity?.className == TaskProbeActivity::class.java.name }
                val target = findCoverDisplayTargetId()
                if (task == null || target == null) {
                    experimentResult = "未找到独立测试任务或外屏 Display；请先创建测试任务并刷新诊断。"
                    refreshDiagnostics()
                } else requestExperimentAction("move", task.taskInfo.taskId, target)
            }
        })
        root.addView(Button(this).apply {
            text = "5. 核验迁移结果 / HOME / SystemUI"
            setOnClickListener { requestExperimentAction("inventory") }
        })
        root.addView(Button(this).apply {
            text = "立即恢复 DeviceState"
            setOnClickListener { requestExperimentAction("reset") }
        })
        root.addView(Button(this).apply {
            text = "旧版外屏启动路由对照"
            setOnClickListener { launchOnCoverDisplay() }
        })

        setContentView(ScrollView(this).apply { addView(root) })
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionResultListener)
        refreshDiagnostics()
    }

    override fun onStart() {
        super.onStart()
        displayManager().registerDisplayListener(this, mainHandler)
        hingeSensor?.let {
            val registered = sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            if (!registered) hingeSensorStatus = "铰链角度传感器注册失败"
        }
        refreshDiagnostics()
    }

    override fun onStop() {
        displayManager().unregisterDisplayListener(this)
        sensorManager.unregisterListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionResultListener)
        if (shizukuBinding) runCatching { Shizuku.unbindUserService(shizukuUserServiceArgs, shizukuServiceConnection, true) }
        super.onDestroy()
    }

    override fun onDisplayAdded(displayId: Int) = refreshIfReady()
    override fun onDisplayChanged(displayId: Int) = refreshIfReady()
    override fun onDisplayRemoved(displayId: Int) = refreshIfReady()

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_HINGE_ANGLE || event.values.isEmpty()) return
        val angle = event.values[0].coerceIn(0f, 360f)
        val previous = hingeAngleDegrees
        hingeAngleDegrees = angle
        if (previous == null || kotlin.math.abs(previous - angle) >= 1f) {
            val now = System.currentTimeMillis()
            if (now - lastHingeRefreshAt >= 250L) {
                lastHingeRefreshAt = now
                refreshIfReady()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_HINGE_ANGLE) {
            hingeSensorStatus = "铰链传感器精度状态：$accuracy"
            refreshIfReady()
        }
    }


    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        shizukuDiagnosticResult = "Shizuku 服务已连接；可刷新扩展只读诊断。"
        refreshIfReady()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        shizukuDiagnosticResult = "Shizuku 服务已断开；普通显示诊断仍可使用。"
        shizukuBinding = false
        refreshIfReady()
    }

    private val shizukuPermissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                shizukuDiagnosticResult = "Shizuku 授权成功，正在读取只读系统信息……"
                refreshIfReady()
                bindReadOnlyDiagnosticsService()
            } else {
                shizukuDiagnosticResult = "Shizuku 授权未通过；未执行扩展诊断。"
                refreshIfReady()
            }
        }
    }

    private val shizukuUserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, "com.zflip5.mirror.shizuku.ReadOnlyDiagnosticsService")
        ).daemon(false)
            .processNameSuffix("readonly")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val shizukuServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                shizukuBinding = false
                shizukuDiagnosticResult = "Shizuku 诊断服务连接无效。"
                refreshIfReady()
                return
            }
            val service = IReadOnlyDiagnostics.Stub.asInterface(binder)
            shizukuDiagnosticResult = "已连接 Shizuku 诊断服务，正在采集只读信息……"
            refreshIfReady()
            Thread {
                val action = pendingExperimentAction
                val result = try {
                    when (action) {
                        "inventory" -> service.collectTaskInventory()
                        "move" -> service.moveOwnTaskToDisplay(pendingExperimentTaskId, pendingExperimentDisplayId)
                        "state" -> service.requestConcurrentStateWithWatchdog(30)
                        "reset" -> service.restoreDeviceState()
                        else -> service.collectReadOnlyDiagnostics()
                    }
                } catch (error: Throwable) {
                    "扩展诊断失败：" + error.javaClass.simpleName + ": " + (error.message ?: "无详细信息")
                }
                mainHandler.post {
                    shizukuResultReceived = true
                    shizukuBinding = false
                    if (action == null) shizukuDiagnosticResult = result else experimentResult = result
                    pendingExperimentAction = null
                    refreshIfReady()
                    runCatching { Shizuku.unbindUserService(shizukuUserServiceArgs, this, true) }
                }
            }.start()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shizukuBinding = false
            if (!shizukuResultReceived) {
                shizukuDiagnosticResult = "Shizuku 诊断服务在返回结果前断开。"
            }
            refreshIfReady()
        }
    }

    private fun requestExperimentAction(action: String, taskId: Int = -1, displayId: Int = -1) {
        pendingExperimentAction = action
        pendingExperimentTaskId = taskId
        pendingExperimentDisplayId = displayId
        experimentResult = "正在执行受控实验：$action"
        refreshDiagnostics()
        try {
            if (!Shizuku.pingBinder()) {
                experimentResult = "未检测到 Shizuku 服务；请启动 Shizuku 后重试。"
                pendingExperimentAction = null
                refreshDiagnostics()
                return
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST)
                experimentResult = "等待 Shizuku 授权。"
                refreshDiagnostics()
                return
            }
            bindReadOnlyDiagnosticsService()
        } catch (error: Throwable) {
            pendingExperimentAction = null
            experimentResult = "受控实验启动失败：" + error.javaClass.simpleName + ": " + (error.message ?: "无详细信息")
            refreshDiagnostics()
        }
    }

    private fun requestExtendedDiagnostics() {
        try {
            if (!Shizuku.pingBinder()) {
                shizukuDiagnosticResult = "未检测到正在运行的 Shizuku 服务；普通显示诊断已刷新。"
                refreshDiagnostics()
                return
            }
            if (Shizuku.isPreV11()) {
                shizukuDiagnosticResult = "当前 Shizuku API 版本过旧，不支持所需的 UserService。"
                refreshDiagnostics()
                return
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                shizukuDiagnosticResult = "请在 Shizuku 授权弹窗中允许 ZFlip5 Mirror 执行只读系统诊断。"
                refreshDiagnostics()
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST)
                return
            }
            bindReadOnlyDiagnosticsService()
        } catch (error: Throwable) {
            shizukuDiagnosticResult = "Shizuku 检查失败：" + error.javaClass.simpleName + ": " + (error.message ?: "无详细信息")
            refreshDiagnostics()
        }
    }

    private fun bindReadOnlyDiagnosticsService() {
        if (shizukuBinding) return
        try {
            shizukuBinding = true
            shizukuResultReceived = false
            Shizuku.bindUserService(shizukuUserServiceArgs, shizukuServiceConnection)
            shizukuDiagnosticResult = "正在连接 Shizuku 只读诊断服务……"
        } catch (error: Throwable) {
            shizukuBinding = false
            shizukuDiagnosticResult = "无法连接 Shizuku 诊断服务：" + error.javaClass.simpleName + ": " + (error.message ?: "无详细信息")
        }
        refreshDiagnostics()
    }

    private fun foldPostureName(angle: Float?): String {
        if (angle == null) return "暂无角度数据"
        return when {
            angle <= 15f -> "接近合拢"
            angle >= 165f -> "接近平展"
            else -> "折叠/帐篷等中间姿态"
        }
    }

    private fun refreshIfReady() {
        if (::diagnostics.isInitialized && !isFinishing) refreshDiagnostics()
    }

    private fun displayManager(): DisplayManager =
        getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private fun discoverDisplayCandidates(): List<Display> {
        val found = LinkedHashMap<Int, Display>()
        displayManager().displays.forEach { found[it.displayId] = it }
        // Samsung may omit a secondary display from enumeration while this Activity is already attached to it.
        if (Build.VERSION.SDK_INT >= 30) display?.let { found[it.displayId] = it }
        return found.values.filter { it.displayId != Display.DEFAULT_DISPLAY }
    }

    private fun displayPixels(display: Display): Pair<Int, Int> {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val mode = display.mode
        return (if (metrics.widthPixels > 0) metrics.widthPixels else mode.physicalWidth) to
            (if (metrics.heightPixels > 0) metrics.heightPixels else mode.physicalHeight)
    }

    private fun isCoverLikeDisplay(display: Display): Boolean {
        val (width, height) = displayPixels(display)
        if (width <= 0 || height <= 0) return false
        val aspect = minOf(width, height).toFloat() / maxOf(width, height).toFloat()
        val area = width.toLong() * height.toLong()
        val primary = displayManager().getDisplay(Display.DEFAULT_DISPLAY)
        val primarySize = primary?.let { displayPixels(it) } ?: (0 to 0)
        val primaryArea = primarySize.first.toLong() * primarySize.second.toLong()
        return aspect >= 0.62f && (primaryArea == 0L || area < primaryArea * 0.72)
    }

    private fun findCoverDisplayCandidate(): Display? {
        val currentId = currentActivityDisplayId()
        return discoverDisplayCandidates()
            .filter { displayPixels(it).first > 0 && displayPixels(it).second > 0 }
            .sortedByDescending { candidate ->
                val (width, height) = displayPixels(candidate)
                val aspect = minOf(width, height).toFloat() / maxOf(width, height).toFloat()
                (if (candidate.displayId == currentId) 1000f else 0f) +
                    (if (isCoverLikeDisplay(candidate)) 200f else 0f) +
                    aspect * 100f + (if (candidate.state == Display.STATE_ON) 10f else 0f)
            }
            .firstOrNull { isCoverLikeDisplay(it) || it.displayId == currentId }
    }

    private data class ShellDisplaySize(val displayId: Int, val width: Int, val height: Int, val density: Int?)

    private fun shellDisplaySizes(): List<ShellDisplaySize> {
        val raw = shizukuDiagnosticResult
        if (!raw.contains("Shizuku UserService UID:")) return emptyList()
        val sizes = LinkedHashMap<Int, Pair<Int, Int>>()
        val densities = LinkedHashMap<Int, Int>()
        val sizePattern = Regex("=== wm size -d (\\d+)（只读查询） ===(.*?)(?=\\n=== |$)", setOf(RegexOption.DOT_MATCHES_ALL))
        sizePattern.findAll(raw).forEach { match ->
            val id = match.groupValues[1].toIntOrNull() ?: return@forEach
            val body = match.groupValues[2]
            val value = Regex("(?:Override|Physical) size:\\s*(\\d+)x(\\d+)", RegexOption.IGNORE_CASE).find(body) ?: return@forEach
            val width = value.groupValues[1].toIntOrNull() ?: return@forEach
            val height = value.groupValues[2].toIntOrNull() ?: return@forEach
            if (width > 0 && height > 0) sizes[id] = width to height
        }
        val densityPattern = Regex("=== wm density -d (\\d+)（只读查询） ===(.*?)(?=\\n=== |$)", setOf(RegexOption.DOT_MATCHES_ALL))
        densityPattern.findAll(raw).forEach { match ->
            val id = match.groupValues[1].toIntOrNull() ?: return@forEach
            val body = match.groupValues[2]
            val value = Regex("(?:Override|Physical) density:\\s*(\\d+)", RegexOption.IGNORE_CASE).find(body)
            value?.groupValues?.get(1)?.toIntOrNull()?.let { densities[id] = it }
        }
        return sizes.map { (id, size) -> ShellDisplaySize(id, size.first, size.second, densities[id]) }
    }

    private fun findShellCoverDisplayId(): Int? {
        val inventory = shellDisplaySizes()
        val primary = inventory.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY } ?: return null
        val primaryArea = primary.width.toLong() * primary.height.toLong()
        return inventory.filter { it.displayId != Display.DEFAULT_DISPLAY }
            .filter { item ->
                val aspect = minOf(item.width, item.height).toFloat() / maxOf(item.width, item.height).toFloat()
                val area = item.width.toLong() * item.height.toLong()
                aspect >= 0.62f && area < primaryArea * 0.72
            }
            .sortedByDescending { if (it.displayId == currentActivityDisplayId()) 1000 else 0 }
            .firstOrNull()?.displayId
    }
    private fun findCoverDisplayTargetId(): Int? =
        findCoverDisplayCandidate()?.displayId ?: findShellCoverDisplayId()

    private fun requestNativeHomeOnCoverDisplay() {
        val targetId = findCoverDisplayTargetId()
        if (targetId == null) {
            routePreflightResult = "应用层与 Shizuku 系统层均未发现可信的非默认外屏候选。"
            routeTestResult = "未发起请求：请先刷新全部诊断，确保 Shizuku 系统显示尺寸已采集。"
            refreshDiagnostics()
            Toast.makeText(this, routeTestResult, Toast.LENGTH_LONG).show()
            return
        }
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val resolvedHome = homeIntent.resolveActivity(packageManager)
        if (resolvedHome == null) {
            routePreflightResult = "系统未解析到 HOME Activity；未发起请求。"
            routeTestResult = "无法确定当前系统默认桌面。"
            refreshDiagnostics()
            return
        }
        val supportsSecondaryActivities = packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
        val allowed = try {
            (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .isActivityStartAllowedOnDisplay(this, targetId, homeIntent)
        } catch (error: Exception) {
            routePreflightResult = "HOME 路由预检异常：${error.javaClass.simpleName}: ${error.message ?: "无详细信息"}"
            routeTestResult = "未发起原生桌面请求。"
            refreshDiagnostics()
            return
        }
        val visibleDisplay = displayManager().getDisplay(targetId)
        routePreflightResult = "原生 HOME=${resolvedHome.flattenToShortString()}；目标 Display=$targetId；" +
            "系统预检允许=$allowed；应用层可见=${visibleDisplay != null}；" +
            "副屏 Activity 特性=$supportsSecondaryActivities；flags=0x${Integer.toHexString(visibleDisplay?.flags ?: 0)}"
        if (!supportsSecondaryActivities || !allowed) {
            routeTestResult = "系统拒绝将 HOME Activity 放到 Display $targetId；未发起请求。"
            refreshDiagnostics()
            Toast.makeText(this, "系统预检未通过，未改变桌面位置", Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(homeIntent, ActivityOptions.makeBasic().setLaunchDisplayId(targetId).toBundle())
            routeTestResult = "已向 Display $targetId 请求启动原生 HOME（${resolvedHome.flattenToShortString()}）。请求不代表 HOME 已迁移；请核对任务实际归属。"
            refreshDiagnostics()
        } catch (error: Exception) {
            routeTestResult = "原生 HOME 外屏请求失败：${error.javaClass.simpleName}: ${error.message ?: "无详细信息"}"
            refreshDiagnostics()
        }
    }

    private fun launchOnCoverDisplay() {
        val targetId = findCoverDisplayTargetId()
        if (targetId == null) {
            routePreflightResult = "应用层与 Shizuku 系统层均未发现可信的非默认外屏候选。"
            routeTestResult = "未发起启动：请先刷新完整只读诊断。"
            refreshDiagnostics()
            Toast.makeText(this, routeTestResult, Toast.LENGTH_LONG).show()
            return
        }
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(EXTRA_ROUTE_PROBE, true)
            putExtra(EXTRA_REQUESTED_DISPLAY, targetId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        val supportsSecondaryActivities = packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
        val targetDisplay = displayManager().getDisplay(targetId)
        val targetFlags = targetDisplay?.flags ?: 0
        try {
            val allowed = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .isActivityStartAllowedOnDisplay(this, targetId, launchIntent)
            routePreflightResult = "Display $targetId：允许启动=$allowed；副屏 Activity 特性=$supportsSecondaryActivities；" +
                "应用层可见=${targetDisplay != null}；状态=${targetDisplay?.let { displayStateName(it.state) } ?: "系统层发现/应用层未枚举"}；" +
                "私有屏幕=${(targetFlags and Display.FLAG_PRIVATE) != 0}；flags=0x${Integer.toHexString(targetFlags)}"
            if (!supportsSecondaryActivities || !allowed) {
                routeTestResult = "预检未通过，未提交启动请求。"
                refreshDiagnostics()
                return
            }
            startActivity(launchIntent, ActivityOptions.makeBasic().setLaunchDisplayId(targetId).toBundle())
            routeTestResult = "已提交 Display $targetId 启动请求；请以新页面记录的实际 Display ID 为准。"
            refreshDiagnostics()
        } catch (error: Exception) {
            routeTestResult = "Display $targetId 路由请求失败：${error.javaClass.simpleName}: ${error.message ?: "无详细信息"}"
            routePreflightResult = "路由预检/启动异常：${error.javaClass.simpleName}: ${error.message ?: "无详细信息"}"
            refreshDiagnostics()
        }
    }
    private fun currentActivityDisplayId(): Int {
        return if (Build.VERSION.SDK_INT >= 30) {
            display?.displayId ?: Display.INVALID_DISPLAY
        } else {
            @Suppress("DEPRECATION")
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.displayId
        }
    }

    private fun refreshDiagnostics() {
        val dm = displayManager()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val out = StringBuilder()

        out.append("=== ZFlip5 Mirror 系统显示诊断 ===\n")
        out.append("采集时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append('\n')
        out.append("应用版本：").append(APP_VERSION).append('\n')
        out.append("设备：").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append('\n')
        out.append("产品代号：").append(Build.DEVICE).append('\n')
        out.append("Android：").append(Build.VERSION.RELEASE).append(" / API ").append(Build.VERSION.SDK_INT).append('\n')
        out.append("系统版本标识：").append(Build.DISPLAY).append('\n')
        out.append("当前 Activity Display ID：").append(currentActivityDisplayId()).append('\n')
        out.append("=== 折叠姿态传感器 ===\n")
        out.append("铰链传感器：").append(hingeSensorStatus).append('\n')
        out.append("当前铰链角度：").append(hingeAngleDegrees?.let { String.format(Locale.US, "%.1f°", it) } ?: "无数据").append('\n')
        out.append("姿态判断：").append(foldPostureName(hingeAngleDegrees)).append("\n")
        out.append("说明：角度仅用于观察折叠状态，不会强制点亮内屏/外屏或改变系统显示路由。\n")
        out.append("支持在副显示器启动 Activity：").append(
            packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
        ).append('\n')

        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.currentWindowMetrics.bounds
            out.append("当前窗口逻辑边界：").append(bounds.width()).append(" × ").append(bounds.height()).append(" px\n")
        }

        val presentationIds = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .joinToString(", ") { it.displayId.toString() }
        out.append("Presentation 类别 Display ID：").append(presentationIds.ifBlank { "无" }).append('\n')
        out.append("DisplayManager 枚举数量：").append(dm.displays.size).append('\n')
        out.append("当前 Activity Display 是否被枚举：").append(dm.displays.any { it.displayId == currentActivityDisplayId() }).append('\n')
        out.append("Shizuku 系统层尺寸清单：").append(
            shellDisplaySizes().joinToString("; ") { "ID=${it.displayId}, ${it.width}x${it.height}, density=${it.density ?: "未知"}" }
                .ifBlank { "尚未采集或无法解析（请刷新全部诊断）" }
        ).append('\n')
        out.append("系统层几何识别的外屏候选 ID：").append(findShellCoverDisplayId()?.toString() ?: "无").append('\n')
        out.append("动态发现的非默认候选 Display：").append(
            discoverDisplayCandidates().joinToString("; ") { d ->
                val size = displayPixels(d)
                "ID=${d.displayId}, ${size.first}x${size.second}, state=${displayStateName(d.state)}, coverLike=${isCoverLikeDisplay(d)}"
            }.ifBlank { "无" }
        ).append("\n\n")

        dm.displays.forEach { display ->
            val realMetrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(realMetrics)
            val resourceMetrics = createDisplayContext(display).resources.displayMetrics
            val mode = display.mode

            out.append("--- Display ").append(display.displayId).append(" ---\n")
            out.append("名称：").append(display.name).append('\n')
            out.append("状态：").append(displayStateName(display.state)).append(" (").append(display.state).append(")\n")
            out.append("真实显示尺寸：").append(realMetrics.widthPixels).append(" × ").append(realMetrics.heightPixels).append(" px\n")
            out.append("真实显示密度：").append(realMetrics.densityDpi).append(" dpi；density=")
                .append(String.format(Locale.US, "%.3f", realMetrics.density)).append('\n')
            out.append("该屏幕应用资源尺寸：").append(resourceMetrics.widthPixels).append(" × ")
                .append(resourceMetrics.heightPixels).append(" px\n")
            out.append("该屏幕应用资源密度：").append(resourceMetrics.densityDpi).append(" dpi；density=")
                .append(String.format(Locale.US, "%.3f", resourceMetrics.density)).append('\n')
            out.append("当前模式：").append(mode.physicalWidth).append(" × ").append(mode.physicalHeight)
                .append(" @ ").append(String.format(Locale.US, "%.2f", mode.refreshRate)).append(" Hz\n")
            out.append("旋转：").append(display.rotation).append('\n')
            out.append("Flags：0x").append(Integer.toHexString(display.flags)).append('\n')
            out.append("FLAG_PRESENTATION：").append((display.flags and Display.FLAG_PRESENTATION) != 0).append('\n')
            out.append("FLAG_PRIVATE：").append((display.flags and Display.FLAG_PRIVATE) != 0).append('\n')
            out.append("是否默认屏幕：").append(display.displayId == Display.DEFAULT_DISPLAY).append('\n')
            if (display.displayId != Display.DEFAULT_DISPLAY) {
                val probeIntent = Intent(this, MainActivity::class.java)
                val canStartHere = try {
                    (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                        .isActivityStartAllowedOnDisplay(this, display.displayId, probeIntent)
                } catch (error: Exception) {
                    "检查异常：${error.javaClass.simpleName}"
                }
                out.append("本应用 Activity 启动预检：").append(canStartHere).append('\n')
            }
            out.append('\n')
        }

        out.append("=== Shizuku 扩展只读诊断 ===\n")
        out.append("Shizuku Binder：").append(if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) "已连接" else "未连接").append("\n")
        out.append(shizukuDiagnosticResult).append("\n\n")
        out.append("=== 显示路由实验 ===\n")
        out.append(routePreflightResult).append('\n')
        out.append(routeTestResult).append('\n')
        out.append("=== 五项受控实验结果 ===\\n").append(experimentResult).append('\\n')
        out.append("说明：本版本不启动录屏/MediaProjection，不修改系统分辨率或 DPI；Shizuku 扩展仅执行固定只读查询。")
        out.append("\nDisplay 状态变化会自动刷新诊断。外屏启动测试先执行 ActivityManager 启动预检，再核对新 Activity 的实际 Display ID；它不迁移已经运行的第三方窗口，也不代表可强制路由整个系统界面。")
        latestDiagnosticText = out.toString()
        diagnostics.text = latestDiagnosticText
    }

    private fun copyDiagnostics() {
        if (latestDiagnosticText.isBlank()) refreshDiagnostics()
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("ZFlip5 Mirror diagnostics", latestDiagnosticText))
        Toast.makeText(this, "诊断信息已复制，可以直接粘贴发送", Toast.LENGTH_SHORT).show()
    }

    private fun displayStateName(state: Int): String = when (state) {
        Display.STATE_OFF -> "关闭"
        Display.STATE_ON -> "点亮"
        Display.STATE_DOZE -> "Doze"
        Display.STATE_DOZE_SUSPEND -> "Doze Suspend"
        Display.STATE_UNKNOWN -> "未知"
        else -> "其他"
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
