package com.zflip5.mirror

import com.zflip5.mirror.displaystate.MirrorReleaseResult
import com.zflip5.mirror.displaystate.MirrorRuntimePort

/**
 * App-layer adapter from the isolated display-state coordinator to the existing
 * Shizuku mirror UserService. It never sends raw shell commands itself.
 */
class PrivilegedShellMirrorRuntimePort(
    private val remote: IPrivilegedShell
) : MirrorRuntimePort {

    override fun isStatusReliable(): Boolean =
        runCatching { remote.asBinder().isBinderAlive && remote.asBinder().pingBinder() }
            .getOrDefault(false)

    override fun isActive(): Boolean =
        remote.isMirrorRuntimeActive()

    override fun stopAndReleaseForDisplayTransition(): MirrorReleaseResult {
        return try {
            val result = remote.releaseMirrorForDisplayTransition()
            if (result.startsWith("release=success")) {
                if (remote.isMirrorRuntimeActive()) {
                    MirrorReleaseResult.Failed(
                        "镜像服务返回释放成功，但运行状态仍显示占用。详情：$result"
                    )
                } else {
                    MirrorReleaseResult.Released
                }
            } else {
                MirrorReleaseResult.Failed(result)
            }
        } catch (t: Throwable) {
            MirrorReleaseResult.Failed(
                "调用镜像安全释放接口失败：${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    override fun restartAfterFailedTransition(): Boolean =
        runCatching {
            remote.startInnerMirror()
            remote.isMirrorRuntimeActive()
        }.getOrDefault(false)
}
