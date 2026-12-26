package com.zflip5.mirror.displaystate

/**
 * Narrow bridge implemented by the app layer using the existing mirror service API.
 * The displaystate module never issues mirror commands or resets device-state overrides.
 */
interface MirrorRuntimePort {
    /** False when the app cannot reliably query the mirror service state. */
    fun isStatusReliable(): Boolean = true

    fun isActive(): Boolean

    /** Must stop touch forwarding, detach the mirror surface, and release mirror-owned state. */
    fun stopAndReleaseForDisplayTransition(): MirrorReleaseResult

    /** Re-enter the existing mirror start route if a later transition step fails. */
    fun restartAfterFailedTransition(): Boolean
}

sealed interface MirrorReleaseResult {
    data object Released : MirrorReleaseResult
    data class Failed(val reason: String) : MirrorReleaseResult
}

/** Device-specific state writer. No implementation is supplied until on-device validation. */
fun interface DisplayModeBackend {
    fun apply(mode: DisplayMode): DisplayModeRequestResult
}

/**
 * Serial transition policy. It first releases mirror ownership, then delegates to a
 * verified backend. If that backend rejects/fails, it attempts to restore the prior mirror.
 */
class DisplayStateCoordinator(
    private val mirror: MirrorRuntimePort,
    private val backend: DisplayModeBackend
) {
    @Synchronized
    fun request(mode: DisplayMode, shizukuAvailable: Boolean): DisplayModeRequestResult {
        if (!mirror.isStatusReliable()) {
            return DisplayModeRequestResult.Rejected(
                "无法可靠确认镜像服务状态，已阻止屏幕状态切换。"
            )
        }

        val initialMirrorActive = mirror.isActive()
        if (initialMirrorActive && mode == DisplayMode.DUAL) {
            return DisplayModeRequestResult.AlreadySatisfied(mode)
        }

        if (!shizukuAvailable) {
            return DisplayModeRequestResult.Rejected(
                "Shizuku 未连接或未授权；为保护当前镜像状态，未执行任何停止或切换操作。"
            )
        }

        val mirrorWasActive = initialMirrorActive
        if (mirrorWasActive) {
            when (val release = mirror.stopAndReleaseForDisplayTransition()) {
                MirrorReleaseResult.Released -> Unit
                is MirrorReleaseResult.Failed -> {
                    val releaseWasPartial = runCatching {
                        mirror.isStatusReliable() && !mirror.isActive()
                    }.getOrDefault(false)
                    return rollbackMirrorIfNeeded(
                        mirrorWasActive && releaseWasPartial,
                        "镜像未能安全释放，已取消屏幕状态切换：${release.reason}"
                    )
                }
            }

            if (!mirror.isStatusReliable()) {
                return rollbackMirrorIfNeeded(
                    mirrorWasActive,
                    "镜像释放后无法重新确认服务状态，已阻止屏幕状态切换。"
                )
            }
            if (mirror.isActive()) {
                return DisplayModeRequestResult.Rejected(
                    "镜像服务报告仍处于运行状态，已阻止屏幕状态切换。"
                )
            }
        }

        when (val gate = DisplayStateTransitionGate.evaluate(
            mode,
            DisplayStateRequestContext(
                mirrorActive = mirror.isActive(),
                shizukuAvailable = shizukuAvailable
            )
        )) {
            DisplayStateGateResult.AlreadySatisfiedByMirror ->
                return DisplayModeRequestResult.AlreadySatisfied(mode)
            is DisplayStateGateResult.Blocked ->
                return rollbackMirrorIfNeeded(
                    mirrorWasActive,
                    "屏幕状态切换被安全策略阻止：${gate.reason}"
                )
            DisplayStateGateResult.Allowed -> Unit
        }

        val result = backend.apply(mode)
        return if (result is DisplayModeRequestResult.Applied ||
            result is DisplayModeRequestResult.AlreadySatisfied
        ) {
            result
        } else {
            rollbackMirrorIfNeeded(
                mirrorWasActive,
                when (result) {
                    is DisplayModeRequestResult.Rejected -> result.reason
                    is DisplayModeRequestResult.Unsupported -> result.reason
                    else -> "系统未确认屏幕状态切换成功。"
                }
            )
        }
    }

    private fun rollbackMirrorIfNeeded(
        mirrorWasActive: Boolean,
        reason: String
    ): DisplayModeRequestResult {
        if (!mirrorWasActive) return DisplayModeRequestResult.Rejected(reason)
        val restored = runCatching { mirror.restartAfterFailedTransition() }.getOrDefault(false)
        return DisplayModeRequestResult.Rejected(
            if (restored) "$reason 已尝试恢复原镜像状态。"
            else "$reason 原镜像恢复失败，请勿重复切换；请重新启动镜像并检查诊断报告。"
        )
    }
}
