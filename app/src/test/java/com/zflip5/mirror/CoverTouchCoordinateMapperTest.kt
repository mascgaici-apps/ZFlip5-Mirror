package com.zflip5.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoverTouchCoordinateMapperTest {
    @Test
    fun mapsCenterOfZFlip5CoverToCenterOfInnerDisplay() {
        val mapper = CoverTouchCoordinateMapper.create(
            coverWidth = 748,
            coverHeight = 720,
            innerWidth = 1080,
            innerHeight = 2640
        )!!

        val mapped = mapper.map(374f, 360f)!!
        assertEquals(540f, mapped.first, 0.1f)
        assertEquals(1320f, mapped.second, 0.1f)
    }

    @Test
    fun preservesFitCenterLetterboxAndMapsImageEdges() {
        val mapper = CoverTouchCoordinateMapper.create(748, 720, 1080, 2640)!!

        // The tall inner image occupies only the centered narrow strip of the cover.
        assertNull(mapper.map(100f, 360f))
        val topLeft = mapper.map(226.7273f, 0f)!!
        assertEquals(0f, topLeft.first, 0.2f)
        assertEquals(0f, topLeft.second, 0.2f)
        val bottomRight = mapper.map(521.2727f, 720f)!!
        assertEquals(1080f, bottomRight.first, 0.2f)
        assertEquals(2640f, bottomRight.second, 0.2f)
    }

    @Test
    fun rejectsInvalidDimensionsAndNonFiniteCoordinates() {
        assertNull(CoverTouchCoordinateMapper.create(0, 720, 1080, 2640))
        val mapper = CoverTouchCoordinateMapper.create(748, 720, 1080, 2640)!!
        assertNull(mapper.map(Float.NaN, 10f))
        assertNull(mapper.map(Float.POSITIVE_INFINITY, 10f))
    }
}
