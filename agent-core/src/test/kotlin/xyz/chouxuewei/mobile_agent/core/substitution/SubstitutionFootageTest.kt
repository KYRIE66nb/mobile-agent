package xyz.chouxuewei.mobile_agent.core.substitution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPInputStream
import kotlin.math.abs

/**
 * 实录回归：docs/assets/substitution-timer-demo.mp4 的豆格像素走真实分类器与引擎。
 * 夹具由 scripts/build-substitution-fixture.py 生成（格式见脚本头注释）。
 *
 * 真值来自逐帧看图（24.25fps）：
 * - 我方 71、544 帧：金×4→青×3，与替身键出现"15"同帧；
 * - 敌方 319 帧：青×2→×1，前一帧训练场"替身"指令键点亮，随后敌方脱身换位；
 * - 我方 150–153 帧：涨满第四豆的白闪，整排不可辨认。
 * 仅一段 25 秒训练场录像、一台设备：能拦住回归，不能证明其它机型/皮肤/地图下的准确率。
 */
class SubstitutionFootageTest {
    private data class Drop(val side: TimerSide, val frame: Int, val from: Int, val to: Int)

    private val drops = listOf(
        Drop(TimerSide.SELF, 71, 4, 3),
        Drop(TimerSide.ENEMY, 319, 2, 1),
        Drop(TimerSide.SELF, 544, 4, 3),
    )
    private val flash = 150..153

    private fun timeOf(frame: Int) = frame * 1000.0 / FPS

    private fun litCount(side: TimerSide, frame: Int) = when (side) {
        TimerSide.SELF -> if (frame in 71..153 || frame >= 544) 3 else 4
        TimerSide.ENEMY -> if (frame < 319) 2 else 1
    }

    /** cells[frame][side][dot]，每格 7×7 网格；角点不投票，留 0。 */
    private val cells: List<List<List<IntArray>>> by lazy {
        val raw = GZIPInputStream(javaClass.getResourceAsStream("/substitution/demo-bead-cells.bin.gz")!!)
            .use { it.readBytes() }
        val core = (0 until 49).filter { abs(it % 7 - 3) + abs(it / 7 - 3) <= 3 }
        val frameBytes = 2 * DOTS * core.size * 3
        for (i in frameBytes until raw.size) raw[i] = (raw[i] + raw[i - frameBytes]).toByte()
        var p = 0
        fun channel() = raw[p++].toInt() and 0xFF
        List(raw.size / frameBytes) {
            List(2) { List(DOTS) { IntArray(49).also { grid -> for (i in core) grid[i] = argb(channel(), channel(), channel()) } } }
        }
    }

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun classify(transform: (Int) -> Int = { it }): List<List<List<DotState>>> {
        val classifier = DotClassifier()
        return cells.map { frame ->
            frame.mapIndexed { side, row ->
                row.map { px -> classifier.classify(IntArray(49) { transform(px[it]) }, TimerSide.values()[side]).state }
            }
        }
    }

    private fun assertNeverMisread(states: List<List<List<DotState>>>, label: String): Int {
        var unknown = 0
        states.forEachIndexed { frame, rows ->
            for (side in TimerSide.values()) {
                if (side == TimerSide.SELF && frame in flash) continue
                val expected = SubstitutionEngine.cellsForCount(side, litCount(side, frame))!!
                rows[side.ordinal].forEachIndexed { dot, state ->
                    if (state == DotState.UNKNOWN) unknown++
                    else assertEquals("$label frame=$frame $side dot=$dot", expected[dot], state)
                }
            }
        }
        return unknown
    }

    @Test fun `recorded cells are never misread and almost always readable`() {
        val states = classify()
        assertEquals(614, states.size)
        assertTrue("UNKNOWN 格过多", assertNeverMisread(states, "raw") <= 5)
        // 白闪须整排不可读，不得冒充掉豆或清空
        for (f in flash) assertTrue(states[f][TimerSide.SELF.ordinal].all { it == DotState.UNKNOWN })
    }

    @Test fun `exposure drift degrades to unknown instead of misreading`() {
        for (gain in listOf(0.6f, 0.75f, 0.9f, 1.1f, 1.3f, 1.5f)) {
            fun scale(c: Int) = (c * gain).toInt().coerceAtMost(255)
            assertNeverMisread(
                classify { argb(scale(it shr 16 and 0xFF), scale(it shr 8 and 0xFF), scale(it and 0xFF)) }, "gain=$gain",
            )
        }
    }

    @Test fun `every substitution starts exactly once at any interval and phase`() {
        val states = classify()
        for (interval in listOf(40L, 66L, 100L, 140L)) for (phase in 0 until interval step 3) {
            val label = "interval=$interval phase=$phase"
            val eng = SubstitutionEngine(TimerConfig(), clock = { 0L })
            val started = ArrayList<Pair<TimerEvent.SubstitutionStarted, Long>>()
            var t = phase
            // 采样时刻取"最近一帧已呈现的画面"，与采集端只留最新帧一致
            while (t * FPS / 1000 < states.size) {
                val (self, enemy) = states[(t * FPS / 1000).toInt()]
                for (e in eng.onCells(self, enemy, t).events) when (e) {
                    is TimerEvent.SubstitutionStarted -> started += e to t
                    is TimerEvent.CountConfirmed, is TimerEvent.GainConfirmed -> Unit
                    else -> throw AssertionError("$label 意外事件 $e")
                }
                t += interval
            }
            assertEquals(label, drops.map { Triple(it.side, it.from, it.to) }, started.map { (e, _) -> Triple(e.side, e.fromCount, e.toCount) })
            drops.zip(started).forEach { (truth, s) ->
                val (event, shownAt) = s
                assertTrue("$label 锚点误差须小于一个采样间隔", event.anchorAtMs - timeOf(truth.frame) in -1.0..interval.toDouble())
                assertTrue("$label 显示延迟须小于两个采样间隔", shownAt - timeOf(truth.frame) in 0.0..2.0 * interval)
            }
        }
    }

    private companion object {
        const val FPS = 24.25
        const val DOTS = 4
    }
}
