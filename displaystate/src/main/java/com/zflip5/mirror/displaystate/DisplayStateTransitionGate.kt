package com.zflip5.mirror.displaystate

/**
 * The mirror runtime currently owns a device-state override while its inner-to-cover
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
        if (!context.shizukuAvailable) {
            return DisplayStateGateResult.Blocked("Shizuku 未连接或未授权，不能安全执行屏幕状态切换。")
        }

        if (!context.mirrorActive) return DisplayStateGateResult.Allowed

        return when (mode) {
            DisplayMode.DUAL -> DisplayStateGateResult.AlreadySatisfiedByMirror
            DisplayMode.OUTER_ONLY -> DisplayStateGateResult.Blocked(
                "镜像正在使用内屏作为画面来源。必须先由镜像模块安全停止并释放显示状态，再切换为仅外屏。"
            )
            DisplayMode.INNER_ONLY -> DisplayStateGateResult.Blocked(
                "镜像正在占用双屏显示状态。必须先由镜像模块安全停止并释放显示状态，再切换为仅内屏。"
            )
        }
    }
}
