package com.zflip5.mirror

/**
 * Geometry for the exact image rectangle placed on the cover SurfaceView.
 * Both rendering and touch mapping must use this same fit-center transform.
 */
data class DisplayContentTransform(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val hostWidth: Int,
    val hostHeight: Int,
    val scale: Float,
    val left: Float,
    val top: Float
) {
    val contentWidth: Float get() = sourceWidth * scale
    val contentHeight: Float get() = sourceHeight * scale

    /** Returns source logical-display coordinates; rejects letterbox taps when requested. */
    fun mapCoverPoint(x: Float, y: Float, clampToContent: Boolean): Pair<Float, Float>? {
        if (!x.isFinite() || !y.isFinite() || scale <= 0f) return null
        val localX = (x - left) / scale
        val localY = (y - top) / scale
        if (!clampToContent && (localX < 0f || localY < 0f || localX >= sourceWidth || localY >= sourceHeight)) {
            return null
        }
        return localX.coerceIn(0f, (sourceWidth - 1).toFloat()) to
            localY.coerceIn(0f, (sourceHeight - 1).toFloat())
    }

    /** Forward mapping used by render diagnostics and round-trip geometry tests. */
    fun mapSourcePoint(x: Float, y: Float): Pair<Float, Float>? {
        if (!x.isFinite() || !y.isFinite() || scale <= 0f) return null
        return (left + x * scale) to (top + y * scale)
    }

    companion object {
        fun fitCenter(hostWidth: Int, hostHeight: Int, sourceWidth: Int, sourceHeight: Int): DisplayContentTransform {
            require(hostWidth > 0 && hostHeight > 0 && sourceWidth > 0 && sourceHeight > 0)
            val scale = minOf(hostWidth.toFloat() / sourceWidth, hostHeight.toFloat() / sourceHeight)
            return DisplayContentTransform(
                sourceWidth, sourceHeight, hostWidth, hostHeight, scale,
                (hostWidth - sourceWidth * scale) / 2f,
                (hostHeight - sourceHeight * scale) / 2f
            )
        }
    }
}

/**
 * SurfaceControl mirrorDisplay mirrors the source display's layer tree in the
 * panel's native buffer orientation. InputDispatcher's viewport may already be
 * rotated. This transform explicitly rotates that native buffer first, then
 * fit-centers the resulting logical image on the cover.
 */
data class SurfaceMirrorTransform(
    val bufferWidth: Int,
    val bufferHeight: Int,
    val logicalWidth: Int,
    val logicalHeight: Int,
    val rotation: Int,
    val scale: Float,
    val left: Float,
    val top: Float,
    val dsdx: Float,
    val dtdx: Float,
    val dsdy: Float,
    val dtdy: Float,
    val positionX: Float,
    val positionY: Float
) {
    val displayedWidth: Float get() = logicalWidth * scale
    val displayedHeight: Float get() = logicalHeight * scale

    companion object {
        fun create(
            bufferWidth: Int,
            bufferHeight: Int,
            logicalWidth: Int,
            logicalHeight: Int,
            rotation: Int,
            hostWidth: Int,
            hostHeight: Int
        ): SurfaceMirrorTransform {
            require(bufferWidth > 0 && bufferHeight > 0 && logicalWidth > 0 && logicalHeight > 0)
            require(hostWidth > 0 && hostHeight > 0)
            require(rotation in 0..3)

            val swapped = (bufferWidth > bufferHeight) != (logicalWidth > logicalHeight)
            val effectiveRotation = when {
                swapped && rotation == 1 -> 1
                swapped && rotation == 3 -> 3
                swapped -> 1
                rotation == 2 -> 2
                else -> 0
            }
            val scale = minOf(hostWidth.toFloat() / logicalWidth, hostHeight.toFloat() / logicalHeight)
            val left = (hostWidth - logicalWidth * scale) / 2f
            val top = (hostHeight - logicalHeight * scale) / 2f

            val dsdx: Float
            val dtdx: Float
            val dsdy: Float
            val dtdy: Float
            val positionX: Float
            val positionY: Float
            when (effectiveRotation) {
                // Android ROTATION_90: clockwise native-buffer rotation.
                1 -> {
                    dsdx = 0f; dtdx = scale; dsdy = -scale; dtdy = 0f
                    positionX = left + bufferHeight * scale
                    positionY = top
                }
                // Android ROTATION_270: counter-clockwise native-buffer rotation.
                3 -> {
                    dsdx = 0f; dtdx = -scale; dsdy = scale; dtdy = 0f
                    positionX = left
                    positionY = top + bufferWidth * scale
                }
                2 -> {
                    dsdx = -scale; dtdx = 0f; dsdy = 0f; dtdy = -scale
                    positionX = left + bufferWidth * scale
                    positionY = top + bufferHeight * scale
                }
                else -> {
                    dsdx = scale; dtdx = 0f; dsdy = 0f; dtdy = scale
                    positionX = left
                    positionY = top
                }
            }
            return SurfaceMirrorTransform(
                bufferWidth, bufferHeight, logicalWidth, logicalHeight, effectiveRotation,
                scale, left, top, dsdx, dtdx, dsdy, dtdy, positionX, positionY
            )
        }
    }
}
