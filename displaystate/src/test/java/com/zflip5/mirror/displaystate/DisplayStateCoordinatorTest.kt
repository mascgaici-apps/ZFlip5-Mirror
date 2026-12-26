package com.zflip5.mirror.displaystate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayStateCoordinatorTest {
    private class FakeMirror(var active: Boolean) : MirrorRuntimePort {
        var stopCalls = 0
        var restartCalls = 0
        var releaseResult: MirrorReleaseResult = MirrorReleaseResult.Released
        var restartResult = true

        override fun isActive() = active

        override fun stopAndReleaseForDisplayTransition(): MirrorReleaseResult {
            stopCalls++
            if (releaseResult == MirrorReleaseResult.Released) active = false
            return releaseResult
        }

        override fun restartAfterFailedTransition(): Boolean {
            restartCalls++
            active = restartResult
            return restartResult
        }
    }

    @Test
    fun dualModeAlreadySatisfiedDoesNotIssueAnotherSystemRequest() {
        val mirror = FakeMirror(active = true)
        var backendCalls = 0
        val coordinator = DisplayStateCoordinator(mirror) {
            backendCalls++
            DisplayModeRequestResult.Applied(it)
        }

        val result = coordinator.request(DisplayMode.DUAL, shizukuAvailable = true)

        assertEquals(DisplayModeRequestResult.AlreadySatisfied(DisplayMode.DUAL), result)
        assertEquals(0, backendCalls)
        assertEquals(0, mirror.stopCalls)
    }

    @Test
    fun singleScreenRequestMustReleaseMirrorBeforeBackendRuns() {
        val mirror = FakeMirror(active = true)
        var backendSawMirrorActive: Boolean? = null
        val coordinator = DisplayStateCoordinator(mirror) {
            backendSawMirrorActive = mirror.active
            DisplayModeRequestResult.Applied(it)
        }

        val result = coordinator.request(DisplayMode.OUTER_ONLY, shizukuAvailable = true)

        assertEquals(DisplayModeRequestResult.Applied(DisplayMode.OUTER_ONLY), result)
        assertFalse(backendSawMirrorActive!!)
        assertEquals(1, mirror.stopCalls)
        assertEquals(0, mirror.restartCalls)
    }

    @Test
    fun failedReleaseBlocksBackend() {
        val mirror = FakeMirror(active = true).apply {
            releaseResult = MirrorReleaseResult.Failed("detach failed")
        }
        var backendCalls = 0
        val coordinator = DisplayStateCoordinator(mirror) {
            backendCalls++
            DisplayModeRequestResult.Applied(it)
        }

        val result = coordinator.request(DisplayMode.INNER_ONLY, shizukuAvailable = true)

        assertTrue(result is DisplayModeRequestResult.Rejected)
        assertEquals(0, backendCalls)
        assertEquals(0, mirror.restartCalls)
    }

    @Test
    fun failedBackendAttemptsToRestorePreviouslyActiveMirror() {
        val mirror = FakeMirror(active = true)
        val coordinator = DisplayStateCoordinator(mirror) {
            DisplayModeRequestResult.Unsupported("state unavailable")
        }

        val result = coordinator.request(DisplayMode.OUTER_ONLY, shizukuAvailable = true)

        assertTrue(result is DisplayModeRequestResult.Rejected)
        assertEquals(1, mirror.stopCalls)
        assertEquals(1, mirror.restartCalls)
        assertTrue(mirror.active)
    }

    @Test
    fun missingShizukuBlocksBeforeStoppingTheExistingMirror() {
        val mirror = FakeMirror(active = true)
        val coordinator = DisplayStateCoordinator(mirror) {
            error("backend must not be called")
        }

        val result = coordinator.request(DisplayMode.INNER_ONLY, shizukuAvailable = false)

        assertTrue(result is DisplayModeRequestResult.Rejected)
        assertEquals(0, mirror.stopCalls)
        assertEquals(0, mirror.restartCalls)
        assertTrue(mirror.active)
    }

    @Test
    fun partialReleaseFailureRestartsMirrorWhenRuntimeIsNoLongerActive() {
        val mirror = object : MirrorRuntimePort {
            var active = true
            var restartCalls = 0
            override fun isActive() = active
            override fun stopAndReleaseForDisplayTransition(): MirrorReleaseResult {
                active = false
                return MirrorReleaseResult.Failed("state reset failed after surface detach")
            }
            override fun restartAfterFailedTransition(): Boolean {
                restartCalls++
                active = true
                return true
            }
        }
        val coordinator = DisplayStateCoordinator(mirror) {
            error("backend must not be called")
        }

        val result = coordinator.request(DisplayMode.OUTER_ONLY, shizukuAvailable = true)

        assertTrue(result is DisplayModeRequestResult.Rejected)
        assertEquals(1, mirror.restartCalls)
        assertTrue(mirror.active)
    }

    @Test
    fun unknownMirrorStatusFailsClosedBeforeAnyTransition() {
        val mirror = object : MirrorRuntimePort {
            override fun isStatusReliable() = false
            override fun isActive(): Boolean = error("must not query unknown state")
            override fun stopAndReleaseForDisplayTransition(): MirrorReleaseResult =
                error("must not release unknown state")
            override fun restartAfterFailedTransition(): Boolean = false
        }
        val coordinator = DisplayStateCoordinator(mirror) {
            error("backend must not be called")
        }

        val result = coordinator.request(DisplayMode.DUAL, shizukuAvailable = true)

        assertTrue(result is DisplayModeRequestResult.Rejected)
    }

}
