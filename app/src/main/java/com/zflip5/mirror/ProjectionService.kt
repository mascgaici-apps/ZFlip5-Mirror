package com.zflip5.mirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Presentation
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.View
import android.view.WindowManager
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

class ProjectionService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        @Volatile var isRunning = false
            private set
        @Volatile var frameCount = 0L
            private set
        @Volatile var darkFrameCount = 0L
            private set
        @Volatile var lastFrameMeanLuma = -1.0
            private set
        @Volatile var lastFrameDarkPercent = -1.0
            private set
        @Volatile var lastFrameTimeMs = 0L
            private set
        @Volatile var captureWidth = 0
            private set
        @Volatile var captureHeight = 0
            private set
        @Volatile var presentationDisplay = -1
            private set
        private const val CHANNEL_ID = "zflip_mirror_projection"
        private const val NOTIFICATION_ID = 5101
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var presentation: MirrorPresentation? = null
    private var presentationDisplayId: Int? = null
    private var displayListenerRegistered = false
    private var stopping = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val frames = AtomicLong(0)
    @Volatile private var latestBitmap: Bitmap? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshCoverPresentation()
        override fun onDisplayChanged(displayId: Int) = refreshCoverPresentation()
        override fun onDisplayRemoved(displayId: Int) = refreshCoverPresentation()
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "屏幕投射", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopping = false
        startForeground(NOTIFICATION_ID, buildNotification("正在初始化屏幕采集"))
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.readIntent(EXTRA_RESULT_DATA)
        if (resultCode != ActivityResult.RESULT_OK || data == null) {
            stopCapture()
            return START_NOT_STICKY
        }
        startCapture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            val width = metrics.widthPixels.coerceAtLeast(1)
            val height = metrics.heightPixels.coerceAtLeast(1)
            val density = metrics.densityDpi.coerceAtLeast(1)
            captureWidth = width
            captureHeight = height
            frameCount = 0
            darkFrameCount = 0
            lastFrameMeanLuma = -1.0
            lastFrameDarkPercent = -1.0
            lastFrameTimeMs = 0L

            imageReader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 3)
            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val bitmap = imageToBitmap(image)
                    if (bitmap != null) {
                        val stats = measureFrame(bitmap)
                        val count = frames.incrementAndGet()
                        frameCount = count
                        lastFrameMeanLuma = stats.first
                        lastFrameDarkPercent = stats.second
                        if (stats.second >= 95.0) darkFrameCount++
                        lastFrameTimeMs = System.currentTimeMillis()
                        val old = latestBitmap
                        latestBitmap = bitmap
                        presentation?.updateFrame(bitmap, count, width, height, stats.first, stats.second)
                        if (old != null && old !== bitmap && !old.isRecycled) old.recycle()
                    }
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, mainHandler)

            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopCapture() }
            }, mainHandler)

            virtualDisplay = projection?.createVirtualDisplay(
                "ZFlip5Mirror-Capture", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, mainHandler
            )
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
            refreshCoverPresentation()
            isRunning = true
            updateNotification("屏幕采集中，来源尺寸 " + width + "×" + height)
        } catch (error: Exception) {
            updateNotification("采集启动失败：" + error.javaClass.simpleName)
            stopCapture()
        }
    }

    private fun refreshCoverPresentation() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val target = dm.displays.firstOrNull {
            it.displayId != Display.DEFAULT_DISPLAY && it.state == Display.STATE_ON
        }
        if (target == null) {
            dismissPresentation()
            updateNotification("未发现可用副显示器；等待显示器状态变化")
            return
        }
        if (presentation != null && presentationDisplayId == target.displayId) return

        dismissPresentation()
        try {
            presentation = MirrorPresentation(this, target).also { it.show() }
            presentationDisplayId = target.displayId
            presentationDisplay = target.displayId
            latestBitmap?.let {
                presentation?.updateFrame(it, frames.get(), it.width, it.height, lastFrameMeanLuma, lastFrameDarkPercent)
            }
            updateNotification("已连接副显示器 Display " + target.displayId)
        } catch (_: Exception) {
            dismissPresentation()
            updateNotification("副显示器窗口创建失败；等待状态变化")
        }
    }

    private fun dismissPresentation() {
        try { presentation?.dismiss() } catch (_: Exception) {}
        presentation = null
        presentationDisplayId = null
        presentationDisplay = -1
    }

    private fun measureFrame(bitmap: Bitmap): Pair<Double, Double> {
        val stepX = (bitmap.width / 32).coerceAtLeast(1)
        val stepY = (bitmap.height / 32).coerceAtLeast(1)
        var total = 0.0
        var dark = 0
        var samples = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16) and 0xff
                val g = (pixel shr 8) and 0xff
                val b = pixel and 0xff
                val luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
                total += luma
                if (luma < 8.0) dark++
                samples++
                x += stepX
            }
            y += stepY
        }
        if (samples == 0) return Pair(0.0, 100.0)
        return Pair(total / samples, dark * 100.0 / samples)
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val padding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + padding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        if (cropped !== padded) padded.recycle()
        return cropped
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun buildNotification(message: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID).setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("ZFlip5 Mirror").setContentText(message)
                .setContentIntent(open).setOngoing(true).build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("ZFlip5 Mirror").setContentText(message)
                .setContentIntent(open).setOngoing(true).build()
        }
    }

    private fun stopCapture() {
        if (stopping) return
        stopping = true
        isRunning = false
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        if (displayListenerRegistered) {
            try { dm.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
            displayListenerRegistered = false
        }
        dismissPresentation()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        val activeProjection = projection
        projection = null
        try { activeProjection?.stop() } catch (_: Exception) {}
        latestBitmap = null
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        if (isRunning || projection != null || displayListenerRegistered) stopCapture()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun Intent.readIntent(key: String): Intent? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(key, Intent::class.java)
        else @Suppress("DEPRECATION") (getParcelableExtra(key) as? Intent)

    private object ActivityResult { const val RESULT_OK = -1 }

    private class MirrorPresentation(context: Context, display: Display) : Presentation(context, display) {
        private lateinit var frameView: FrameView
        override fun onCreate(savedInstanceState: android.os.Bundle?) {
            super.onCreate(savedInstanceState)
            frameView = FrameView(context)
            setContentView(frameView)
        }
        fun updateFrame(bitmap: Bitmap, count: Long, w: Int, h: Int, luma: Double, darkPercent: Double) {
            if (::frameView.isInitialized) frameView.update(bitmap, count, w, h, luma, darkPercent)
        }
    }

    private class FrameView(context: Context) : View(context) {
        @Volatile private var bitmap: Bitmap? = null
        @Volatile private var caption = "等待画面帧…"
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        fun update(frame: Bitmap, count: Long, sourceW: Int, sourceH: Int, luma: Double, darkPercent: Double) {
            bitmap = frame
            caption = "帧 " + count + " · " + sourceW + "×" + sourceH + " · 亮度 " + String.format("%.1f", luma) + " · 黑像素 " + String.format("%.1f", darkPercent) + "%"
            postInvalidate()
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(0xFF101318.toInt())
            val frame = bitmap
            if (frame != null && !frame.isRecycled) {
                val scale = minOf(width.toFloat() / frame.width, height.toFloat() / frame.height)
                val dw = frame.width * scale
                val dh = frame.height * scale
                val dst = Rect(((width - dw) / 2).toInt(), ((height - dh) / 2).toInt(),
                    ((width + dw) / 2).toInt(), ((height + dh) / 2).toInt())
                canvas.drawBitmap(frame, null, dst, paint)
            } else {
                paint.color = 0xFFFFFFFF.toInt()
                paint.textSize = 18f * resources.displayMetrics.density
                canvas.drawText("等待屏幕画面…", 20f, height / 2f, paint)
            }
            paint.color = 0xCCFFFFFF.toInt()
            paint.textSize = 10f * resources.displayMetrics.density
            canvas.drawText(caption, 8f, height - 12f, paint)
        }
    }
}
