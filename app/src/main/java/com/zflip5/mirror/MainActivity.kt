package com.zflip5.mirror

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var diagnostics: TextView
    private val projectionRequest = 4101
    private var displayListenerRegistered = false
    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshTask = object : Runnable {
        override fun run() {
            if (::diagnostics.isInitialized && displayListenerRegistered) refreshDiagnostics()
            refreshHandler.postDelayed(this, 1000L)
        }
    }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshDiagnostics()
        override fun onDisplayChanged(displayId: Int) = refreshDiagnostics()
        override fun onDisplayRemoved(displayId: Int) = refreshDiagnostics()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(20))
        }
        root.addView(TextView(this).apply {
            text = "ZFlip5 Mirror"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        })
        root.addView(TextView(this).apply {
            text = "第二阶段 · 动态显示器检测与投射稳定性"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(6), 0, dp(18))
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
            text = "授权并开始外屏投射测试"
            setOnClickListener { requestCapture() }
        })
        root.addView(Button(this).apply {
            text = "停止投射"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ProjectionService::class.java))
                refreshDiagnostics()
            }
        })
        setContentView(ScrollView(this).apply { addView(root) })
        refreshDiagnostics()
    }

    override fun onResume() {
        super.onResume()
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        if (!displayListenerRegistered) {
            dm.registerDisplayListener(displayListener, null)
            displayListenerRegistered = true
        }
        refreshDiagnostics()
        refreshHandler.removeCallbacks(refreshTask)
        refreshHandler.post(refreshTask)
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(refreshTask)
        if (displayListenerRegistered) {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.unregisterDisplayListener(displayListener)
            displayListenerRegistered = false
        }
        super.onPause()
    }

    private fun requestCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), projectionRequest)
    }

    @Deprecated("Deprecated by Android, retained for platform compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == projectionRequest && resultCode == RESULT_OK && data != null) {
            val serviceIntent = Intent(this, ProjectionService::class.java).apply {
                putExtra(ProjectionService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ProjectionService.EXTRA_RESULT_DATA, data)
            }
            startForegroundService(serviceIntent)
            diagnostics.text = "系统授权已取得，正在启动采集服务…\n\n" + diagnostics.text
        } else if (requestCode == projectionRequest) {
            diagnostics.text = "用户取消了屏幕捕获授权。\n\n" + diagnostics.text
        }
    }

    private fun refreshDiagnostics() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val out = StringBuilder()
        out.append("设备：").append(android.os.Build.MANUFACTURER).append(" ")
            .append(android.os.Build.MODEL).append('\n')
        out.append("Android：").append(android.os.Build.VERSION.RELEASE)
            .append(" / API ").append(android.os.Build.VERSION.SDK_INT).append('\n')
        out.append("应用版本：0.3.0-frame-diagnostics\n")
        out.append("显示器数量：").append(dm.displays.size).append("\n\n")
        dm.displays.forEach { display ->
            val mode = display.mode
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            out.append("Display ").append(display.displayId)
                .append(if (display.displayId == 0) "（默认）" else "（副显示）").append('\n')
            out.append("  名称：").append(display.name).append('\n')
            out.append("  状态：").append(display.state).append('\n')
            out.append("  实际尺寸：").append(metrics.widthPixels).append(" × ")
                .append(metrics.heightPixels).append(" px\n")
            out.append("  密度：").append(metrics.densityDpi).append(" dpi\n")
            out.append("  模式：").append(mode.physicalWidth).append(" × ")
                .append(mode.physicalHeight).append(" @ ")
                .append(String.format("%.1f", mode.refreshRate)).append(" Hz\n")
            out.append("  旋转：").append(display.rotation).append(" flags=0x")
                .append(Integer.toHexString(display.flags)).append("\n\n")
        }
        out.append("采集状态：").append(if (ProjectionService.isRunning) "运行中" else "未运行")
            .append('\n')
        out.append("监听状态：Activity 动态显示器监听已")
            .append(if (displayListenerRegistered) "启用" else "暂停").append('\n')
        out.append("\n--- 采集帧诊断 ---\\n")
        out.append("采集尺寸：").append(ProjectionService.captureWidth).append(" × ")
            .append(ProjectionService.captureHeight).append(" px\\n")
        out.append("收到帧数：").append(ProjectionService.frameCount).append('\\n')
        out.append("连续近黑帧数：").append(ProjectionService.darkFrameCount).append('\\n')
        out.append("最近帧平均亮度：").append(if (ProjectionService.lastFrameMeanLuma < 0) "暂无" else String.format("%.1f / 255", ProjectionService.lastFrameMeanLuma)).append('\\n')
        out.append("最近帧近黑像素比例：").append(if (ProjectionService.lastFrameDarkPercent < 0) "暂无" else String.format("%.1f%%", ProjectionService.lastFrameDarkPercent)).append('\\n')
        out.append("最近帧时间：").append(if (ProjectionService.lastFrameTimeMs == 0L) "暂无" else (System.currentTimeMillis() - ProjectionService.lastFrameTimeMs).toString() + " ms 前").append('\\n')
        out.append("Presentation 目标 Display：").append(ProjectionService.presentationDisplay).append('\\n')
        out.append("说明：亮度/黑像素为采集帧抽样统计；近黑不等于一定是内屏未点亮。")
        diagnostics.text = out.toString()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
