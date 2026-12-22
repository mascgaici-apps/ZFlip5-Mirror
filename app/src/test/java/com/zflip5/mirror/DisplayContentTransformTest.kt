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

    @Test fun surfaceMirrorRotatesNativePortraitBufferIntoLandscapeViewport() {
        val t = SurfaceMirrorTransform.create(1080, 2640, 2640, 1080, 1, 748, 720)
        assertEquals(1, t.rotation)
        assertEquals(748f, t.displayedWidth, 0.01f)
        assertEquals(306f, t.displayedHeight, 0.01f)
        assertEquals(0f, t.left, 0.01f)
        assertEquals(207f, t.top, 0.01f)
        assertEquals(0f, t.dsdx, 0.0001f)
        assertEquals(t.scale, t.dtdx, 0.0001f)
        assertEquals(-t.scale, t.dsdy, 0.0001f)
        assertEquals(0f, t.dtdy, 0.0001f)
        assertEquals(748f, t.positionX, 0.01f)
        assertEquals(207f, t.positionY, 0.01f)
    }

    @Test fun foldedLogicalLayerIsFittedWithoutApplyingPanelRotationAgain() {
        // Folded diagnostics show a 2640x1080 logical layer stack even though
        // Display.mode.physicalWidth/Height remain 1080x2640.
        val t = SurfaceMirrorTransform.create(2640, 1080, 2640, 1080, 0, 720, 748)
        assertEquals(0, t.rotation)
        assertEquals(720f, t.displayedWidth, 0.01f)
        assertEquals(294.5454f, t.displayedHeight, 0.02f)
        assertEquals(0f, t.left, 0.01f)
        assertEquals((748f - t.displayedHeight) / 2f, t.top, 0.02f)
        assertEquals(t.scale, t.dsdx, 0.0001f)
        assertEquals(t.scale, t.dtdy, 0.0001f)
        assertEquals(0f, t.dtdx, 0.0001f)
        assertEquals(0f, t.dsdy, 0.0001f)
    }

    @Test fun surfaceMirrorKeepsPortraitBufferUnrotated() {
        val t = SurfaceMirrorTransform.create(1080, 2640, 1080, 2640, 0, 748, 720)
        assertEquals(0, t.rotation)
        assertEquals(294.5454f, t.displayedWidth, 0.02f)
        assertEquals(720f, t.displayedHeight, 0.01f)
        assertEquals(t.scale, t.dsdx, 0.0001f)
        assertEquals(t.scale, t.dtdy, 0.0001f)
        assertEquals(0f, t.dtdx, 0.0001f)
        assertEquals(0f, t.dsdy, 0.0001f)
    }

    @Test fun surfaceMirrorSupportsCounterClockwiseRotation() {
        val t = SurfaceMirrorTransform.create(1080, 2640, 2640, 1080, 3, 748, 720)
        assertEquals(3, t.rotation)
        assertEquals(0f, t.positionX, 0.01f)
        assertEquals(513f, t.positionY, 0.01f)
        assertEquals(-t.scale, t.dtdx, 0.0001f)
        assertEquals(t.scale, t.dsdy, 0.0001f)
    }
    @Test fun movedAndScaledImageUsesTheSameInverseTouchMapping() {
        val t = DisplayContentTransform(2640, 1080, 748, 720, 0.42f, 120f, 90f)
        val source = t.mapCoverPoint(120f + 1320f * 0.42f, 90f + 540f * 0.42f, false)!!
        assertEquals(1320f, source.first, 0.01f)
        assertEquals(540f, source.second, 0.01f)
    }

    @Test fun forwardAndInverseMappingRoundTripAfterMoveAndZoom() {
        val t = DisplayContentTransform(2640, 1080, 748, 720, 0.73f, -310f, -85f)
        val cover = t.mapSourcePoint(1337f, 421f)!!
        val source = t.mapCoverPoint(cover.first, cover.second, true)!!
        assertEquals(1337f, source.first, 0.001f)
        assertEquals(421f, source.second, 0.001f)
    }

    @Test fun transformUsesTheSameHostGeometryForRenderingAndTouch() {
        val t = DisplayContentTransform.fitCenter(748, 720, 2640, 1080)
        assertEquals(748, t.hostWidth)
        assertEquals(720, t.hostHeight)
        val cover = t.mapSourcePoint(0f, 0f)!!
        assertEquals(t.left, cover.first, 0f)
        assertEquals(t.top, cover.second, 0f)
    }

    @Test fun zoomedImageCanBeMovedAndClampedAtItsVisibleArea() {
        val t = DisplayContentTransform(1080, 2640, 748, 720, 0.5f, -400f, -900f)
        val source = t.mapCoverPoint(140f, 420f, true)!!
        assertEquals(540f, t.contentWidth, 0.01f)
        assertEquals(1320f, t.contentHeight, 0.01f)
        assertEquals(1079f, source.first, 0.01f)
        assertEquals(2639f, source.second, 0.01f)
    }

}
