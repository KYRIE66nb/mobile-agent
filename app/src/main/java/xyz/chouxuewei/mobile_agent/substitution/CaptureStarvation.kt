package xyz.chouxuewei.mobile_agent.substitution

/**
 * 帧流饥饿裁决：监视中持续无帧时，决定先重建还是判定采集已死。
 *
 * 虚拟屏只在画面变化时出帧，"没有帧"既可能是采集被系统夺走，也可能只是画面静止——
 * 误判成前者会直接丢会话、要求重新授权，所以必须先重建验证一次。
 *
 * @param rebindOnly 重建只是给原虚拟屏换 Surface（API 34+）：虚拟屏活着必定立刻合成一帧，
 *   所以重建后来过帧就算没事，来不了就是真死。旧版重建会与第三方录屏互抢虚拟屏，
 *   抢到也会再丢，只能按时间窗内的总次数限制。
 */
internal class CaptureStarvation(private val rebindOnly: Boolean) {

    enum class Verdict { ALIVE, RESTART, DEAD }

    private var armedAt: Long? = null
    private var lastRestartAt = Long.MIN_VALUE
    private var windowStart = Long.MIN_VALUE
    private var restarts = 0

    /** 不在监视：后台没帧是常态，回到游戏的第一刻不能拿离开前的时间戳判饥饿。 */
    fun disarm() { armedAt = null }

    fun check(now: Long, lastFrameAt: Long): Verdict {
        val since = armedAt ?: now.also { armedAt = it }
        if (now - maxOf(since, lastFrameAt, lastRestartAt) < STARVED_MS) return Verdict.ALIVE
        val budgetRenewed = if (rebindOnly) lastFrameAt > lastRestartAt else now - RESTART_WINDOW_MS > windowStart
        if (budgetRenewed) { restarts = 0; windowStart = now }
        if (restarts >= if (rebindOnly) 1 else MAX_RECREATES) return Verdict.DEAD
        restarts++
        lastRestartAt = now
        return Verdict.RESTART
    }

    private companion object {
        const val STARVED_MS = 3000L
        const val RESTART_WINDOW_MS = 60_000L
        const val MAX_RECREATES = 3
    }
}
