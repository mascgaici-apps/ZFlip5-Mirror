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
