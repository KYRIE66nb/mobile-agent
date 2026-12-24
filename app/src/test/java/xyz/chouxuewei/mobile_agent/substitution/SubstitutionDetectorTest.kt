package xyz.chouxuewei.mobile_agent.substitution

import android.graphics.Bitmap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.substitution.DotState
import xyz.chouxuewei.mobile_agent.core.substitution.TimerConfig
import xyz.chouxuewei.mobile_agent.core.substitution.TimerEvent
import xyz.chouxuewei.mobile_agent.core.substitution.TimerSide
import xyz.chouxuewei.mobile_agent.device.capture.FrameAccess

class SubstitutionDetectorTest {

    /** 按物理左右两排的亮豆数合成像素：左排自左点亮、右排自右点亮（默认布局）。 */
    private class BeadFrame(
        private val left: Int, private val right: Int,
        override val width: Int = 1920, override val height: Int = 1080,
    ) : FrameAccess {
        override fun contains(l: Int, t: Int, r: Int, b: Int) =
            l >= 0 && t >= 0 && r <= width && b <= height && r > l && b > t
        override fun sample(l: Int, t: Int, r: Int, b: Int, grid: Int): IntArray {
            val center = (l + r) / 2f / width
            val lit = if (center < 0.5f) ((center - 0.03f) / 0.0475f).toInt() < left
            else ((center - 0.78f) / 0.0475f).toInt() >= 4 - right
            // 熄灭豆槽是偏蓝的深藏青，近灰的暗色会被当成暗景而非豆槽
            return IntArray(grid * grid) { if (lit) 0xFFF0AA32.toInt() else 0xFF142850.toInt() }
        }
        override fun crop(l: Int, t: Int, r: Int, b: Int): Bitmap? = null
        override fun snapshot(targetWidth: Int): Bitmap = throw UnsupportedOperationException()
    }

    private var now = 1_000L
    private val config = TimerConfig(calibrated = true)
    private fun detector(cfg: TimerConfig = config) = SubstitutionDetector(cfg) { now }

    private fun SubstitutionDetector.feed(left: Int, right: Int, frames: Int = 2, w: Int = 1920, h: Int = 1080): List<TimerEvent> =
        (1..frames).flatMap {
            now += 100
            observe(BeadFrame(left, right, w, h), now, null)!!.result.events
        }

    private fun SubstitutionDetector.active(side: TimerSide) =
        timers(now).let { if (side == TimerSide.SELF) it.first else it.second }.active

    // ---- 采样节流 ----

    @Test fun `frame arriving slightly early still counts as due`() {
        // 60fps 源、66ms 间隔：第 4 帧理论 66.7ms，抖动提前 3ms 不能再等到 83ms
        assertTrue(sampleDue(1_063, 1_000, 66))
        assertFalse(sampleDue(1_050, 1_000, 66))
        // 小间隔的容差按比例缩小，不会把 40ms 采成 33ms
        assertFalse(sampleDue(1_033, 1_000, 40))
    }

    @Test fun `jittered 60fps source is sampled at the configured rate`() {
        val random = java.util.Random(7)
        var last = 0L; var samples = 0
        val frames = 6_000
        repeat(frames) { k ->
            val at = 1_000 + (k * 1000.0 / 60 + random.nextDouble() * 4).toLong()
            if (sampleDue(at, last, 66)) { last = at; samples++ }
        }
        val meanInterval = frames * 1000.0 / 60 / samples
        assertEquals(66.7, meanInterval, 1.0)
    }

    @Test fun `frames inside the interval are not observed`() {
        val d = detector()
        assertNotNull(d.observe(BeadFrame(4, 4), 1_000, null))
        assertNull(d.observe(BeadFrame(4, 4), 1_016, null))
    }

    // ---- 配置热更新 ----

    @Test fun `running timer survives a cooldown change`() {
        val d = detector()
        d.feed(4, 4); d.feed(4, 3)
        assertTrue(d.active(TimerSide.ENEMY))
        d.applyConfig(config.copy(cooldownMs = 12_000))
        assertTrue(d.active(TimerSide.ENEMY))
    }

    /**
     * 采集线程不停起算、主线程不停换引擎：只要起算事件已经报出，计时就不能随旧引擎一起丢。
     * 结转与替换之间只有极短的窗口，靠持续争用撞出来。
     */
    @Test fun `timer started while config is being replaced is never lost`() {
        val d = detector()
        val done = AtomicBoolean()
        var startedCount = 0; var lost = 0
        val capture = thread {
            var at = 1_000L
            while (startedCount < 20_000 && !done.get()) {
                at += 20_000 // 上一次冷却早已结束
                var started = false
                for (right in intArrayOf(4, 4, 3, 3)) {
                    at += 100
                    started = d.observe(BeadFrame(4, right), at, null)!!.result.events
                        .any { it is TimerEvent.SubstitutionStarted }
                }
                if (!started) continue
                startedCount++
                val deadline = System.nanoTime() + 20_000 // 等可能正在进行的替换做完
                while (System.nanoTime() < deadline) Unit
                if (d.timers(at).second.let { it.remaining(at) } == 0L) lost++
            }
            done.set(true)
        }
        val giveUpAt = System.nanoTime() + 5_000_000_000
        var flip = false
        while (!done.get() && System.nanoTime() < giveUpAt) {
            flip = !flip
            d.applyConfig(config.copy(cooldownMs = if (flip) 12_000 else 13_000))
            val next = System.nanoTime() + 5_000
            while (System.nanoTime() < next) Unit
        }
        done.set(true)
        capture.join()
        assertTrue("未发生任何起算，争用没有覆盖到", startedCount > 0)
        assertEquals("起算 $startedCount 次", 0, lost)
    }

    @Test fun `pause survives an engine rebuild`() {
        val d = detector()
        d.feed(4, 4)
        d.pause()
        d.applyConfig(config.copy(cooldownMs = 12_000))
        assertNull(d.observe(BeadFrame(4, 3), now + 100, null))
        d.resume()
        assertNotNull(d.observe(BeadFrame(4, 3), now + 200, null))
    }

    @Test fun `swapping sides clears timers and reads the opposite rows`() {
        val d = detector()
        d.feed(4, 4); d.feed(4, 3)
        d.applyConfig(config.copy(swapSides = true))
        assertFalse(d.active(TimerSide.ENEMY))
        now += 100
        val counts = d.observe(BeadFrame(left = 4, right = 2), now, null)!!.result.counts
        assertEquals(2, counts[TimerSide.SELF]); assertEquals(4, counts[TimerSide.ENEMY])
        // 换边后的首组读数只建基线，不能拿换边前的读数当掉豆
        assertTrue(d.feed(4, 2).none { it is TimerEvent.SubstitutionStarted })
    }

    @Test fun `unrelated setting change keeps the baseline`() {
        val d = detector()
        d.feed(4, 4)
        d.applyConfig(config.copy(overlayX = 10, showSelfTimer = false))
        assertTrue(d.feed(4, 3).any { it is TimerEvent.SubstitutionStarted })
    }

    // ---- 几何与遮挡 ----

    @Test fun `frame size change rebuilds the baseline instead of reporting a drop`() {
        val d = detector()
        d.feed(4, 4)
        assertTrue(d.feed(4, 3, w = 2400).none { it is TimerEvent.SubstitutionStarted })
        assertEquals(2400 to 1080, d.frameSize())
        assertTrue(d.feed(4, 2, w = 2400).any { it is TimerEvent.SubstitutionStarted })
    }

    @Test fun `covered cells are reported in place as unknown`() {
        val d = detector()
        // 压住我方第 1 格
        val occluder = intArrayOf(0, 0, 100, 1080)
        val seen = d.observe(BeadFrame(4, 4), 1_000, occluder)!!
        assertEquals(listOf(DotState.UNKNOWN, DotState.LIT, DotState.LIT, DotState.LIT), seen.selfCells)
        assertTrue(d.coversBeads(occluder))
        assertFalse(d.coversBeads(intArrayOf(800, 400, 1000, 600)))
    }

    @Test fun `manual reset clears timers and lifts pause`() {
        val d = detector()
        d.feed(4, 4); d.feed(4, 3)
        d.pause()
        d.reset()
        assertFalse(d.active(TimerSide.ENEMY))
        d.feed(4, 3)
        assertTrue(d.feed(4, 2).any { it is TimerEvent.SubstitutionStarted })
    }
}
