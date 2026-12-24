package xyz.chouxuewei.mobile_agent.core.substitution

import kotlin.math.abs

/**
 * 新计数确认器：把"行计数序列"压成"稳定计数转移"。
 * 不可读帧（null）不推进也不重置证据；稀疏帧同理；候选计数被其它计数取代时重新累计。
 */
internal class CountConfirmer(private val confirmFrames: Int) {
    /** 已确认计数最近一次被读到的帧时刻——转移间隔的旧侧端点。 */
    var confirmedSeenAtMs = Long.MIN_VALUE; private set
    /** 当前已确认的稳定计数；null = 尚无基线。 */
    var confirmed: Int? = null; private set
    private var candidate: Int? = null
    private var candidateSeenAtMs = Long.MIN_VALUE
    private var candidateStreak = 0
    private var lastFrameAtMs = Long.MIN_VALUE

    data class Transition(
        val from: Int?,
        val to: Int,
        /** 新计数首次被读到的帧时刻——常规锚点。 */
        val firstSeenAtMs: Long,
        /** 旧计数最后一次被读到的帧时刻——间隔端点。 */
        val lastOldSeenAtMs: Long,
        /** 转移可能发生的总时间窗 = firstSeen - lastOldSeen。 */
        val gapMs: Long,
    )

    fun update(count: Int?, atMs: Long): Transition? {
        if (atMs <= lastFrameAtMs) return null
        lastFrameAtMs = atMs
        if (count == null) return null
        if (count == confirmed) {
            confirmedSeenAtMs = atMs
            candidate = null; candidateStreak = 0
            return null
        }
        if (count != candidate) { candidate = count; candidateSeenAtMs = atMs; candidateStreak = 0 }
        candidateStreak++
        if (candidateStreak < confirmFrames) return null
        val t = Transition(
            from = confirmed, to = count,
            firstSeenAtMs = candidateSeenAtMs,
            lastOldSeenAtMs = confirmedSeenAtMs,
            gapMs = candidateSeenAtMs - confirmedSeenAtMs,
        )
        confirmed = count; confirmedSeenAtMs = atMs
        candidate = null; candidateStreak = 0
        return t
    }

    fun reset() {
        confirmed = null; confirmedSeenAtMs = Long.MIN_VALUE
        candidate = null; candidateStreak = 0; lastFrameAtMs = Long.MIN_VALUE
    }
}

sealed class TimerEvent {
    /** 计数首次稳定确认（建基线）或转移确认。 */
    data class CountConfirmed(val side: TimerSide, val count: Int) : TimerEvent()

    /** 涨豆确认：只更新基线，永不计时。 */
    data class GainConfirmed(val side: TimerSide, val fromCount: Int, val toCount: Int) : TimerEvent()

    /** 一次 −1 起算替身冷却。anchorAtMs=证据锚点；uncertain=锚点为中点估计。 */
    data class SubstitutionStarted(
        val side: TimerSide,
        val anchorAtMs: Long,
        val endAtMs: Long,
        val fromCount: Int,
        val toCount: Int,
        val gapMs: Long,
        val uncertain: Boolean,
    ) : TimerEvent()

    /** 冷却内 −1：物理先验不可能是替身——记备选截止，原计时不让位。 */
    data class CooldownDrop(
        val side: TimerSide,
        val fromCount: Int,
        val toCount: Int,
        val anchorAtMs: Long,
        val remainingAtDropMs: Long,
    ) : TimerEvent()

    /** 一次多豆或窗口内连扣：奥义/连扣语义，不计时；链内已起计时已回滚。 */
    data class MultiDrop(val side: TimerSide, val fromCount: Int, val toCount: Int, val anchorAtMs: Long) : TimerEvent()

    /** 涨豆后短窗内掉豆：奥义清豆/涨豆残影，不计时。 */
    data class GainFlickerIgnored(val side: TimerSide, val fromCount: Int, val toCount: Int, val anchorAtMs: Long) : TimerEvent()

    /** 触发时刻不可知的掉豆：reason="gap"（证据空白过长）| "collapse"（双侧同塌）。 */
    data class AmbiguousDrop(val side: TimerSide, val fromCount: Int, val toCount: Int, val anchorAtMs: Long, val reason: String) : TimerEvent()

    /** 已起计时被短窗证据推翻：reason="rebound"|"cascade"|"collapse"；prevTimer 已恢复。 */
    data class TimerRetracted(val side: TimerSide, val reason: String, val retractedEndAtMs: Long) : TimerEvent()

    /** 基线重建：reason="hud_lost"（长不可读，计时保留）|"match_end"（持续非战斗，计时清空）| 服务侧原因。 */
    data class BaselineReset(val side: TimerSide?, val reason: String) : TimerEvent()
}

/**
 * 双侧替身推断引擎 v2。
 * 核心先验：替身冷却内不可能再次替身——冷却外首个 −1 起算计时，冷却内 −1 只记
 * 冲突与备选截止，不起算。计时即确认即起算（锚点=首次目击帧），只允许回弹/
 * 连扣/双侧同塌三种短窗证据证伪回滚；不可读帧不推进也不破坏任何证据。
 * 线程安全：引擎非线程安全，调用方串行化（服务侧 engineLock）。
 */
class SubstitutionEngine(
    private val config: TimerConfig,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val carried: Map<TimerSide, SideTimer> = emptyMap(),
) {
    /**
     * 一次已确认掉落及其留下的可撤销后果：证伪时只撤销"掉落自己造成的"。
     * 用起算锚点而非引用认领计时——计时快照不可变，写备选截止会换成新实例。
     */
    private data class DropMark(
        val fromCount: Int,
        val seenAtMs: Long,
        /** 该掉落起算的计时锚点；未起算为 null。 */
        val startedAnchorMs: Long? = null,
        /** 该掉落写入的备选截止；未写为 null。 */
        val altEndAtMs: Long? = null,
    )

    private inner class SideState(val side: TimerSide) {
        val tracker = BeadRowTracker(config.tuning.cellHoldMs)
        val confirmer = CountConfirmer(config.tuning.confirmFrames)
        var timer: SideTimer? = carried[side]
        var lastGainAnchorMs: Long? = null
        /** 证伪窗口内的掉落（含未计时的）：一条扣豆链里每一步都算，漏记任一步都会让下一步冒充替身。 */
        val recentDrops = ArrayDeque<DropMark>()
        /** 最近一次"掉到 0"——塌缩检测用。 */
        var lastZeroDrop: DropMark? = null

        fun clearEvidence() {
            confirmer.reset(); tracker.reset()
            recentDrops.clear(); lastGainAnchorMs = null; lastZeroDrop = null
        }
    }

    data class FrameResult(
        val events: List<TimerEvent>,
        /** 本帧逐格层读数；缺 key = 该侧本帧不可读（供 UI/诊断记录/回放语义）。 */
        val counts: Map<TimerSide, Int>,
    )

    private val self = SideState(TimerSide.SELF)
    private val enemy = SideState(TimerSide.ENEMY)
    private val diagnostics = ArrayDeque<String>(200)
    private var lastFrameAtMs = Long.MIN_VALUE
    private var unreadableSinceMs = Long.MIN_VALUE
    private var nonBattleSinceMs = Long.MIN_VALUE
    private var matchEnded = false

    var paused = false
        private set

    fun timers(nowMs: Long = clock()): Pair<SideTimer, SideTimer> =
        (self.timer ?: SideTimer(TimerSide.SELF)) to (enemy.timer ?: SideTimer(TimerSide.ENEMY))

    /** 热更新/重建时携带的在途计时（含 prevTimer 链）。 */
    fun carriedTimers(): Map<TimerSide, SideTimer> =
        listOfNotNull(self.timer?.let { TimerSide.SELF to it }, enemy.timer?.let { TimerSide.ENEMY to it }).toMap()

    fun diagnostics(): List<String> = diagnostics.toList()

    fun pause() { paused = true }

    fun resume() {
        paused = false
        // 暂停期间的帧不可信——基线重建，计时按单调 endAt 照常推进
        resetBaseline("paused_resume")
    }

    /** 基线重建：清证据与计数状态；计时存活（match_end 之外的复位都不动计时）。 */
    fun resetBaseline(reason: String) {
        self.clearEvidence(); enemy.clearEvidence()
        // 复位前后的观察不连续（暂停/切通道/离开游戏）——"持续"时钟不得跨越复位累计
        unreadableSinceMs = Long.MIN_VALUE; nonBattleSinceMs = Long.MIN_VALUE
        emit(TimerEvent.BaselineReset(null, reason))
    }

    /** 手动撤销一侧全部推断状态：计时、基线、证据——纠错后从头建立。 */
    fun cancelTimer(side: TimerSide) {
        val s = select(side)
        s.timer = null
        s.clearEvidence()
    }

    /**
     * 逐格入口：每帧两侧格子状态（null=该侧不可读）。battle=false 整帧按不可读处理，
     * 只推进"持续非战斗"时钟。返回事件与本帧计数。帧时间必须单调递增。
     */
    fun onCells(
        selfCells: List<DotState>?,
        enemyCells: List<DotState>?,
        frameAtMs: Long = clock(),
        battle: Boolean = true,
    ): FrameResult {
        if (paused) return FrameResult(emptyList(), emptyMap())
        if (frameAtMs <= lastFrameAtMs) {
            log("stale frame dropped @$frameAtMs", frameAtMs)
            return FrameResult(emptyList(), emptyMap())
        }
        lastFrameAtMs = frameAtMs

        if (!battle) {
            if (nonBattleSinceMs == Long.MIN_VALUE) nonBattleSinceMs = frameAtMs
            val events = mutableListOf<TimerEvent>()
            if (!matchEnded && frameAtMs - nonBattleSinceMs > config.tuning.hudLostResetMs) {
                matchEnded = true
                matchEndReset()
                events += TimerEvent.BaselineReset(null, "match_end")
            }
            return FrameResult(events, emptyMap())
        }
        nonBattleSinceMs = Long.MIN_VALUE; matchEnded = false

        val events = mutableListOf<TimerEvent>()
        val selfCount = self.tracker.update(selfCells, frameAtMs)
        val enemyCount = enemy.tracker.update(enemyCells, frameAtMs)
        val counts = mutableMapOf<TimerSide, Int>()
        selfCount?.let { counts[TimerSide.SELF] = it }
        enemyCount?.let { counts[TimerSide.ENEMY] = it }
        if (selfCount == null && enemyCount == null) {
            if (unreadableSinceMs == Long.MIN_VALUE) unreadableSinceMs = frameAtMs
            if (frameAtMs - unreadableSinceMs > config.tuning.hudLostResetMs) {
                resetBaseline("hud_lost")                  // 计时保留；时钟随之归零，再满一个周期才会重触发
                events += TimerEvent.BaselineReset(null, "hud_lost")
            }
            return FrameResult(events, counts)
        }
        unreadableSinceMs = Long.MIN_VALUE
        feedSide(self, selfCount, frameAtMs, events)
        feedSide(enemy, enemyCount, frameAtMs, events)
        return FrameResult(events, counts)
    }

    /**
     * 计数口径兼容入口（回放/未改造调用方）：计数合成规范豆形格列后转 onCells。
     * 返回类型与 v1 保持一致（List<TimerEvent>），服务侧 `eng.onFrame(...)` 调用原样可编译。
     */
    fun onFrame(selfCount: Int?, enemyCount: Int?, frameAtMs: Long = clock(), battle: Boolean = true): List<TimerEvent> =
        onCells(cellsForCount(TimerSide.SELF, selfCount), cellsForCount(TimerSide.ENEMY, enemyCount), frameAtMs, battle).events

    private fun feedSide(s: SideState, count: Int?, atMs: Long, events: MutableList<TimerEvent>) {
        val t = s.confirmer.update(count, atMs) ?: return
        if (t.from == null) {                          // 首个稳定计数 = 基线，不是事件
            events += TimerEvent.CountConfirmed(s.side, t.to)
            return
        }
        events += TimerEvent.CountConfirmed(s.side, t.to)
        if (t.to > t.from) {                           // 涨豆：先查"弹回"再记增益
            if (retractIfRebound(s, t, atMs, events)) return
            s.lastGainAnchorMs = t.firstSeenAtMs
            events += TimerEvent.GainConfirmed(s.side, t.from, t.to)
            return
        }
        evaluateDrop(s, t.from, t, events)
    }

    private fun evaluateDrop(s: SideState, from: Int, t: CountConfirmer.Transition, events: MutableList<TimerEvent>) {
        val window = maxOf(config.tuning.cascadeWindowMs, config.tuning.reboundRetractMs)
        s.recentDrops.removeAll { t.firstSeenAtMs - it.seenAtMs > window }
        val mark = judgeDrop(s, from, t, events)
        s.recentDrops += mark
        if (t.to == 0) s.lastZeroDrop = mark
    }

    /** 掉豆判定表（§7.2 D0-D5，按顺序短路）。返回本次掉落的可撤销记录。 */
    private fun judgeDrop(
        s: SideState,
        from: Int,
        t: CountConfirmer.Transition,
        events: MutableList<TimerEvent>,
    ): DropMark {
        val seenAt = t.firstSeenAtMs
        val uncertain = t.gapMs > config.tuning.uncertainGapMs
        val anchor = if (uncertain) t.lastOldSeenAtMs + t.gapMs / 2 else seenAt
        val end = anchor + config.cooldownMs
        val notTimed = DropMark(from, seenAt)

        if (t.gapMs > config.tuning.maxAnchorGapMs) {                        // D0
            events += TimerEvent.AmbiguousDrop(s.side, from, t.to, anchor, "gap")
            return notTimed
        }
        // 采样会漏掉扣豆链的中间值，链上每一步可能是 −1 也可能是 −2/−3，D1 与 D3 的口径必须一致
        val chain = s.recentDrops.filter { seenAt - it.seenAtMs <= config.tuning.cascadeWindowMs }
        if (t.to == 0) {                                                      // D1
            val other = select(if (s.side == TimerSide.SELF) TimerSide.ENEMY else TimerSide.SELF)
            val otherZero = other.lastZeroDrop
            if (otherZero != null && abs(seenAt - otherZero.seenAtMs) <= config.tuning.collapseWindowMs) {
                // 双侧近同时"掉到 0"=豆行整排消失（转场/结算）：
                // 只回滚对侧"由那次归零创建"的计时，更早的真实计时不连坐。
                refute(other, otherZero, "collapse", events)
                // 本侧若是连续掉到 0，链上先起算的那次同样是整排消失的一部分
                chain.asReversed().forEach { refute(s, it, "collapse", events) }
                events += TimerEvent.AmbiguousDrop(s.side, from, t.to, anchor, "collapse")
                return notTimed
            }
        }
        s.lastGainAnchorMs?.let { gainAt ->                                   // D2
            if (anchor - gainAt <= config.tuning.gainFlickerMs) {
                events += TimerEvent.GainFlickerIgnored(s.side, from, t.to, anchor)
                return notTimed
            }
        }
        if (t.to < from - 1 || chain.isNotEmpty()) {                          // D3
            chain.asReversed().forEach { refute(s, it, "cascade", events) }
            events += TimerEvent.MultiDrop(s.side, from, t.to, anchor)
            return notTimed
        }
        // D4 冷却先验：以首次目击时刻判余量——掉落不会晚于目击，确认被遮挡拖后不能"熬"过冷却
        val running = s.timer
        val remaining = running?.remaining(seenAt) ?: 0
        if (running != null && remaining > config.tuning.cooldownGraceMs) {
            s.timer = running.copy(altEndAtMs = end)
            events += TimerEvent.CooldownDrop(s.side, from, t.to, anchor, remaining)
            return DropMark(from, seenAt, altEndAtMs = end)
        }
        startTimer(s, anchor, end, uncertain)                                 // D5 起算
        events += TimerEvent.SubstitutionStarted(s.side, anchor, end, from, t.to, t.gapMs, uncertain)
        return DropMark(from, seenAt, startedAnchorMs = anchor)
    }

    /**
     * 涨豆落回到"当前计时那次掉落"的原水平且离该掉落锚点 ≤reboundRetractMs → 假掉落，回滚。
     * 只回滚创建了当前计时的那次掉落；冷却冲突掉豆不参与。
     */
    private fun retractIfRebound(
        s: SideState,
        t: CountConfirmer.Transition,
        now: Long,
        events: MutableList<TimerEvent>,
    ): Boolean {
        val tm = s.timer ?: return false
        if (tm.remaining(now) <= 0) return false                     // 已到期不回滚
        val drop = s.recentDrops.lastOrNull { it.startedAnchorMs == tm.anchorAtMs } ?: return false
        if (t.firstSeenAtMs - tm.anchorAtMs > config.tuning.reboundRetractMs) return false
        if (t.to < drop.fromCount) return false                      // 未弹回掉前水平
        refute(s, drop, "rebound", events)
        s.recentDrops.clear()                                        // 假掉落不得与随后的真掉落连成扣豆链
        return true
    }

    /** 撤销一次被证伪掉落的后果：它起算的计时（仍是当前计时才动）恢复前任；它写入的备选截止作废。 */
    private fun refute(s: SideState, drop: DropMark, reason: String, events: MutableList<TimerEvent>) {
        val tm = s.timer ?: return
        if (drop.startedAnchorMs == tm.anchorAtMs) {
            s.timer = tm.prevTimer
            events += TimerEvent.TimerRetracted(s.side, reason, tm.endAtMs)
        } else if (drop.altEndAtMs != null && drop.altEndAtMs == tm.altEndAtMs) {
            s.timer = tm.copy(altEndAtMs = null)
        }
    }

    private fun startTimer(s: SideState, anchor: Long, end: Long, uncertain: Boolean) {
        s.timer = SideTimer(
            side = s.side, active = true, endAtMs = end, suspected = true,
            anchorAtMs = anchor, eventAtMs = anchor, uncertain = uncertain,
            // 证伪窗只有几百毫秒，回滚至多退一任；更早的前任留着只会让链表随对局无限变长
            prevTimer = s.timer?.copy(prevTimer = null),
        )
    }

    /** 持续非战斗超时：清计时与基线（比赛结束语义），等下一局重新建立。 */
    private fun matchEndReset() {
        for (s in listOf(self, enemy)) {
            s.timer = null
            s.clearEvidence()
        }
        emit(TimerEvent.BaselineReset(null, "match_end"))
    }

    private fun select(side: TimerSide) = if (side == TimerSide.SELF) self else enemy

    private fun log(msg: String, atMs: Long) {
        if (diagnostics.size >= 200) diagnostics.removeFirst()
        diagnostics.addLast("$atMs $msg")
    }

    private fun emit(event: TimerEvent) = log(event.toString(), clock())

    companion object {
        /** 计数 → 规范豆形格列（SELF 左锚 L..E..、ENEMY 右锚 E..L..）；null→null。 */
        internal fun cellsForCount(side: TimerSide, count: Int?): List<DotState>? {
            if (count == null) return null
            val n = count.coerceIn(0, 4)
            return when (side) {
                TimerSide.SELF -> List(4) { if (it < n) DotState.LIT else DotState.EMPTY }
                TimerSide.ENEMY -> List(4) { if (it >= 4 - n) DotState.LIT else DotState.EMPTY }
            }
        }
    }
}

/** 服务级运行状态：与每侧计时状态分离。 */
enum class TimerServiceState {
    DISABLED, NEEDS_PERMISSION, NEEDS_CALIBRATION,
    WAITING_FOR_GAME, MONITORING, PAUSED, ERROR,
}

/**
 * 启动协调状态机（纯函数式转移，副作用由调用方执行）。
 * onAppVisible 幂等：只在 DISABLED/NEEDS_PERMISSION/PAUSED(下次打开时) 下推进。
 */
class TimerStateMachine(
    private var state: TimerServiceState = TimerServiceState.DISABLED,
) {
    val current: TimerServiceState get() = state

    fun transition(event: LaunchEvent): TimerServiceState {
        state = when (event) {
            LaunchEvent.AppOpened -> when (state) {
                TimerServiceState.DISABLED, TimerServiceState.NEEDS_PERMISSION, TimerServiceState.ERROR ->
                    TimerServiceState.NEEDS_PERMISSION
                else -> state
            }
            LaunchEvent.PermissionGranted -> if (state == TimerServiceState.NEEDS_PERMISSION)
                TimerServiceState.NEEDS_CALIBRATION else state
            LaunchEvent.PermissionDenied -> TimerServiceState.NEEDS_PERMISSION
            LaunchEvent.Calibrated -> if (state == TimerServiceState.NEEDS_CALIBRATION)
                TimerServiceState.WAITING_FOR_GAME else state
            LaunchEvent.GameForeground -> if (state == TimerServiceState.WAITING_FOR_GAME)
                TimerServiceState.MONITORING else state
            LaunchEvent.GameLeft -> if (state == TimerServiceState.MONITORING)
                TimerServiceState.WAITING_FOR_GAME else state
            LaunchEvent.Pause -> if (state == TimerServiceState.MONITORING ||
                state == TimerServiceState.WAITING_FOR_GAME) TimerServiceState.PAUSED else state
            LaunchEvent.Resume -> if (state == TimerServiceState.PAUSED)
                TimerServiceState.WAITING_FOR_GAME else state
            LaunchEvent.Stop, LaunchEvent.Disabled -> TimerServiceState.DISABLED
            LaunchEvent.SessionLost -> when (state) {
                TimerServiceState.MONITORING, TimerServiceState.WAITING_FOR_GAME,
                TimerServiceState.PAUSED, TimerServiceState.NEEDS_CALIBRATION -> TimerServiceState.NEEDS_PERMISSION
                else -> state
            }
            is LaunchEvent.Failed -> TimerServiceState.ERROR
        }
        return state
    }
}

sealed class LaunchEvent {
    data object AppOpened : LaunchEvent()
    data object PermissionGranted : LaunchEvent()
    data object PermissionDenied : LaunchEvent()
    data object Calibrated : LaunchEvent()
    data object GameForeground : LaunchEvent()
    data object GameLeft : LaunchEvent()
    data object Pause : LaunchEvent()
    data object Resume : LaunchEvent()
    data object Stop : LaunchEvent()
    data object Disabled : LaunchEvent()
    data object SessionLost : LaunchEvent()
    data class Failed(val message: String) : LaunchEvent()
}
