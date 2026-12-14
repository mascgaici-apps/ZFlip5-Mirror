package com.zflip5.mirror

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjectionConfig
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class ProjectionCaptureActivity : Activity() {
    companion object { private const val REQUEST_CAPTURE = 8120 }

    private lateinit var preview: SurfaceView
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var resultData: Intent? = null
    private var resultCode = Activity.RESULT_CANCELED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
        }
        root.addView(TextView(this).apply {
            text = "整屏画面捕获实验\n请在系统弹窗中选择“整个屏幕”，不要选择单个应用窗口。授权后保持此页面，再折叠手机观察预览。"
            textSize = 15f
        })
        preview = SurfaceView(this)
        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { attachVirtualDisplayIfReady() }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { attachVirtualDisplayIfReady() }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // Keep the MediaProjection and its single VirtualDisplay alive.
                // The Surface may be recreated during folding / display reconfiguration.
                runCatching { virtualDisplay?.setSurface(null) }
            }
        })
        root.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(Button(this).apply {
            text = "申请系统整屏捕获授权"
            setOnClickListener { requestCapture() }
        })
        root.addView(Button(this).apply {
            text = "停止捕获并释放资源"
            setOnClickListener { stopCapture("用户主动停止") }
        })
        status = TextView(this).apply {
            textSize = 13f
            text = "状态：尚未申请授权"
            setTextIsSelectable(true)
        }
        root.addView(status)
        setContentView(root)
    }

    private fun requestCapture() {
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else manager.createScreenCaptureIntent()
            startActivityForResult(captureIntent, REQUEST_CAPTURE)
        } catch (error: Throwable) {
            status.text = "打开系统授权失败：" + error.javaClass.simpleName + ": " + (error.message ?: "")
        }
    }

    @Deprecated("系统屏幕捕获授权回调")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "未获得系统整屏捕获授权；没有启动投送。"
            return
        }
        resultCode.also { this.resultCode = it }
        resultData = data
        status.text = "已授权，正在启动 MediaProjection 前台服务……"
        try {
            startForegroundService(Intent(this, ProjectionForegroundService::class.java))
            handler.postDelayed({ startProjection() }, 700)
        } catch (error: Throwable) {
            status.text = "前台服务启动失败：" + error.javaClass.simpleName + ": " + (error.message ?: "")
        }
    }

    private fun startProjection() {
        val data = resultData ?: return
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val active = manager.getMediaProjection(resultCode, data) ?: run {
                status.text = "系统没有返回有效的 MediaProjection 对象。"
                stopService(Intent(this, ProjectionForegroundService::class.java))
                return
            }
            projection = active
            active.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    virtualDisplay?.release()
                    virtualDisplay = null
                    projection = null
                    status.text = "系统已结束屏幕捕获会话。"
                    stopService(Intent(this@ProjectionCaptureActivity, ProjectionForegroundService::class.java))
                }
            }, handler)
            resultData = null
            status.text = "捕获会话已建立。现在折叠手机，观察预览是否继续显示原内屏画面。"
            attachVirtualDisplayIfReady()
        } catch (error: Throwable) {
            status.text = "创建捕获会话失败：" + error.javaClass.simpleName + ": " + (error.message ?: "")
            stopService(Intent(this, ProjectionForegroundService::class.java))
        }
    }

    private fun attachVirtualDisplayIfReady() {
        val active = projection ?: return
        val surface = preview.holder.surface
        if (!surface.isValid || preview.width <= 0 || preview.height <= 0) return
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val source = dm.getDisplay(0)
            val metrics = android.util.DisplayMetrics()
            if (source != null) {
                @Suppress("DEPRECATION")
                source.getRealMetrics(metrics)
            }
            val width = preview.width.coerceAtLeast(1)
            val height = preview.height.coerceAtLeast(1)
            val density = (metrics.densityDpi.takeIf { it > 0 } ?: resources.configuration.densityDpi).coerceAtLeast(1)
            val existing = virtualDisplay
            if (existing == null) {
                // Android 14+ allows createVirtualDisplay() only once per consent token.
                virtualDisplay = active.createVirtualDisplay(
                    "ZFlip5Mirror-SystemDisplayCapture",
                    width,
                    height,
                    density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    handler
                )
            } else {
                // Reuse the same VirtualDisplay when SurfaceView is resized/recreated.
                existing.resize(width, height, density)
                existing.setSurface(surface)
            }
            status.text = "投送已启动。源默认 Display=0；源尺寸=" + metrics.widthPixels + "x" + metrics.heightPixels +
                "；预览区域=" + width + "x" + height + "。这只是画面捕获，不代表触摸已回传。"
        } catch (error: Throwable) {
            status.text = "建立画面输出失败：" + error.javaClass.simpleName + ": " + (error.message ?: "")
        }
    }

    private fun stopCapture(reason: String) {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { projection?.stop() }
        projection = null
        resultData = null
        stopService(Intent(this, ProjectionForegroundService::class.java))
        status.text = "捕获已停止：" + reason
    }

    override fun onDestroy() {
        stopCapture("实验页面关闭")
        super.onDestroy()
    }
}
