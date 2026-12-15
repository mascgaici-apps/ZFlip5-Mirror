package com.zflip5.mirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.content.pm.ServiceInfo

/**
 * Owns one user-consented MediaProjection session and renders the captured
 * primary (inner) display into the Surface supplied by CoverMirrorActivity.
 *
 * Android 14+ requires a fresh consent token and exactly one createVirtualDisplay()
 * call per projection instance. Surface changes are handled with setSurface().
 */
class MirrorProjectionService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var outputSurface: Surface? = null
    private var outputWidth = 0
    private var outputHeight = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startProjection(intent)
            ACTION_ATTACH_SURFACE -> receiveSurface(intent)
            ACTION_DETACH_SURFACE -> detachSurface()
            ACTION_STOP -> {
                stopProjection()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startProjection(intent: Intent) {
        if (projection != null) return
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != RESULT_OK || resultData == null) {
            Log.e(TAG, "Missing or invalid MediaProjection consent result")
            stopSelf()
            return
        }

        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
                ?: run {
                    Log.e(TAG, "System returned no MediaProjection token")
                    stopSelf()
                    return
                }
            projection = mediaProjection
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped by system or user")
                    releaseVirtualDisplay()
                    projection = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            projectionCallback = callback
            mediaProjection.registerCallback(callback, android.os.Handler(mainLooper))
            if (outputSurface?.isValid == true) createVirtualDisplayOnce()
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to start MediaProjection", t)
            stopProjection()
            stopSelf()
        }
    }

    private fun receiveSurface(intent: Intent) {
        val newSurface = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_SURFACE, Surface::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_SURFACE)
        } ?: return
        val width = intent.getIntExtra(EXTRA_WIDTH, 0)
        val height = intent.getIntExtra(EXTRA_HEIGHT, 0)
        if (!newSurface.isValid || width <= 0 || height <= 0) return

        val oldSurface = outputSurface
        outputSurface = newSurface
        outputWidth = width
        outputHeight = height
        val currentDisplay = virtualDisplay
        if (currentDisplay != null) {
            runCatching {
                // The virtual display keeps the captured inner-screen resolution.
                // TextureView scales that buffer to the cover-screen aspect-fit region.
                currentDisplay.setSurface(newSurface)
            }.onFailure { Log.e(TAG, "Unable to replace projection output surface", it) }
            if (oldSurface !== newSurface) runCatching { oldSurface?.release() }
        } else if (projection != null) {
            createVirtualDisplayOnce()
        }
    }

    private fun createVirtualDisplayOnce() {
        val mediaProjection = projection ?: return
        val surface = outputSurface?.takeIf { it.isValid } ?: return
        if (virtualDisplay != null) return

        val display = getSystemService(DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        display?.getRealMetrics(metrics)
        val sourceWidth = metrics.widthPixels.takeIf { it > 0 } ?: outputWidth
        val sourceHeight = metrics.heightPixels.takeIf { it > 0 } ?: outputHeight
        val densityDpi = metrics.densityDpi.takeIf { it > 0 } ?: resources.displayMetrics.densityDpi

        try {
            // One createVirtualDisplay call for this one-time consent token.
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "ZFlip5-Mirror-Inner-Display",
                sourceWidth,
                sourceHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                object : VirtualDisplay.Callback() {},
                android.os.Handler(mainLooper)
            )
            if (virtualDisplay == null) {
                Log.e(TAG, "MediaProjection returned a null VirtualDisplay")
                stopProjection()
                stopSelf()
            } else {
                Log.i(TAG, "Projection active: ${sourceWidth}x${sourceHeight} -> ${outputWidth}x${outputHeight}")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "createVirtualDisplay failed", t)
            stopProjection()
            stopSelf()
        }
    }

    private fun detachSurface() {
        runCatching { virtualDisplay?.setSurface(null) }
        runCatching { outputSurface?.release() }
        outputSurface = null
        outputWidth = 0
        outputHeight = 0
    }

    private fun releaseVirtualDisplay() {
        runCatching { virtualDisplay?.setSurface(null) }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { outputSurface?.release() }
        outputSurface = null
    }

    private fun stopProjection() {
        releaseVirtualDisplay()
        val current = projection
        val callback = projectionCallback
        if (current != null && callback != null) {
            runCatching { current.unregisterCallback(callback) }
        }
        projectionCallback = null
        projection = null
        runCatching { current?.stop() }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "内屏画面投射", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Z Flip5 Mirror 正在投射")
            .setContentText("内屏画面正在传送到外屏")
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopProjection()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ZFlip5MirrorProjection"
        private const val CHANNEL_ID = "zflip_mirror_projection"
        private const val NOTIFICATION_ID = 42051

        const val ACTION_START = "com.zflip5.mirror.projection.START"
        const val ACTION_ATTACH_SURFACE = "com.zflip5.mirror.projection.ATTACH_SURFACE"
        const val ACTION_DETACH_SURFACE = "com.zflip5.mirror.projection.DETACH_SURFACE"
        const val ACTION_STOP = "com.zflip5.mirror.projection.STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val EXTRA_SURFACE = "projection_surface"
        const val EXTRA_WIDTH = "projection_surface_width"
        const val EXTRA_HEIGHT = "projection_surface_height"

        private const val RESULT_OK = -1
    }
}
