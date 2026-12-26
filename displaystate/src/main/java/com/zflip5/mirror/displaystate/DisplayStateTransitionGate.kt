package com.zflip5.mirror.displaystate

/**
 * The mirror runtime owns the device-state override while its inner-to-cover
 * mirror is active. A second independent writer must never race that override.
 */
data class DisplayStateRequestContext(
    val mirrorActive: Boolean,
    val shizukuAvailable: Boolean
)

sealed interface DisplayStateGateResult {
    data object Allowed : DisplayStateGateResult
    data object AlreadySatisfiedByMirror : DisplayStateGateResult
    data class Blocked(val reason: String) : DisplayStateGateResult
}

object DisplayStateTransitionGate {
    fun evaluate(
        mode: DisplayMode,
        context: DisplayStateRequestContext
    ): DisplayStateGateResult {
        // No second state writer is needed: the mirror has already requested the dual state.
        if (context.mirrorActive && mode == DisplayMode.DUAL) {
            return DisplayStateGateResult.AlreadySatisfiedByMirror
        }

        if (context.mirrorActive) {
            return DisplayStateGateResult.Blocked(
                "镜像正在占用双屏设备状态。必须先由镜像模块安全停止并释放设备状态，才能切换单屏模式。"
            )
        }

        if (!context.shizukuAvailable) {
            return DisplayStateGateResult.Blocked("Shizuku 未连接或未授权，不能安全执行屏幕状态切换。")
        }

        return DisplayStateGateResult.Allowed
    }
}
