package com.zflip5.mirror.displaystate

/**
 * Converts a user intent into a device-discovered transition plan.
 *
 * This class is deliberately a planner only: it never launches shell commands or
 * applies the returned action. A separate device-verified executor is still required.
 */
enum class DisplayStatePlanAction {
    SET_DISCOVERED_DEVICE_STATE,
    CLEAR_TEMPORARY_OVERRIDE
}

data class DisplayStateTransitionPlan(
    val mode: DisplayMode,
    val action: DisplayStatePlanAction,
    val targetStateId: Int? = null,
    val targetStateName: String,
    val reason: String
)

sealed interface DisplayStatePlanResult {
    data class Ready(val plan: DisplayStateTransitionPlan) : DisplayStatePlanResult
    data class AlreadySatisfied(val mode: DisplayMode) : DisplayStatePlanResult
    data class Rejected(val reason: String) : DisplayStatePlanResult
    data class Unsupported(val reason: String) : DisplayStatePlanResult
}

object DisplayStateTransitionPlanner {
    private const val VERIFIED_MODEL = "SM-F731N"

    fun plan(
        model: String,
        mode: DisplayMode,
        currentState: ShellDeviceState?,
        supportedStates: List<ShellDeviceState>,
        mirrorReleased: Boolean,
        shizukuAvailable: Boolean
    ): DisplayStatePlanResult {
        if (!shizukuAvailable) {
            return DisplayStatePlanResult.Rejected("Shizuku 未连接或未授权；未生成可执行切换计划。")
        }
        if (!mirrorReleased) {
            return DisplayStatePlanResult.Rejected("镜像服务尚未确认释放资源；禁止生成屏幕状态切换计划。")
        }
        if (model.trim().uppercase() != VERIFIED_MODEL) {
            return DisplayStatePlanResult.Unsupported(
                "当前仅允许为 $VERIFIED_MODEL 建立候选计划，检测到机型：${model.ifBlank { "未知" }}。"
            )
        }
        if (supportedStates.isEmpty()) {
            return DisplayStatePlanResult.Unsupported("系统没有返回可用的设备折叠状态清单。")
        }

        val target = when (mode) {
            DisplayMode.OUTER_ONLY -> findExact(supportedStates, "CLOSED", "FOLDED")
                ?: return DisplayStatePlanResult.Unsupported(
                    "状态清单中没有明确的 CLOSED/FOLDED 状态，不能推测仅外屏模式。"
                )
            DisplayMode.DUAL -> findExact(supportedStates, "CONCURRENT_INNER_DEFAULT")
                ?: return DisplayStatePlanResult.Unsupported(
                    "状态清单中没有明确的 CONCURRENT_INNER_DEFAULT，不能推测双屏模式。"
                )
            DisplayMode.INNER_ONLY -> null
        }

        if (mode == DisplayMode.INNER_ONLY) {
            if (currentState == null) {
                return DisplayStatePlanResult.Unsupported(
                    "无法读取当前设备状态，暂不能安全规划恢复系统默认状态。"
                )
            }
            return DisplayStatePlanResult.Ready(
                DisplayStateTransitionPlan(
                    mode = mode,
                    action = DisplayStatePlanAction.CLEAR_TEMPORARY_OVERRIDE,
                    targetStateName = "SYSTEM_DEFAULT",
                    reason = "仅规划清除临时设备状态覆盖；不选择或猜测任何数字状态 ID。"
                )
            )
        }

        if (currentState?.identifier == target?.identifier) {
            return DisplayStatePlanResult.AlreadySatisfied(mode)
        }

        return DisplayStatePlanResult.Ready(
            DisplayStateTransitionPlan(
                mode = mode,
                action = DisplayStatePlanAction.SET_DISCOVERED_DEVICE_STATE,
                targetStateId = target!!.identifier,
                targetStateName = target.name,
                reason = "目标 ID 来自本机实时返回的支持状态清单，不使用硬编码编号。"
            )
        )
    }

    private fun findExact(
        states: List<ShellDeviceState>,
        vararg names: String
    ): ShellDeviceState? {
        val accepted = names.map(::normalize).toSet()
        return states.firstOrNull { normalize(it.name) in accepted }
    }

    private fun normalize(value: String): String =
        value.trim().uppercase().replace('-', '_').replace(' ', '_')
}
