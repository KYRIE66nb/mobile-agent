package xyz.chouxuewei.mobile_agent.substitution

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.chouxuewei.mobile_agent.substitution.CaptureStarvation.Verdict

class CaptureStarvationTest {

    /** 每秒检查一次，[frameAfterRestart] 表示重建后能否出一帧；返回非 ALIVE 的裁决序列。 */
    private fun run(policy: CaptureStarvation, seconds: Int, frameAfterRestart: Boolean): List<Verdict> {
        val verdicts = mutableListOf<Verdict>()
        var lastFrameAt = 0L
        for (s in 1..seconds) {
            val now = 10_000L + s * 1000L
            val v = policy.check(now, lastFrameAt)
            if (v != Verdict.ALIVE) verdicts += v
            if (v == Verdict.RESTART && frameAfterRestart) lastFrameAt = now + 50
            if (v == Verdict.DEAD) break
        }
        return verdicts
    }

    @Test fun `static picture never kills a rebind-only session`() {
        val verdicts = run(CaptureStarvation(rebindOnly = true), seconds = 300, frameAfterRestart = true)
        assertEquals(setOf(Verdict.RESTART), verdicts.toSet())
    }

    @Test fun `dead capture is declared after one failed rebind`() {
        assertEquals(
            listOf(Verdict.RESTART, Verdict.DEAD),
            run(CaptureStarvation(rebindOnly = true), seconds = 30, frameAfterRestart = false),
        )
    }

    @Test fun `recreating stops after three attempts in a minute even if each one works`() {
        assertEquals(
            listOf(Verdict.RESTART, Verdict.RESTART, Verdict.RESTART, Verdict.DEAD),
            run(CaptureStarvation(rebindOnly = false), seconds = 60, frameAfterRestart = true),
        )
    }

    @Test fun `returning to the game gets a fresh grace period`() {
        val policy = CaptureStarvation(rebindOnly = true)
        assertEquals(Verdict.ALIVE, policy.check(1_000, 1_000))
        policy.disarm()
        // 后台十分钟没有帧，回来的第一刻不能直接判饿
        assertEquals(Verdict.ALIVE, policy.check(601_000, 1_000))
        assertEquals(Verdict.ALIVE, policy.check(603_000, 1_000))
        assertEquals(Verdict.RESTART, policy.check(604_000, 1_000))
    }

    @Test fun `steady frames stay alive`() {
        val policy = CaptureStarvation(rebindOnly = false)
        for (s in 1..200) assertEquals(Verdict.ALIVE, policy.check(s * 1000L, s * 1000L - 20))
    }
}
