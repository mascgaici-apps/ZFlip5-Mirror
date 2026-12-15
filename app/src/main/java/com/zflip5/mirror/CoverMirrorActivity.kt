package com.zflip5.mirror

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.Surface
import android.widget.FrameLayout
import android.widget.TextView
import android.os.Build
import rikka.shizuku.Shizuku

/** Displays the MediaProjection stream on Samsung's logical cover display (Display 1). */
class CoverMirrorActivity : Activity(), TextureView.SurfaceTextureListener {
    private lateinit var textureView: TextureView
    private lateinit var statusView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var remote: IPrivilegedShell? = null
    private var bindingRequested = false
    private var surfaceReady = false
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var projectionSurface: Surface? = null
    private var attached = false
    private var retries = 0
    private var touchActive = false
    private var accessibilityTouchActive = false
    private var touchSourceWidth = 0
    private var touchSourceHeight = 0
    private var touchScale = 1f
    private var touchOffsetX = 0f
    private var touchOffsetY = 0f

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(true)
            .tag("zflip5-mirror-shell-v1")
            .processNameSuffix("display_control")
            .version(16)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            bindingRequested = false
            remote = IPrivilegedShell.Stub.asInterface(service)
        }
        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            bindingRequested = false
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { runOnUiThread { ensureBound() } }
    private val binderDead = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            remote = null
            bindingRequested = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == ACTION_CLOSE) {
            finishAndRemoveTask()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        ensureBound()
    }

    override fun onResume() {
        super.onResume()
        window.peekDecorView()?.post { hideSystemBars() }
        scheduleAttach()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_CLOSE) {
            detachProjectionSurface()
            finishAndRemoveTask()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        if (isFinishing) {
            detachProjectionSurface()
            runCatching {
                startService(Intent(this, MirrorProjectionService::class.java).setAction(MirrorProjectionService.ACTION_STOP))
            }
            // Restore Samsung's normal hinge-driven display state when the mirror session ends.
            runCatching { remote?.restoreDeviceState() }
            if (bindingRequested || remote != null) {
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
        }
        super.onDestroy()
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        textureView = TextureView(this).apply {
            isOpaque = true
            // View dispatches OnTouchListener only for clickable/long-clickable views.
            // TextureView defaults to neither, which silently drops every cover touch.
            isClickable = true
            isLongClickable = true
            isFocusable = true
            surfaceTextureListener = this@CoverMirrorActivity
            setOnTouchListener { _, event ->
                forwardCoverTouch(event)
                true
            }
        }
        root.addView(textureView, FrameLayout.LayoutParams(-1, -1))
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            textSize = 14f
            setPadding(18, 12, 18, 12)
            visibility = View.GONE
        }
        root.addView(statusView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        setContentView(root)
        if (textureView.isAvailable) {
            onSurfaceTextureAvailable(textureView.surfaceTexture!!, textureView.width, textureView.height)
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        surfaceReady = width > 0 && height > 0
        val metrics = android.util.DisplayMetrics()
        runCatching {
            getSystemService(android.hardware.display.DisplayManager::class.java)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY)?.getRealMetrics(metrics)
        }
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            surface.setDefaultBufferSize(metrics.widthPixels, metrics.heightPixels)
            applyAspectFitTransform(metrics.widthPixels, metrics.heightPixels)
        }
        projectionSurface = Surface(surface)
        attached = false
        scheduleAttach()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        val metrics = android.util.DisplayMetrics()
        runCatching {
            getSystemService(android.hardware.display.DisplayManager::class.java)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY)?.getRealMetrics(metrics)
        }
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            // TextureView resets its producer buffer when its bounds change. Restore the
            // source-display buffer size or the mirrored frame and touch map diverge.
            surface.setDefaultBufferSize(metrics.widthPixels, metrics.heightPixels)
            applyAspectFitTransform(metrics.widthPixels, metrics.heightPixels)
        }
        attached = false
        scheduleAttach()
    }

    private fun applyAspectFitTransform(sourceWidth: Int, sourceHeight: Int) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0 || sourceWidth <= 0 || sourceHeight <= 0) return
        val scale = minOf(surfaceWidth.toFloat() / sourceWidth, surfaceHeight.toFloat() / sourceHeight)
        val left = (surfaceWidth - sourceWidth * scale) / 2f
        val top = (surfaceHeight - sourceHeight * scale) / 2f
        val imageRect = RectF(left, top, left + sourceWidth * scale, top + sourceHeight * scale)
        val sourceRect = RectF(0f, 0f, sourceWidth.toFloat(), sourceHeight.toFloat())
        textureView.setTransform(Matrix().apply {
            setRectToRect(sourceRect, imageRect, Matrix.ScaleToFit.FILL)
        })
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        surfaceReady = false
        attached = false
        detachProjectionSurface()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun detachProjectionSurface() {
        runCatching {
            startService(Intent(this, MirrorProjectionService::class.java).setAction(MirrorProjectionService.ACTION_DETACH_SURFACE))
        }
        runCatching { projectionSurface?.release() }
        projectionSurface = null
    }

    private fun scheduleAttach() {
        handler.removeCallbacksAndMessages(null)
        handler.post { tryAttach() }
    }

    private fun tryAttach() {
        if (isFinishing || isDestroyed || attached) return
        val surface = projectionSurface
        if (!surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0 || surface == null || !surface.isValid) {
            retryAttachLater()
            return
        }
        try {
            val attach = Intent(this, MirrorProjectionService::class.java).apply {
                action = MirrorProjectionService.ACTION_ATTACH_SURFACE
                putExtra(MirrorProjectionService.EXTRA_SURFACE, surface)
                putExtra(MirrorProjectionService.EXTRA_WIDTH, surfaceWidth)
                putExtra(MirrorProjectionService.EXTRA_HEIGHT, surfaceHeight)
            }
            startService(attach)
            attached = true
            retries = 0
        } catch (_: Throwable) {
            attached = false
            retryAttachLater()
        }
    }

    private fun retryAttachLater() {
        retries++
        if (retries <= 50) handler.postDelayed({ tryAttach() }, 150L)
    }

    /**
     * One-finger touch is streamed as a continuous Accessibility gesture onto Display 0.
     * Coordinates are mapped into the logical source display, preserving the centered
     * aspect-fit image region rather than stretching the source to the cover screen.
     */
    private fun forwardCoverTouch(event: MotionEvent) {
        if (!surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> touchActive = forwardAccessibilityTouch(event)
            MotionEvent.ACTION_MOVE -> {
                if (touchActive && !forwardAccessibilityTouch(event)) touchActive = false
            }
            MotionEvent.ACTION_UP -> {
                if (touchActive) forwardAccessibilityTouch(event)
                touchActive = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (touchActive) forwardAccessibilityTouch(event)
                touchActive = false
                accessibilityTouchActive = false
            }
        }
    }

    private fun forwardAccessibilityTouch(event: MotionEvent): Boolean {
        val service = MirrorTouchAccessibilityService.instance ?: return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val display = getSystemService(android.hardware.display.DisplayManager::class.java)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return false
            val metrics = android.util.DisplayMetrics()
            display.getRealMetrics(metrics)
            touchSourceWidth = metrics.widthPixels
            touchSourceHeight = metrics.heightPixels
            if (touchSourceWidth <= 0 || touchSourceHeight <= 0) return false
            touchScale = minOf(
                surfaceWidth.toFloat() / touchSourceWidth,
                surfaceHeight.toFloat() / touchSourceHeight
            )
            touchOffsetX = (surfaceWidth - touchSourceWidth * touchScale) / 2f
            touchOffsetY = (surfaceHeight - touchSourceHeight * touchScale) / 2f
        }
        if (touchScale <= 0f || touchSourceWidth <= 0 || touchSourceHeight <= 0) return false
        val sx = ((event.x - touchOffsetX) / touchScale)
            .coerceIn(0f, (touchSourceWidth - 1).toFloat())
        val sy = ((event.y - touchOffsetY) / touchScale)
            .coerceIn(0f, (touchSourceHeight - 1).toFloat())
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val inside = event.x >= touchOffsetX && event.y >= touchOffsetY &&
                    event.x < touchOffsetX + touchSourceWidth * touchScale &&
                    event.y < touchOffsetY + touchSourceHeight * touchScale
                accessibilityTouchActive = inside && service.forwardTouch(MotionEvent.ACTION_DOWN, sx, sy)
                accessibilityTouchActive
            }
            MotionEvent.ACTION_MOVE -> accessibilityTouchActive &&
                service.forwardTouch(MotionEvent.ACTION_MOVE, sx, sy)
            MotionEvent.ACTION_UP -> {
                val active = accessibilityTouchActive
                if (active) service.forwardTouch(MotionEvent.ACTION_UP, sx, sy)
                accessibilityTouchActive = false
                active
            }
            MotionEvent.ACTION_CANCEL -> {
                val active = accessibilityTouchActive
                if (active) service.forwardTouch(MotionEvent.ACTION_CANCEL, sx, sy)
                accessibilityTouchActive = false
                active
            }
            else -> false
        }
    }

    private fun hideSystemBars() {
        val decor = window.peekDecorView() ?: return
        if (!decor.isAttachedToWindow) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            decor.windowInsetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    private fun ensureBound() {
        if (!Shizuku.pingBinder()) return
        if (remote != null || bindingRequested) return
        if (runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED) != PackageManager.PERMISSION_GRANTED) return
        try {
            bindingRequested = true
            Shizuku.bindUserService(args, connection)
        } catch (_: Throwable) {
            bindingRequested = false
        }
    }

    companion object {
        const val ACTION_SHOW = "com.zflip5.mirror.action.SHOW_COVER_MIRROR"
        const val ACTION_CLOSE = "com.zflip5.mirror.action.CLOSE_COVER_MIRROR"
    }
}
