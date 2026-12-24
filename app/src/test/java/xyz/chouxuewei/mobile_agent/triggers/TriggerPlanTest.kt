package xyz.chouxuewei.mobile_agent.triggers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.Message
import xyz.chouxuewei.mobile_agent.core.MessageRole
import xyz.chouxuewei.mobile_agent.core.MessageStatus
import xyz.chouxuewei.mobile_agent.core.TriggerEngine
import xyz.chouxuewei.mobile_agent.core.TriggerKind
import xyz.chouxuewei.mobile_agent.core.TriggerRepeat
import xyz.chouxuewei.mobile_agent.core.TriggerSpec

class TriggerPlanTest {
    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val hour = 60 * minute

    private val daily = TriggerSpec(id = "d", name = "d", kind = TriggerKind.SCHEDULE, instruction = "i",
        repeat = TriggerRepeat.DAILY, hour = 8, minute = 0)
    private val oneShot = TriggerSpec(id = "o", name = "o", kind = TriggerKind.SCHEDULE, instruction = "i",
        scheduleAtEpochMs = now - minute)
    private val interval = TriggerSpec(id = "i", name = "i", kind = TriggerKind.INTERVAL, instruction = "i",
        intervalMinutes = 15)

    private fun plan(spec: TriggerSpec, armedAt: Long?, engine: TriggerEngine = TriggerEngine { now }) =
        planTrigger(spec, armedAt, engine.nextFireAt(spec, now), now)

    @Test fun alarmDueButNotDeliveredIsStillOwed() {
        // 另一个任务保存引起重排，或开机时闹钟已被清空：nextFireAt 只会给出明天或 null。
        assertEquals(true, plan(daily, now - minute).due)
        assertNotNull(plan(daily, now - minute).nextAt)
        assertEquals(TriggerPlan(due = true, nextAt = null), plan(oneShot, now - minute))
    }

    @Test fun futureOrUnknownAlarmDoesNotRunEarly() {
        assertEquals(false, plan(daily, now + minute).due)
        assertEquals(false, plan(daily, null).due)
        assertEquals(TriggerPlan(due = false, nextAt = null), plan(oneShot, null))
    }

    @Test fun alarmMissedLongAgoOrDisabledIsDropped() {
        assertEquals(false, plan(daily, now - 13 * hour).due)
        assertEquals(TriggerPlan(due = false, nextAt = null), plan(daily.copy(enabled = false), now - minute))
    }

    @Test fun runningOnceConsumesTheRecordedAlarm() {
        val first = plan(daily, now - minute)
        assertEquals(false, plan(daily, first.nextAt).due)
    }

    @Test fun intervalKeepsGoingWhenTheRunIsRefused() {
        // 每日上限用完后 canFire 拒绝执行，下一班仍要存在，否则第二天也不会恢复。
        val engine = TriggerEngine { now }
        val exhausted = interval.copy(lastRunAt = now - 20 * minute, maxRunsPerDay = 1)
        engine.onFired(exhausted.copy(id = "other"))
        assertEquals(TriggerPlan(due = true, nextAt = now + 15 * minute), plan(exhausted, now, engine))
    }

    @Test fun intervalThatAlreadyRanIsNotRepeatedByAStaleAlarmRecord() {
        val spec = interval.copy(lastRunAt = now - minute)
        assertEquals(TriggerPlan(due = false, nextAt = now + 14 * minute), plan(spec, now - minute))
    }

    @Test fun onlyANewCompletedReplyCountsAsSuccess() {
        assertNull(runFailure("old", reply("new", "结果", MessageStatus.COMPLETE)))
        assertNotNull(runFailure("old", reply("old", "上次的结果", MessageStatus.COMPLETE)))
        assertNotNull(runFailure(null, null))
        assertNotNull(runFailure("old", reply("new", " ", MessageStatus.COMPLETE)))
        // 中途断网：已有部分正文，但这次执行失败了。
        assertEquals("网络中断", runFailure("old", reply("new", "我先查一下", MessageStatus.FAILED, "网络中断")))
    }

    private fun reply(id: String, text: String, status: MessageStatus, error: String? = null) =
        Message(id, "c", 1, MessageRole.ASSISTANT, text, status, now, error = error)

    @Test fun intervalKilledMidRunWaitsForTheNextTurn() {
        // 执行结果还没落盘进程就被杀：lastRunAt 仍是旧值，但下一班已经登记。
        val spec = interval.copy(lastRunAt = now - hour)
        assertEquals(TriggerPlan(due = false, nextAt = now + 10 * minute), plan(spec, now + 10 * minute))
        // 比一个周期还远的登记只可能来自改过的系统时间，不可信。
        assertEquals(true, plan(spec, now + 24 * hour).due)
    }
}
