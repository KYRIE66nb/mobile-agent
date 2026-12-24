package xyz.chouxuewei.mobile_agent.substitution

import xyz.chouxuewei.mobile_agent.core.AgentLog
import xyz.chouxuewei.mobile_agent.core.substitution.DotClassifier
import xyz.chouxuewei.mobile_agent.core.substitution.DotState
import xyz.chouxuewei.mobile_agent.core.substitution.SceneVerdict
import xyz.chouxuewei.mobile_agent.core.substitution.SideTimer
import xyz.chouxuewei.mobile_agent.core.substitution.SubstitutionEngine
import xyz.chouxuewei.mobile_agent.core.substitution.TimerConfig
import xyz.chouxuewei.mobile_agent.core.substitution.TimerSide
import xyz.chouxuewei.mobile_agent.core.substitution.evaluateScene
import xyz.chouxuewei.mobile_agent.device.capture.FrameAccess

/**
 * 采样到期判定。帧只在源帧边界到达且带几毫秒抖动，严格要求 ≥interval 会让早到一点的帧
 * 被拒、多等整整一个源帧（60fps 下 66ms 实际变成 72~82ms，最坏 100ms 以上）——
 * 留约半帧容差，取最接近目标间隔的那一帧。
 */
internal fun sampleDue(nowMs: Long, lastMs: Long, intervalMs: Long): Boolean =
    nowMs - lastMs >= intervalMs - minOf(8L, intervalMs / 8)

/**
 * 识别会话：配置、引擎、分类器与采样几何同进同退。
 *
 * 帧在采集线程到达，暂停/重置/换边/热更新在主线程发生，引擎本身非线程安全——全部经 [lock]
 * 串行：一帧从读配置到喂引擎，要么整体发生在变更之前，要么整体发生在之后。
 * 不会出现旧布局采的格子喂给新引擎，也不会有计时起在刚被换下的引擎里。
 */
internal class SubstitutionDetector(
    private var config: TimerConfig,
    private val clock: () -> Long,
) {
    /** 一帧的观察结果；格子列表 null=该侧越界不可读。 */
    class Observation(
        val scene: SceneVerdict,
        val selfCells: List<DotState>?,
        val enemyCells: List<DotState>?,
        val result: SubstitutionEngine.FrameResult,
        /** 双方豆槽像素格（自左向右），诊断取证裁剪用。 */
        val cellRects: Map<TimerSide, List<IntArray>>,
    )

    /** 采样几何：布局/换边/帧尺寸不变时逐帧复用。 */
    private class Geometry(cfg: TimerConfig, val width: Int, val height: Int) {
        // 槽位与身份解耦：实战我方可能分到右侧——swapSides 时我方读右槽
        val cells: Map<TimerSide, List<IntArray>> = TimerSide.entries.associateWith { side ->
            val onLeft = (side == TimerSide.SELF) != cfg.swapSides
            cfg.layout.dotCells(if (onLeft) TimerSide.SELF else TimerSide.ENEMY, width, height)
        }
        val anchors: List<IntArray> = cfg.layout.hudAnchors.map { it.rect.toPixel(0, 0, width, height) }
    }

    private val lock = Any()
    private var engine = SubstitutionEngine(config, clock)
    private var classifier = DotClassifier(config.tuning)
    private var geometry: Geometry? = null
    private var frameW = 0
    private var frameH = 0
    private var lastSampleAt = Long.MIN_VALUE / 2
    private var lastLogAt = Long.MIN_VALUE / 2

    /**
     * 采集线程入口：到采样间隔才处理，返回 null 表示本帧未采样。
     * @param occluder 自家悬浮窗在帧内的矩形；压住的格子记 UNKNOWN 而不采样
     */
    fun observe(access: FrameAccess, now: Long, occluder: IntArray?): Observation? = synchronized(lock) {
        if (engine.paused || !sampleDue(now, lastSampleAt, config.frameIntervalMs)) return null
        lastSampleAt = now
        val geometry = geometryFor(access.width, access.height)
        // 诊断节流：每 ~2s 记一次观测（只记数字，不记画面）
        val logThis = AgentLog.enabled && now - lastLogAt > 2000
        if (logThis) lastLogAt = now
        val selfCells = readSide(access, geometry, TimerSide.SELF, occluder, logThis)
        val enemyCells = readSide(access, geometry, TimerSide.ENEMY, occluder, logThis)
        // 战斗场景门控：只信豆色之外的 HUD 锚点证据；锚点未标定 → UNVERIFIED
        // 不否决（转场整排消失由引擎 collapse 规则兜底）。
        val scene = evaluateScene(
            config.layout.hudAnchors,
            geometry.anchors.map { access.sample(it[0], it[1], it[2], it[3], config.tuning.sampleGrid) },
        )
        val result = engine.onCells(selfCells, enemyCells, now, scene != SceneVerdict.NOT_BATTLE)
        if (logThis) {
            AgentLog.d(TAG) {
                "observe self=${result.counts[TimerSide.SELF]} enemy=${result.counts[TimerSide.ENEMY]} scene=$scene"
            }
        }
        Observation(scene, selfCells, enemyCells, result, geometry.cells)
    }

    private fun geometryFor(width: Int, height: Int): Geometry {
        if (width != frameW || height != frameH) {
            // 帧尺寸变化 = 通道切换/旋转/内容尺寸变了——旧布局证据作废，先重建基线再喂新帧
            AgentLog.i(TAG) { "geometry changed ${frameW}x$frameH -> ${width}x$height" }
            if (frameW != 0) engine.resetBaseline("geometry_changed")
            frameW = width; frameH = height
            geometry = null
        }
        return geometry ?: Geometry(config, width, height).also { geometry = it }
    }

    private fun readSide(
        access: FrameAccess, geometry: Geometry, side: TimerSide, occluder: IntArray?, logCells: Boolean,
    ): List<DotState>? {
        val marks = if (logCells) StringBuilder() else null
        val cells = DotRowCounting.readCells(
            access, geometry.cells.getValue(side), classifier, side,
            config.tuning.sampleGrid, config.tuning.cellInnerFraction,
            masked = { cell -> occluder != null && intersects(cell, occluder) },
            onCell = marks?.let { out ->
                { r -> out.append(r.state.name[0]).append("(%.2f/%.2f) ".format(r.litRatio, r.dimRatio)) }
            },
        )
        if (marks != null) AgentLog.d(TAG) { "cells $side=${marks.trim()}" }
        return cells
    }

    /** 设置热更新：换边作废双方计时；影响检测的字段变化才重建引擎，并结转在途计时与暂停态。 */
    fun applyConfig(new: TimerConfig) = synchronized(lock) {
        val old = config
        config = new
        if (old.swapSides != new.swapSides) {
            // 身份归属翻转，旧计时/基线全部作废重建
            clearTimers()
            engine.resetBaseline("side_swap")
            geometry = null
        }
        if (old.layout != new.layout || old.tuning != new.tuning || old.cooldownMs != new.cooldownMs) {
            // 改校准/调参不清零计时（含 prevTimer 链/备选截止）；clock 必须保持同一时钟域
            val paused = engine.paused
            engine = SubstitutionEngine(new, clock, carried = engine.carriedTimers())
            if (paused) engine.pause()
            classifier = DotClassifier(new.tuning)
            geometry = null
        }
    }

    fun pause() = synchronized(lock) { engine.pause() }

    fun resume() = synchronized(lock) { engine.resume() }

    fun resetBaseline(reason: String) = synchronized(lock) { engine.resetBaseline(reason) }

    /** 手动重置：清计时 + 重建基线 + 解除暂停（否则基线永不重建，看起来像"不再计算"）。 */
    fun reset() = synchronized(lock) {
        if (engine.paused) engine.resume()
        clearTimers()
        engine.resetBaseline("manual_reset")
    }

    private fun clearTimers() = TimerSide.entries.forEach(engine::cancelTimer)

    fun timers(now: Long): Pair<SideTimer, SideTimer> = synchronized(lock) { engine.timers(now) }

    /** 最近一帧的像素尺寸；还没采样过为 0x0。 */
    fun frameSize(): Pair<Int, Int> = synchronized(lock) { frameW to frameH }

    /** 悬浮窗矩形（帧坐标）是否压住任一豆格。 */
    fun coversBeads(occluder: IntArray): Boolean = synchronized(lock) {
        geometry?.cells?.values?.any { row -> row.any { intersects(it, occluder) } } == true
    }

    private fun intersects(a: IntArray, b: IntArray): Boolean =
        a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1]

    private companion object { const val TAG = "SubTimer" }
}
