package com.zflip5.mirror

import android.app.Activity
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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

class MainActivity : Activity(), DisplayManager.DisplayListener {
    companion object {
        private const val EXTRA_ROUTE_PROBE = "route_probe"
        private const val EXTRA_REQUESTED_DISPLAY = "requested_display"
        private const val APP_VERSION = "0.5.0-display-observer"
    }

    private lateinit var diagnostics: TextView
    private var routeTestResult = "尚未执行外屏启动测试"
    private var latestDiagnosticText = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent.getBooleanExtra(EXTRA_ROUTE_PROBE, false)) {
            val requested = intent.getIntExtra(EXTRA_REQUESTED_DISPLAY, Display.INVALID_DISPLAY)
            val actual = currentActivityDisplayId()
            routeTestResult = "外屏启动请求 Display $requested；本 Activity 实际运行于 Display $actual"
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
            text = "0.5.0 · 系统显示路由与动态监测"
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
            text = "刷新显示器诊断"
            setOnClickListener { refreshDiagnostics() }
        })
        root.addView(Button(this).apply {
            text = "复制全部诊断信息"
            setOnClickListener { copyDiagnostics() }
        })
        root.addView(Button(this).apply {
            text = "尝试在外屏直接启动本应用"
            setOnClickListener { launchOnCoverDisplay() }
        })

        setContentView(ScrollView(this).apply { addView(root) })
        refreshDiagnostics()
    }

    override fun onStart() {
        super.onStart()
        displayManager().registerDisplayListener(this, mainHandler)
        refreshDiagnostics()
    }

    override fun onStop() {
        displayManager().unregisterDisplayListener(this)
        super.onStop()
    }

    override fun onDisplayAdded(displayId: Int) = refreshIfReady()
    override fun onDisplayChanged(displayId: Int) = refreshIfReady()
    override fun onDisplayRemoved(displayId: Int) = refreshIfReady()

    private fun refreshIfReady() {
        if (::diagnostics.isInitialized && !isFinishing) refreshDiagnostics()
    }

    private fun displayManager(): DisplayManager =
        getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private fun launchOnCoverDisplay() {
        val target = displayManager().displays.firstOrNull {
            it.displayId != Display.DEFAULT_DISPLAY && it.state == Display.STATE_ON
        }
        if (target == null) {
            routeTestResult = "没有检测到处于点亮状态的非默认 Display"
            refreshDiagnostics()
            Toast.makeText(this, routeTestResult, Toast.LENGTH_LONG).show()
            return
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(EXTRA_ROUTE_PROBE, true)
            putExtra(EXTRA_REQUESTED_DISPLAY, target.displayId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }

        try {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(target.displayId)
            startActivity(launchIntent, options.toBundle())
            routeTestResult = "已提交在 Display ${target.displayId} 启动本应用的请求；请看新页面顶部诊断中的实际 Display ID。"
            refreshDiagnostics()
        } catch (error: Exception) {
            routeTestResult = "系统拒绝在 Display ${target.displayId} 启动 Activity：${error.javaClass.simpleName}: ${error.message ?: "无详细信息"}"
            refreshDiagnostics()
            Toast.makeText(this, "外屏启动失败，原因已记录，可复制诊断信息", Toast.LENGTH_LONG).show()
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
        out.append("支持在副显示器启动 Activity：").append(
            packageManager.hasSystemFeature("android.software.activities_on_secondary_displays")
        ).append('\n')

        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.currentWindowMetrics.bounds
            out.append("当前窗口逻辑边界：").append(bounds.width()).append(" × ").append(bounds.height()).append(" px\n")
        }

        val presentationIds = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .joinToString(", ") { it.displayId.toString() }
        out.append("Presentation 类别 Display ID：").append(presentationIds.ifBlank { "无" }).append('\n')
        out.append("检测到的 Display 数量：").append(dm.displays.size).append("\n\n")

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
            out.append("是否默认屏幕：").append(display.displayId == Display.DEFAULT_DISPLAY).append("\n\n")
        }

        out.append("=== 显示路由实验 ===\n")
        out.append(routeTestResult).append('\n')
        out.append("说明：本版本不启动录屏/MediaProjection，不修改系统分辨率或 DPI。")
        out.append("\nDisplay 状态变化会自动刷新诊断。外屏启动测试只验证本应用 Activity 是否能被系统放到目标 Display。")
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
