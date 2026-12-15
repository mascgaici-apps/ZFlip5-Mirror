package com.zflip5.mirror

import kotlin.math.min

/**
 * Maps cover-display touch coordinates to the inner-display coordinate space.
 * The mirrored inner image is assumed to use fit-center scaling with letterboxing.
 */
internal class CoverTouchCoordinateMapper private constructor(
    private val innerWidth: Int,
    private val innerHeight: Int,
    private val scale: Float,
    private val offsetX: Float,
    private val offsetY: Float
) {
    fun map(x: Float, y: Float): Pair<Float, Float>? {
        if (!x.isFinite() || !y.isFinite()) return null
        val imageX = x - offsetX
        val imageY = y - offsetY
        val renderedWidth = innerWidth * scale
        val renderedHeight = innerHeight * scale
        if (imageX < 0f || imageY < 0f ||
            imageX > renderedWidth || imageY > renderedHeight
        ) return null

        return (imageX / scale).coerceIn(0f, innerWidth.toFloat()) to
            (imageY / scale).coerceIn(0f, innerHeight.toFloat())
    }

    companion object {
        fun create(
            coverWidth: Int,
            coverHeight: Int,
            innerWidth: Int,
            innerHeight: Int
        ): CoverTouchCoordinateMapper? {
            if (coverWidth <= 0 || coverHeight <= 0 || innerWidth <= 0 || innerHeight <= 0) return null
            val scale = min(
                coverWidth.toFloat() / innerWidth,
                coverHeight.toFloat() / innerHeight
            )
            if (!scale.isFinite() || scale <= 0f) return null
            val offsetX = (coverWidth - innerWidth * scale) / 2f
            val offsetY = (coverHeight - innerHeight * scale) / 2f
            return CoverTouchCoordinateMapper(innerWidth, innerHeight, scale, offsetX, offsetY)
        }
    }
}
