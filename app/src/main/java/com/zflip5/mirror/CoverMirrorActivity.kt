package com.zflip5.mirror

import android.app.Activity
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.os.Build
import rikka.shizuku.Shizuku

/** Hosts a SurfaceView on Samsung's logical cover display (Display 1). */
class CoverMirrorActivity : Activity() {
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var remote: IPrivilegedShell? = null
    private var bindingRequested = false
    private var surfaceReady = false
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var attached = false
    private var retries = 0
    private var touchActive = false
    private var touchRouteAccessibility = false
    private var accessibilityTouchActive = false
    private var lastShizukuFailureDetail = "尚未尝试 Shizuku 注入"
    private var touchSourceWidth = 0
    private var touchSourceHeight = 0
    private var touchPhysicalWidth = 0
    private var touchPhysicalHeight = 0
    private var touchScale = 1f
    private var touchOffsetX = 0f
    private var touchOffsetY = 0f

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(true)
            .tag("zflip5-mirror-shell-v1")
            .processNameSuffix("display_control")
            .version(15)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            bindingRequested = false
            remote = IPrivilegedShell.Stub.asInterface(service)
            scheduleAttach()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            bindingRequested = false
            attached = false
            updateStatus("镜像服务断开，正在重连……")
            scheduleAttach()
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { runOnUiThread { ensureBound() } }
    private val binderDead = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            remote = null
            bindingRequested = false
            attached = false
            updateStatus("Shizuku 已停止。")
        }
    }
    private val retry = Runnable { tryAttach() }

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
        val decor = window.peekDecorView()
        if (decor != null) decor.post { hideSystemBars() }
        scheduleAttach()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_CLOSE) {
            detachQuietly()
            finishAndRemoveTask()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(retry)
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        if (isFinishing) {
            detachQuietly()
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
        surfaceView = SurfaceView(this).apply {
            isClickable = true
            setOnTouchListener { _, event ->
                forwardCoverTouch(event)
                true
            }
        }
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            textSize = 14f
            setPadding(18, 12, 18, 12)
            text = "正在连接内屏画面……"
        }
        statusView.visibility = View.GONE
        root.addView(statusView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        setContentView(root)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                attached = false
                scheduleAttach()
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surfaceWidth = width
                surfaceHeight = height
                surfaceReady = true
                attached = false
                scheduleAttach()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                attached = false
                detachQuietly()
            }
        })
    }

    /**
     * Primary route: Shizuku shell MotionEvent injection into inner Display 0.
     * Accessibility dispatchGesture is fallback only; a successful submit is not
     * treated as proof that the target app handled the gesture.
     */
    /**
     * Single-finger touch is streamed live through AccessibilityService, matching
     * OpenCover's working folded-mirror route. Shizuku command replay is deliberately
     * not used here: an accepted shell enqueue is not proof of target-window delivery.
     */
    private fun forwardCoverTouch(event: MotionEvent) {
        if (!surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchRouteAccessibility = true
                touchActive = forwardAccessibilityTouch(event)
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchActive && !forwardAccessibilityTouch(event)) touchActive = false
            }
            MotionEvent.ACTION_UP -> {
                if (touchActive) forwardAccessibilityTouch(event)
                touchActive = false
                touchRouteAccessibility = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (touchActive) forwardAccessibilityTouch(event)
                touchActive = false
                touchRouteAccessibility = false
                accessibilityTouchActive = false
            }
        }
    }

    /** Maps cover coordinates into the mirrored inner-display rectangle for Accessibility gestures. */
    private fun forwardAccessibilityTouch(event: MotionEvent): Boolean {
        val service = MirrorTouchAccessibilityService.instance ?: return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val display = getSystemService(android.hardware.display.DisplayManager::class.java)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return false
            val mode = display.mode
            touchPhysicalWidth = mode.physicalWidth
            touchPhysicalHeight = mode.physicalHeight
            val logical = android.util.DisplayMetrics()
            display.getRealMetrics(logical)
            touchSourceWidth = logical.widthPixels
            touchSourceHeight = logical.heightPixels
            if (touchPhysicalWidth <= 0 || touchPhysicalHeight <= 0 ||
                touchSourceWidth <= 0 || touchSourceHeight <= 0) return false
            // SurfaceControl mirrors physical-mode pixels; Accessibility gestures use
            // the logical display coordinate space. Convert between them explicitly.
            touchScale = minOf(
                surfaceWidth.toFloat() / touchPhysicalWidth,
                surfaceHeight.toFloat() / touchPhysicalHeight
            )
            touchOffsetX = (surfaceWidth - touchPhysicalWidth * touchScale) / 2f
            touchOffsetY = (surfaceHeight - touchPhysicalHeight * touchScale) / 2f
        }
        if (touchScale <= 0f || touchSourceWidth <= 0 || touchSourceHeight <= 0 ||
            touchPhysicalWidth <= 0 || touchPhysicalHeight <= 0) return false
        val physicalX = ((event.x - touchOffsetX) / touchScale)
            .coerceIn(0f, (touchPhysicalWidth - 1).toFloat())
        val physicalY = ((event.y - touchOffsetY) / touchScale)
            .coerceIn(0f, (touchPhysicalHeight - 1).toFloat())
        val sx = (physicalX * touchSourceWidth / touchPhysicalWidth)
            .coerceIn(0f, (touchSourceWidth - 1).toFloat())
        val sy = (physicalY * touchSourceHeight / touchPhysicalHeight)
            .coerceIn(0f, (touchSourceHeight - 1).toFloat())
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val inside = event.x >= touchOffsetX &&
                    event.y >= touchOffsetY &&
                    event.x < touchOffsetX + touchPhysicalWidth * touchScale &&
                    event.y < touchOffsetY + touchPhysicalHeight * touchScale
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

    private fun showAccessibilitySubmitted() {
        handler.removeCallbacks(hideTouchStatus)
        updateStatus(
            "Shizuku 注入失败：$lastShizukuFailureDetail\\n" +
            "无障碍手势已提交，正在等待系统回调……"
        )
    }

    private fun showTouchFailure(bridge: IPrivilegedShell) {
        handler.removeCallbacks(hideTouchStatus)
        val detail = runCatching { bridge.getTouchStatus() }.getOrDefault("系统未返回注入结果")
        updateStatus("触摸未通过系统确认：$detail")
    }

    private val hideTouchStatus = Runnable {
        if (::statusView.isInitialized && attached) statusView.visibility = View.GONE
    }

    private fun showTouchDelivered(bridge: IPrivilegedShell) {
        handler.removeCallbacks(hideTouchStatus)
        val detail = runCatching { bridge.getTouchStatus() }.getOrDefault("系统未返回注入结果")
        updateStatus("触摸事件已进入异步输入队列：$detail；目标应用执行结果未确认")
        handler.postDelayed(hideTouchStatus, 1_300L)
    }

    private fun hideSystemBars() {
        val decor = window.peekDecorView() ?: return
        if (!decor.isAttachedToWindow) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = decor.windowInsetsController
            controller?.hide(WindowInsets.Type.systemBars())
            controller?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    private fun ensureBound() {
        if (!Shizuku.pingBinder()) {
            updateStatus("等待 Shizuku 服务……")
            return
        }
        if (remote != null || bindingRequested) return
        if (runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED) != PackageManager.PERMISSION_GRANTED) {
            updateStatus("缺少 Shizuku 授权，请返回主应用完成授权。")
            return
        }
        try {
            bindingRequested = true
            Shizuku.bindUserService(args, connection)
            updateStatus("正在连接显示镜像服务……")
        } catch (t: Throwable) {
            bindingRequested = false
            updateStatus("连接服务失败：${t.javaClass.simpleName}: ${t.message}")
            retryAttachLater()
        }
    }

    private fun scheduleAttach() {
        handler.removeCallbacks(retry)
        handler.post(retry)
    }

    private fun tryAttach() {
        if (isFinishing || isDestroyed || attached) return
        if (!surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0) {
            retryAttachLater("等待外屏 Surface……")
            return
        }
        val bridge = remote
        if (bridge == null) {
            ensureBound()
            retryAttachLater("等待镜像服务连接……")
            return
        }
        try {
            val result = bridge.attachCoverSurface(surfaceView.surfaceControl, surfaceWidth, surfaceHeight)
            updateStatus(result)
            if (result.startsWith("内屏画面镜像已附加")) {
                attached = true
                retries = 0
                statusView.postDelayed({ statusView.visibility = View.GONE }, 900L)
            } else {
                attached = false
                retryAttachLater()
            }
        } catch (t: Throwable) {
            attached = false
            updateStatus("画面附加失败：${t.javaClass.simpleName}: ${t.message}")
            retryAttachLater()
        }
    }

    private fun retryAttachLater(message: String? = null) {
        if (message != null) updateStatus(message)
        retries++
        if (retries <= 50) handler.postDelayed(retry, 100L)
    }

    private fun detachQuietly() {
        runCatching { remote?.detachCoverSurface() }
    }

    // Keep the mirror unobstructed: no status banners or touch-result text over the image.
    private fun updateStatus(message: String) = Unit

    companion object {
        const val ACTION_SHOW = "com.zflip5.mirror.action.SHOW_COVER_MIRROR"
        const val ACTION_CLOSE = "com.zflip5.mirror.action.CLOSE_COVER_MIRROR"
    }
}
