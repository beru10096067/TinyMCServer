package dev.tinymcserver.app.core.server

import dev.tinymcserver.app.core.model.InstanceState

/** 进程退出后的状态判定与自动重启规则（纯函数，便于单元测试） */
object LifecyclePolicy {

    const val MAX_RESTARTS = 5

    /** 连续运行超过这个时长就视为稳定，之前累计的重启次数清零 */
    const val STABLE_MS = 10 * 60_000L

    /**
     * 用户点了停止，或服务端就绪后以 0 退出（控制台 / 游戏内执行 stop）都算正常停止。
     * 还没就绪就退出（端口被占用等）时，即使返回码是 0 也算异常。
     */
    fun finalState(userStop: Boolean, exitCode: Int, wasReady: Boolean): InstanceState =
        if (userStop || (exitCode == 0 && wasReady)) InstanceState.STOPPED else InstanceState.CRASHED

    /** 本次异常退出是第几次重启；返回 null 表示已达上限 */
    fun nextRestart(previous: Int, uptimeMs: Long): Int? {
        val base = if (uptimeMs >= STABLE_MS) 0 else previous
        return if (base >= MAX_RESTARTS) null else base + 1
    }
}
