package com.zflip5.mirror

import android.app.Activity
import android.content.ComponentName
import android.content.res.Configuration
import android.hardware.display.DisplayManager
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
import kotlin.math.hypot

/** Hosts a SurfaceView on Samsung's logical cover display (Display 1). */
class CoverMirrorActivity : Activity() {
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val transformPreferences by lazy { getSharedPreferences("mirror_transform", MODE_PRIVATE) }
    private val persistTransform = Runnable { persistDisplayTransform() }
    private val displayManager by lazy { getSystemService(DisplayManager::class.java) }
    private val sourceDisplayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == android.view.Display.DEFAULT_DISPLAY || displayId == COVER_DISPLAY_ID.toInt()) refreshMirrorForRotation()
        }
    }
    private var remote: IPrivilegedShell? = null
    private var shellDeathRecipient: IBinder.DeathRecipient? = null
    private var bindingRequested = false
    private var surfaceReady = false
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var attached = false
    private var retries = 0
    private var touchActive = false
    private var touchSourceWidth = 0
    private var touchSourceHeight = 0
    private var touchPhysicalWidth = 0
    private var touchPhysicalHeight = 0
    private var touchRotation = 0
    private var touchTransform: DisplayContentTransform? = null
    private var displayScale = 1f
    private var displayLeft = 0f
    private var displayTop = 0f
    private var baseFitScale = 1f
    private var displaySourceWidth = 0
    private var displaySourceHeight = 0
    // Keep the host geometry that belongs to the active transform. SurfaceView may
    // already have its new dimensions by the time a rotation callback is delivered.
    private var displayHostWidth = 0
    private var displayHostHeight = 0
    private var displayOrientationKey = "portrait"
    private var zoomFactor = 1f
    private var transformGestureActive = false
    private var suppressTouchUntilAllUp = false
    private var gestureStartSpan = 0f
    private var gestureStartScale = 1f
    private var gestureStartLeft = 0f
    private var gestureStartTop = 0f
    private var gestureStartCenterX = 0f
    private var gestureStartCenterY = 0f

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, PrivilegedShellService::class.java))
            .daemon(true)
            .tag("zflip5-mirror-shell-v1")
            .processNameSuffix("display_control")
            .version(35)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            bindingRequested = false
            if (!service.isBinderAlive || !service.pingBinder()) {
                handleShellDisconnected("Shizuku 返回了无效的显示服务连接，正在重试……")
                return
            }
            val bridge = IPrivilegedShell.Stub.asInterface(service)
            val uid = runCatching { bridge.getUid() }.getOrDefault(-1)
            if (uid != 2000 && uid != 0) {
                handleShellDisconnected("显示服务身份校验失败（UID=$uid），已拒绝使用。")
                return
            }
            shellDeathRecipient?.let { runCatching { service.unlinkToDeath(it, 0) } }
            val death = IBinder.DeathRecipient {
                handler.post { handleShellDisconnected("Shizuku 特权服务进程已退出，正在恢复……") }
            }
            shellDeathRecipient = death
            runCatching { service.linkToDeath(death, 0) }
            remote = bridge
            scheduleAttach()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            handleShellDisconnected("镜像服务已断开，正在重连……")
        }

        override fun onBindingDied(name: ComponentName) {
            handleShellDisconnected("镜像服务绑定已失效，正在重新绑定……")
        }

        override fun onNullBinding(name: ComponentName) {
            handleShellDisconnected("系统返回空的镜像服务绑定，稍后重试……")
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { runOnUiThread { ensureBound() } }
    private val binderDead = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            remote = null
            bindingRequested = false
            handleShellDisconnected("Shizuku 已停止。等待服务恢复后自动重新连接……")
        }
    }
    private val retry = Runnable { tryAttach() }
    private val lifecycleWatchdog = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || !resumed) return
            val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            if (!binderAlive) {
                if (remote != null || bindingRequested) {
                    handleShellDisconnected("Shizuku Binder 已断开，等待服务恢复……")
                }
            } else {
                val permissionGranted = runCatching {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                val bridgeAlive = remote?.let { bridge ->
                    runCatching { bridge.asBinder().isBinderAlive && bridge.asBinder().pingBinder() }.getOrDefault(false)
                } ?: false
                if (!permissionGranted) {
                    if (remote != null || bindingRequested) {
                        handleShellDisconnected("Shizuku 授权已失效，请返回主应用重新授权。")
                    }
                } else if (!bridgeAlive) {
                    if (remote != null) handleShellDisconnected("特权服务 Binder 已失效，正在重连……")
                    ensureBound()
                    if (!attached) scheduleAttach()
                }
            }
            handler.postDelayed(this, 2000L)
        }
    }
    private var resumed = false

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
        runCatching { displayManager.registerDisplayListener(sourceDisplayListener, handler) }
        resumed = true
        handler.removeCallbacks(lifecycleWatchdog)
        handler.post(lifecycleWatchdog)
        ensureBound()
        val decor = window.peekDecorView()
        if (decor != null) decor.post { hideSystemBars() }
        scheduleAttach()
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(lifecycleWatchdog)
        handler.removeCallbacks(persistTransform)
        persistDisplayTransform()
        runCatching { displayManager.unregisterDisplayListener(sourceDisplayListener) }
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshMirrorForRotation()
    }

    /** Rebuild the mirrored layer when the inner display changes orientation or geometry. */
    private fun refreshMirrorForRotation() {
        if (isFinishing || isDestroyed) return
        handler.removeCallbacks(persistTransform)
        persistDisplayTransform()
        // Tear down the previous mirror root before the host Surface is reused.
        // Rotation/display callbacks can arrive more than once for one transition;
        // every rebuild must start from a clean, single-layer state.
        attached = false
        touchActive = false
        touchTransform = null
        transformGestureActive = false
        suppressTouchUntilAllUp = false
        handler.removeCallbacks(retry)
        detachQuietly()
        handler.postDelayed(retry, 260L)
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
        resumed = false
        handler.removeCallbacks(lifecycleWatchdog)
        handler.removeCallbacks(retry)
        handler.removeCallbacks(persistTransform)
        persistDisplayTransform()
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        // Always detach and release this Activity's client binding, including system recreation.
        detachQuietly()
        shellDeathRecipient?.let { death ->
            remote?.asBinder()?.let { binder -> runCatching { binder.unlinkToDeath(death, 0) } }
        }
        shellDeathRecipient = null
        if (isFinishing) {
            // Restore Samsung's normal hinge-driven display state when the mirror session ends.
            runCatching { remote?.restoreDeviceState() }
        }
        if (bindingRequested || remote != null) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            bindingRequested = false
            remote = null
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
                if (surfaceWidth > 0 && surfaceHeight > 0 && (surfaceWidth != width || surfaceHeight != height)) {
                    handler.removeCallbacks(persistTransform)
                    persistDisplayTransform()
                }
                val geometryChanged = surfaceWidth != 0 && surfaceHeight != 0 &&
                    (surfaceWidth != width || surfaceHeight != height)
                surfaceWidth = width
                surfaceHeight = height
                surfaceReady = true
                if (geometryChanged) {
                    attached = false
                    // A resized host Surface must not retain a mirror root from its old geometry.
                    detachQuietly()
                } else {
                    attached = false
                }
                scheduleAttach()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                attached = false
                detachQuietly()
            }
        })
    }

    /** The render layer and this inverse map always share displayScale/displayLeft/displayTop. */
    private fun initializeDisplayTransform(bridge: IPrivilegedShell): Boolean {
        val viewport = runCatching { bridge.getInputViewportGeometry() }.getOrNull() ?: return false
        val rotation = viewport.getOrNull(0) ?: -1
        val width = viewport.getOrNull(1) ?: 0
        val height = viewport.getOrNull(2) ?: 0
        if (rotation !in 0..3 || width <= 0 || height <= 0) return false
        touchRotation = rotation
        touchPhysicalWidth = width
        touchPhysicalHeight = height
        touchSourceWidth = width
        touchSourceHeight = height
        displaySourceWidth = width
        displaySourceHeight = height
        displayHostWidth = surfaceWidth
        displayHostHeight = surfaceHeight
        displayOrientationKey = if (width >= height) "landscape" else "portrait"
        val fit = DisplayContentTransform.fitCenter(surfaceWidth, surfaceHeight, width, height)
        baseFitScale = fit.scale
        val zoomKey = "zoom_factor_$displayOrientationKey"
        val centerXKey = "center_x_$displayOrientationKey"
        val centerYKey = "center_y_$displayOrientationKey"
        zoomFactor = (if (transformPreferences.contains(zoomKey)) transformPreferences.getFloat(zoomKey, 1f) else transformPreferences.getFloat("zoom_factor", 1f)).coerceIn(0.5f, 4f)
        displayScale = baseFitScale * zoomFactor
        // The content center is allowed to lie outside the viewport when the
        // image is zoomed and panned. Clamping the normalized anchor to [0, 1]
        // here would pull it toward the viewport on every restore/rotation.
        val centerXFraction = (if (transformPreferences.contains(centerXKey)) transformPreferences.getFloat(centerXKey, 0.5f) else transformPreferences.getFloat("center_x", 0.5f)).coerceIn(-4f, 5f)
        val centerYFraction = (if (transformPreferences.contains(centerYKey)) transformPreferences.getFloat(centerYKey, 0.5f) else transformPreferences.getFloat("center_y", 0.5f)).coerceIn(-4f, 5f)
        val centerX = centerXFraction * surfaceWidth
        val centerY = centerYFraction * surfaceHeight
        val visible = 56f
        val contentWidth = width * displayScale
        val contentHeight = height * displayScale
        displayLeft = (centerX - contentWidth / 2f).coerceIn(visible - contentWidth, surfaceWidth - visible)
        displayTop = (centerY - contentHeight / 2f).coerceIn(visible - contentHeight, surfaceHeight - visible)
        touchTransform = null
        val restored = runCatching {
            bridge.updateMirrorTransform(displayScale, displayLeft, displayTop)
        }.getOrDefault(false)
        if (!restored) {
            displayScale = fit.scale
            displayLeft = fit.left
            displayTop = fit.top
            zoomFactor = 1f
        }
        return true
    }

    private fun currentDisplayTransform(): DisplayContentTransform? {
        if (displaySourceWidth <= 0 || displaySourceHeight <= 0 ||
            surfaceWidth <= 0 || surfaceHeight <= 0 || displayScale <= 0f
        ) return null
        return DisplayContentTransform(
            displaySourceWidth, displaySourceHeight, surfaceWidth, surfaceHeight,
            displayScale, displayLeft, displayTop
        )
    }

    private fun forwardCoverTouch(event: MotionEvent) {
        if (!surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0) return
        val bridge = remote ?: run {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) ensureBound()
            return
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val binderReady = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            val permissionReady = runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            if (!binderReady || !permissionReady) {
                handleShellDisconnected(if (!binderReady) "Shizuku Binder 已断开，正在恢复……" else "Shizuku 授权已失效，请重新授权。")
                return
            }
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    if (touchActive) cancelCurrentInnerTouch(bridge, event)
                    touchActive = false
                    touchTransform = null
                    suppressTouchUntilAllUp = true
                    transformGestureActive = true
                    captureTransformGesture(event)
                }
                return
            }
            MotionEvent.ACTION_MOVE -> {
                if (transformGestureActive && event.pointerCount >= 2) {
                    updateTransformGesture(bridge, event)
                    return
                }
                if (suppressTouchUntilAllUp) return
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (transformGestureActive && event.pointerCount - 1 < 2) transformGestureActive = false
                return
            }
            MotionEvent.ACTION_UP -> {
                if (suppressTouchUntilAllUp) {
                    suppressTouchUntilAllUp = false
                    transformGestureActive = false
                    touchActive = false
                    touchTransform = null
                    return
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (suppressTouchUntilAllUp) {
                    suppressTouchUntilAllUp = false
                    transformGestureActive = false
                    touchActive = false
                    touchTransform = null
                    return
                }
            }
        }
        if (suppressTouchUntilAllUp || event.pointerCount != 1) return
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (displaySourceWidth <= 0 || displaySourceHeight <= 0) {
                if (!initializeDisplayTransform(bridge)) return
            } else {
                val viewport = runCatching { bridge.getInputViewportGeometry() }.getOrNull()
                val width = viewport?.getOrNull(1) ?: 0
                val height = viewport?.getOrNull(2) ?: 0
                if (width != displaySourceWidth || height != displaySourceHeight) {
                    if (!initializeDisplayTransform(bridge)) return
                }
            }
            touchTransform = currentDisplayTransform()
        }
        val transform = touchTransform ?: return
        val action = event.actionMasked
        val mapped = transform.mapCoverPoint(event.x, event.y, clampToContent = action != MotionEvent.ACTION_DOWN)
        if (mapped == null) {
            if (action == MotionEvent.ACTION_DOWN) touchActive = false
            return
        }
        if (action == MotionEvent.ACTION_DOWN) touchActive = true
        if (!touchActive) return
        val accepted = runCatching {
            bridge.sendTouchEvent(
                action, mapped.first, mapped.second,
                event.x, event.y, surfaceWidth, surfaceHeight,
                touchRotation, touchPhysicalWidth, touchPhysicalHeight,
                touchSourceWidth, touchSourceHeight,
                event.downTime, event.eventTime
            )
        }.getOrDefault(false)
        if (!accepted && action == MotionEvent.ACTION_DOWN) touchActive = false
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touchActive = false
            touchTransform = null
        }
    }

    private fun cancelCurrentInnerTouch(bridge: IPrivilegedShell, event: MotionEvent) {
        val transform = touchTransform ?: return
        val mapped = transform.mapCoverPoint(event.getX(0), event.getY(0), clampToContent = true) ?: return
        runCatching {
            bridge.sendTouchEvent(
                MotionEvent.ACTION_CANCEL, mapped.first, mapped.second,
                event.getX(0), event.getY(0), surfaceWidth, surfaceHeight,
                touchRotation, touchPhysicalWidth, touchPhysicalHeight,
                touchSourceWidth, touchSourceHeight,
                event.downTime, event.eventTime
            )
        }
    }

    private fun captureTransformGesture(event: MotionEvent) {
        if (event.pointerCount < 2) return
        val x0 = event.getX(0)
        val y0 = event.getY(0)
        val x1 = event.getX(1)
        val y1 = event.getY(1)
        gestureStartSpan = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat().coerceAtLeast(1f)
        gestureStartCenterX = (x0 + x1) / 2f
        gestureStartCenterY = (y0 + y1) / 2f
        gestureStartScale = displayScale
        gestureStartLeft = displayLeft
        gestureStartTop = displayTop
    }

    private fun updateTransformGesture(bridge: IPrivilegedShell, event: MotionEvent) {
        if (event.pointerCount < 2 || gestureStartSpan <= 0f || baseFitScale <= 0f) return
        val x0 = event.getX(0)
        val y0 = event.getY(0)
        val x1 = event.getX(1)
        val y1 = event.getY(1)
        val span = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat().coerceAtLeast(1f)
        val centerX = (x0 + x1) / 2f
        val centerY = (y0 + y1) / 2f
        val ratio = span / gestureStartSpan
        val nextScale = (gestureStartScale * ratio).coerceIn(baseFitScale * 0.5f, baseFitScale * 4f)
        val actualRatio = nextScale / gestureStartScale
        var nextLeft = centerX - (gestureStartCenterX - gestureStartLeft) * actualRatio
        var nextTop = centerY - (gestureStartCenterY - gestureStartTop) * actualRatio
        val visible = 56f
        val contentWidth = displaySourceWidth * nextScale
        val contentHeight = displaySourceHeight * nextScale
        nextLeft = nextLeft.coerceIn(visible - contentWidth, surfaceWidth - visible)
        nextTop = nextTop.coerceIn(visible - contentHeight, surfaceHeight - visible)
        if (bridge.updateMirrorTransform(nextScale, nextLeft, nextTop)) {
            displayScale = nextScale
            zoomFactor = (displayScale / baseFitScale).coerceIn(0.5f, 4f)
            handler.removeCallbacks(persistTransform)
            handler.postDelayed(persistTransform, 350L)
            displayLeft = nextLeft
            displayTop = nextTop
        }
    }

    private fun persistDisplayTransform() {
        if (displayHostWidth <= 0 || displayHostHeight <= 0 || displaySourceWidth <= 0 || displaySourceHeight <= 0 || baseFitScale <= 0f) return
        // Persist against the geometry used to calculate this transform, never the
        // possibly already-rotated SurfaceView dimensions. Store portrait and
        // landscape independently so each orientation returns to its own anchor.
        val centerX = (displayLeft + displaySourceWidth * displayScale / 2f) / displayHostWidth
        val centerY = (displayTop + displaySourceHeight * displayScale / 2f) / displayHostHeight
        transformPreferences.edit()
            .putFloat("zoom_factor_$displayOrientationKey", zoomFactor.coerceIn(0.5f, 4f))
            .putFloat("center_x_$displayOrientationKey", centerX.coerceIn(-4f, 5f))
            .putFloat("center_y_$displayOrientationKey", centerY.coerceIn(-4f, 5f))
            .apply()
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
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            updateStatus("等待 Shizuku Binder 恢复……")
            bindingRequested = false
            return
        }
        val current = remote
        if (current != null && runCatching { current.asBinder().isBinderAlive && current.asBinder().pingBinder() }.getOrDefault(false)) return
        remote = null
        if (bindingRequested) return
        if (runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED) != PackageManager.PERMISSION_GRANTED) {
            updateStatus("Shizuku 授权已失效，请返回主应用重新授权。")
            return
        }
        try {
            bindingRequested = true
            Shizuku.bindUserService(args, connection)
            updateStatus("正在连接 Shizuku 特权显示服务……")
        } catch (t: Throwable) {
            bindingRequested = false
            updateStatus("连接服务失败：${t.javaClass.simpleName}: ${t.message}")
            retryAttachLater()
        }
    }

    private fun handleShellDisconnected(message: String) {
        shellDeathRecipient?.let { death ->
            remote?.asBinder()?.let { binder -> runCatching { binder.unlinkToDeath(death, 0) } }
        }
        remote = null
        runCatching { Shizuku.unbindUserService(args, connection, true) }
        bindingRequested = false
        attached = false
        shellDeathRecipient = null
        updateStatus(message)
        handler.removeCallbacks(retry)
        if (!isFinishing && !isDestroyed) handler.postDelayed(retry, 900L)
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
                initializeDisplayTransform(bridge)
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
        retries = (retries + 1).coerceAtMost(6)
        val delay = (100L shl (retries - 1)).coerceAtMost(3200L)
        if (resumed && !isFinishing && !isDestroyed) handler.postDelayed(retry, delay)
    }

    private fun detachQuietly() {
        runCatching { remote?.detachCoverSurface() }
    }

    // Keep the mirror unobstructed: no status banners or touch-result text over the image.
    private fun updateStatus(message: String) = Unit

    companion object {
        private const val COVER_DISPLAY_ID = 1
        const val ACTION_SHOW = "com.zflip5.mirror.action.SHOW_COVER_MIRROR"
        const val ACTION_CLOSE = "com.zflip5.mirror.action.CLOSE_COVER_MIRROR"
    }
}
