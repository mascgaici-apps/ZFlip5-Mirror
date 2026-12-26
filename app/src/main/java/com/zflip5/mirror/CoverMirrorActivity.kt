package com.zflip5.mirror

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
            // SurfaceControl matrix/position updates can also produce display callbacks.
            // Only verify the source viewport; never rebuild merely because a callback fired.
            if (displayId == android.view.Display.DEFAULT_DISPLAY) scheduleGeometryCheck()
        }
    }
    private var remote: IPrivilegedShell? = null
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
    private var lockedTouchGestureActive = false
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

    private var tileReceiverRegistered = false
    private val tileControlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val requested = intent?.getStringExtra(EXTRA_TILE_COMMAND)
            val bridge = remote
            var message = "镜像控制命令无效"
            val success = runCatching {
                if (isFinishing || isDestroyed || !attached || !surfaceReady ||
                    bridge == null || !bridge.hasActiveMirror()
                ) {
                    message = "当前没有可控制的镜像窗口，请先启动镜像"
                    false
                } else if (touchActive || transformGestureActive || lockedTouchGestureActive) {
                    message = "请先抬起手指，再执行窗口控制"
                    false
                } else {
                    when (requested) {
                        "lock" -> {
                            val applied = bridge.setMirrorWindowLocked(true) && bridge.isMirrorWindowLocked()
                            message = if (applied) "镜像窗口已固定；双指操作将传给内屏" else "固定失败，请重试"
                            applied
                        }
                        "unlock" -> {
                            val applied = bridge.setMirrorWindowLocked(false) && !bridge.isMirrorWindowLocked()
                            message = if (applied) "已取消窗口固定" else "取消固定失败，请重试"
                            applied
                        }
                        "reset" -> {
                            val applied = bridge.resetMirrorTransform()
                            if (applied) {
                                handler.removeCallbacks(persistTransform)
                                transformPreferences.edit().clear().apply()
                                val synced = syncDisplayTransformFromBridge(bridge)
                                message = if (synced) "镜像窗口已还原到初始位置和大小" else "已还原窗口；触控变换同步失败"
                                applied && synced
                            } else {
                                message = "还原失败，请确认镜像窗口仍有效"
                                false
                            }
                        }
                        else -> false
                    }
                }
            }.onFailure {
                message = "控制命令异常：${it.javaClass.simpleName}"
                android.util.Log.e("CoverMirrorActivity", "Tile control failed: $requested", it)
            }.getOrDefault(false)

            android.util.Log.i(
                "ZFlip5MirrorTile",
                "command=${requested} success=${success} attached=${attached} serviceLocked=${runCatching { bridge?.isMirrorWindowLocked() ?: false }.getOrDefault(false)} result=${message}"
            )
            setResultCode(if (success) Activity.RESULT_OK else Activity.RESULT_CANCELED)
            setResultData(message)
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
    private val geometryCheck = Runnable { verifySourceGeometry() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == ACTION_CLOSE) {
            finishAndRemoveTask()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        registerTileControlReceiver()
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        ensureBound()
    }

    // Keep the private tile receiver alive for the whole mirror Activity lifetime.
    // Multi-display task visibility changes must not silently disable the control tiles.
    private fun registerTileControlReceiver() {
        if (tileReceiverRegistered) return
        val filter = IntentFilter(ACTION_TILE_CONTROL)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(tileControlReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(tileControlReceiver, filter)
        }
        tileReceiverRegistered = true
    }

    private fun unregisterTileControlReceiver() {
        if (!tileReceiverRegistered) return
        runCatching { unregisterReceiver(tileControlReceiver) }
        tileReceiverRegistered = false
    }

    override fun onResume() {
        super.onResume()
        runCatching { displayManager.registerDisplayListener(sourceDisplayListener, handler) }
        val decor = window.peekDecorView()
        if (decor != null) decor.post { hideSystemBars() }
        scheduleAttach()
    }

    override fun onPause() {
        handler.removeCallbacks(persistTransform)
        persistDisplayTransform()
        runCatching { displayManager.unregisterDisplayListener(sourceDisplayListener) }
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshMirrorForRotation()
    }

    /** Debounce callbacks and rebuild only when InputDispatcher geometry really changed. */
    private fun refreshMirrorForRotation() = scheduleGeometryCheck()

    private fun scheduleGeometryCheck() {
        if (isFinishing || isDestroyed) return
        handler.removeCallbacks(geometryCheck)
        handler.postDelayed(geometryCheck, 180L)
    }

    private fun verifySourceGeometry() {
        if (!attached || isFinishing || isDestroyed) return
        // Do not tear down the image in the middle of a pinch/drag. Recheck after it ends.
        if (transformGestureActive || touchActive) {
            handler.postDelayed(geometryCheck, 220L)
            return
        }
        val bridge = remote ?: return
        val viewport = runCatching { bridge.getInputViewportGeometry() }.getOrNull() ?: return
        val width = viewport.getOrNull(1) ?: 0
        val height = viewport.getOrNull(2) ?: 0
        val rotation = viewport.getOrNull(0) ?: -1
        if (width <= 0 || height <= 0 || rotation !in 0..3) return
        if (width == displaySourceWidth && height == displaySourceHeight && rotation == touchRotation) return

        android.util.Log.w(
            "ZFlip5MirrorSurface",
            "source geometry changed old=${displaySourceWidth}x${displaySourceHeight}/r${touchRotation} new=${width}x${height}/r${rotation}; rebuilding"
        )
        handler.removeCallbacks(persistTransform)
        persistDisplayTransform()
        attached = false
        touchActive = false
        touchTransform = null
        lockedTouchGestureActive = false
        transformGestureActive = false
        suppressTouchUntilAllUp = false
        displaySourceWidth = 0
        displaySourceHeight = 0
        displayHostWidth = 0
        displayHostHeight = 0
        touchRotation = -1
        handler.removeCallbacks(retry)
        detachQuietly(preserveLock = true)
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
        handler.removeCallbacks(retry)
        handler.removeCallbacks(geometryCheck)
        handler.removeCallbacks(persistTransform)
        persistDisplayTransform()
        unregisterTileControlReceiver()
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        // Always detach on Activity destruction, including system recreation and
        // display/task teardown. Otherwise a SurfaceControl child can outlive its host.
        detachQuietly(preserveLock = !isFinishing)
        if (isFinishing) {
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
                val geometryChanged = surfaceWidth > 0 && surfaceHeight > 0 &&
                    (surfaceWidth != width || surfaceHeight != height)
                if (geometryChanged) {
                    android.util.Log.w(
                        "ZFlip5MirrorSurface",
                        "host Surface size changed old=${surfaceWidth}x${surfaceHeight} new=${width}x${height}; rebuilding"
                    )
                    handler.removeCallbacks(persistTransform)
                    persistDisplayTransform()
                    attached = false
                    touchActive = false
                    touchTransform = null
                    lockedTouchGestureActive = false
                    transformGestureActive = false
                    suppressTouchUntilAllUp = false
                    displaySourceWidth = 0
                    displaySourceHeight = 0
                    displayHostWidth = 0
                    displayHostHeight = 0
                    touchRotation = -1
                    // Only a real host-size change invalidates the attached mirror.
                    detachQuietly(preserveLock = true)
                }
                surfaceWidth = width
                surfaceHeight = height
                surfaceReady = true
                if (!attached) scheduleAttach()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                android.util.Log.w("ZFlip5MirrorSurface", "host Surface destroyed")
                surfaceReady = false
                attached = false
                touchActive = false
                touchTransform = null
                lockedTouchGestureActive = false
                transformGestureActive = false
                suppressTouchUntilAllUp = false
                detachQuietly(preserveLock = true)
            }
        })
    }

    /** The render layer and this inverse map always share displayScale/displayLeft/displayTop. */
    private fun initializeDisplayTransform(bridge: IPrivilegedShell): Boolean {
        val state = runCatching { bridge.getMirrorTransform() }.getOrNull() ?: return false
        if (state.size < 8) return false
        val width = state[0].toInt()
        val height = state[1].toInt()
        val hostWidth = state[2].toInt()
        val hostHeight = state[3].toInt()
        val rotation = state[7].toInt()
        if (width <= 0 || height <= 0 || hostWidth <= 0 || hostHeight <= 0 ||
            hostWidth != surfaceWidth || hostHeight != surfaceHeight || rotation !in 0..3
        ) return false

        touchRotation = rotation
        touchPhysicalWidth = width
        touchPhysicalHeight = height
        touchSourceWidth = width
        touchSourceHeight = height
        displaySourceWidth = width
        displaySourceHeight = height
        displayHostWidth = hostWidth
        displayHostHeight = hostHeight
        displayOrientationKey = if (width >= height) "landscape" else "portrait"
        val fit = DisplayContentTransform.fitCenter(hostWidth, hostHeight, width, height)
        baseFitScale = fit.scale
        val zoomKey = "zoom_factor_$displayOrientationKey"
        val centerXKey = "center_x_$displayOrientationKey"
        val centerYKey = "center_y_$displayOrientationKey"
        zoomFactor = (if (transformPreferences.contains(zoomKey)) transformPreferences.getFloat(zoomKey, 1f) else transformPreferences.getFloat("zoom_factor", 1f)).coerceIn(0.5f, 4f)
        displayScale = baseFitScale * zoomFactor
        val centerXFraction = (if (transformPreferences.contains(centerXKey)) transformPreferences.getFloat(centerXKey, 0.5f) else transformPreferences.getFloat("center_x", 0.5f)).coerceIn(-4f, 5f)
        val centerYFraction = (if (transformPreferences.contains(centerYKey)) transformPreferences.getFloat(centerYKey, 0.5f) else transformPreferences.getFloat("center_y", 0.5f)).coerceIn(-4f, 5f)
        val centerX = centerXFraction * hostWidth
        val centerY = centerYFraction * hostHeight
        val visible = 56f
        val contentWidth = width * displayScale
        val contentHeight = height * displayScale
        displayLeft = (centerX - contentWidth / 2f).coerceIn(visible - contentWidth, hostWidth - visible)
        displayTop = (centerY - contentHeight / 2f).coerceIn(visible - contentHeight, hostHeight - visible)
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
            displayHostWidth <= 0 || displayHostHeight <= 0 ||
            surfaceWidth != displayHostWidth || surfaceHeight != displayHostHeight ||
            displayScale <= 0f
        ) return null
        return DisplayContentTransform(
            displaySourceWidth, displaySourceHeight, displayHostWidth, displayHostHeight,
            displayScale, displayLeft, displayTop
        )
    }

    private fun forwardCoverTouch(event: MotionEvent) {
        if (!surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0) return
        val bridge = remote ?: return

        // Sample the lock state once per gesture; sync any transform changed by an external tile.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            lockedTouchGestureActive = false
            val transformSynced = syncDisplayTransformFromBridge(bridge)
            if (runCatching { bridge.isMirrorWindowLocked() }.getOrDefault(false)) {
                if (!transformSynced) return
                touchTransform = currentDisplayTransform() ?: return
                lockedTouchGestureActive = true
                forwardLockedTouch(bridge, event)
                return
            }
        }
        if (lockedTouchGestureActive) {
            forwardLockedTouch(bridge, event)
            return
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
                val rotation = viewport?.getOrNull(0) ?: -1
                if (width != displaySourceWidth || height != displaySourceHeight || rotation != touchRotation) {
                    // A changed viewport invalidates both the SurfaceControl layer and its inverse map.
                    refreshMirrorForRotation()
                    return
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

    /** Refresh the inverse map from the authoritative transform in the Shizuku service. */
    private fun syncDisplayTransformFromBridge(bridge: IPrivilegedShell): Boolean {
        val state = runCatching { bridge.getMirrorTransform() }.getOrNull() ?: return false
        if (state.size < 8) return false
        val width = state[0].toInt()
        val height = state[1].toInt()
        val hostWidth = state[2].toInt()
        val hostHeight = state[3].toInt()
        val scale = state[4]
        val rotation = state[7].toInt()
        if (width <= 0 || height <= 0 || hostWidth != surfaceWidth ||
            hostHeight != surfaceHeight || !scale.isFinite() || scale <= 0f || rotation !in 0..3
        ) return false
        displaySourceWidth = width
        displaySourceHeight = height
        displayHostWidth = hostWidth
        displayHostHeight = hostHeight
        touchSourceWidth = width
        touchSourceHeight = height
        touchPhysicalWidth = width
        touchPhysicalHeight = height
        touchRotation = rotation
        displayOrientationKey = if (width >= height) "landscape" else "portrait"
        baseFitScale = DisplayContentTransform.fitCenter(hostWidth, hostHeight, width, height).scale
        displayScale = scale
        displayLeft = state[5]
        displayTop = state[6]
        zoomFactor = (displayScale / baseFitScale).coerceIn(0.5f, 4f)
        return displayLeft.isFinite() && displayTop.isFinite()
    }

    /** Forward every pointer and its transition to Display 0 while the window is fixed. */
    private fun forwardLockedTouch(bridge: IPrivilegedShell, event: MotionEvent) {
        val action = event.actionMasked
        if (action !in listOf(
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL
            )
        ) return
        val transform = touchTransform ?: return
        val count = event.pointerCount
        if (count !in 1..10) return
        val ids = IntArray(count)
        val xs = FloatArray(count)
        val ys = FloatArray(count)
        val pressures = FloatArray(count)
        val sizes = FloatArray(count)
        for (index in 0 until count) {
            val mapped = transform.mapCoverPoint(
                event.getX(index), event.getY(index),
                clampToContent = action != MotionEvent.ACTION_DOWN
            ) ?: return
            ids[index] = event.getPointerId(index)
            xs[index] = mapped.first
            ys[index] = mapped.second
            pressures[index] = event.getPressure(index)
            sizes[index] = event.getSize(index)
        }
        val accepted = runCatching {
            bridge.sendMultiTouchEvent(
                event.action, ids, xs, ys, pressures, sizes, count,
                event.downTime, event.eventTime
            )
        }.getOrDefault(false)
        // Keep the gesture in locked mode even if injection rejects a frame; never
        // fall back to window-pinch handling halfway through the same finger sequence.
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            lockedTouchGestureActive = false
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
        // Read back the authoritative layer transform before saving, so a reset tile
        // cannot be overwritten later by stale Activity-local coordinates.
        remote?.let { syncDisplayTransformFromBridge(it) }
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
        if (!attached) handler.post(retry)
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
                if (initializeDisplayTransform(bridge)) {
                    attached = true
                    // A newly attached host starts with a fresh gesture state. The
                    // service-side lock preference is preserved independently.
                    touchActive = false
                    touchTransform = null
                    lockedTouchGestureActive = false
                    transformGestureActive = false
                    suppressTouchUntilAllUp = false
                    android.util.Log.i(
                        "ZFlip5MirrorSurface",
                        "Activity attached host=${surfaceWidth}x${surfaceHeight} serviceLocked=${runCatching { bridge.isMirrorWindowLocked() }.getOrDefault(false)}"
                    )
                    retries = 0
                    statusView.postDelayed({ statusView.visibility = View.GONE }, 900L)
                } else {
                    attached = false
                    detachQuietly(preserveLock = true)
                    retryAttachLater("镜像已创建，但显示/触控变换未能同步，正在重建。")
                }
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

    private fun detachQuietly(preserveLock: Boolean = false) {
        runCatching {
            if (preserveLock) remote?.detachCoverSurfaceForReattach()
            else remote?.detachCoverSurface()
        }.onFailure {
            android.util.Log.e("ZFlip5MirrorSurface", "detach failed preserveLock=$preserveLock", it)
        }
    }

    // Keep the mirror unobstructed: no status banners or touch-result text over the image.
    private fun updateStatus(message: String) = Unit

    companion object {
        private const val COVER_DISPLAY_ID = 1
        const val ACTION_SHOW = "com.zflip5.mirror.action.SHOW_COVER_MIRROR"
        const val ACTION_CLOSE = "com.zflip5.mirror.action.CLOSE_COVER_MIRROR"
        const val ACTION_TILE_CONTROL = "com.zflip5.mirror.action.TILE_CONTROL"
        const val EXTRA_TILE_COMMAND = "tile_command"
    }
}
