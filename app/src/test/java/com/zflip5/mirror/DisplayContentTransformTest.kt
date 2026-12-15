package com.zflip5.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayContentTransformTest {
    @Test fun portraitFitsHeightAndCentersWithoutStretching() {
        val t = DisplayContentTransform.fitCenter(748, 720, 1080, 2640)
        assertEquals(720f, t.contentHeight, 0.01f)
        assertEquals(294.5454f, t.contentWidth, 0.02f)
        assertEquals((748f - t.contentWidth) / 2f, t.left, 0.01f)
        assertEquals(0f, t.top, 0.01f)
    }

    @Test fun landscapeFitsWidthAndCentersWithoutStretching() {
        val t = DisplayContentTransform.fitCenter(748, 720, 2640, 1080)
        assertEquals(748f, t.contentWidth, 0.01f)
        assertEquals(306f, t.contentHeight, 0.01f)
        assertEquals(0f, t.left, 0.01f)
        assertEquals(207f, t.top, 0.01f)
    }

    @Test fun touchUsesExactInverseTransformAndRejectsLetterboxOnDown() {
        val t = DisplayContentTransform.fitCenter(748, 720, 2640, 1080)
        assertNull(t.mapCoverPoint(10f, 100f, false))
        val mapped = t.mapCoverPoint(747.5f, 360f, false)
        val point = mapped ?: error("expected touch point inside the image")
        assertEquals(2640f - 1f, point.first, 1.9f)
        assertEquals(1080f / 2f, point.second, 1.9f)
    }

    @Test fun capturedGestureCanClampAtImageEdge() {
        val t = DisplayContentTransform.fitCenter(748, 720, 2640, 1080)
        val mapped = t.mapCoverPoint(900f, 900f, true)!!
        assertEquals(2639f, mapped.first, 0f)
        assertEquals(1079f, mapped.second, 0f)
    }
}
