package com.zflip5.mirror.displaystate

/**
 * Independent boundary for display-state discovery and future mode transitions.
 *
 * This API intentionally has no dependency on mirror services, SurfaceControl,
 * projection, or touch injection. Implementations must not mutate display state
 * unless a verified and authorized device-specific backend is supplied.
 */
interface DisplayStateController {
    fun inspect(): DisplayStateInspection

    fun requestMode(mode: DisplayMode): DisplayModeRequestResult
}
