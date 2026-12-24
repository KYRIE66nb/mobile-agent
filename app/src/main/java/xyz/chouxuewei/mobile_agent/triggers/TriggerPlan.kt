package xyz.chouxuewei.mobile_agent.triggers

import xyz.chouxuewei.mobile_agent.core.Message
import xyz.chouxuewei.mobile_agent.core.MessageStatus
import xyz.chouxuewei.mobile_agent.core.TriggerKind
import xyz.chouxuewei.mobile_agent.core.TriggerSpec
import xyz.chouxuewei.mobile_agent.core.localizedText

/** 一次排期的结论：[due] 表示现在就该执行；[nextAt] 为 null 表示不再需要闹钟。 */
internal data class TriggerPlan(val due: Boolean, val nextAt: Long?)

/** 超过这个时长的错过不再补跑：隔天才开机时，执行昨天的动作往往已经不合时宜。 */
private const val CATCH_UP_GRACE_MS = 12 * 60 * 60_000L

/**
 * nextAt 只描述从现在往后的时刻，看不到“已登记但还没送达”的闹钟。关机错过、系统推迟送达、
 * 或等待送达期间因其他任务保存而重排时，要靠 armedAt 判断是否还欠着一次执行。
 */
internal fun planTrigger(spec: TriggerSpec, armedAt: Long?, nextAt: Long?, now: Long): TriggerPlan {
    if (spec.kind == TriggerKind.INTERVAL) {
        val period = spec.intervalMinutes * 60_000L
        // 执行结果在结束后才落盘；途中进程被杀时只有已登记的下一班能证明这次跑过，否则每次启动都会立即重跑。
        val pending = armedAt?.takeIf { it > now && it <= now + period }
        if (nextAt != null && nextAt <= now && pending != null) return TriggerPlan(due = false, nextAt = pending)
        val due = nextAt != null && nextAt <= now
        // 到点仍可能被冷却或每日上限拒绝；下一班必须照排，否则周期任务从此不再触发。
        return TriggerPlan(due, if (due) now + period else nextAt)
    }
    val missed = spec.enabled && armedAt != null && now - armedAt in 0..CATCH_UP_GRACE_MS
    return TriggerPlan(missed, nextAt)
}

/** 返回 null 表示成功，否则为失败原因。运行失败不会抛给调用方，只记录在回复消息上。 */
internal fun runFailure(previousReplyId: String?, reply: Message?): String? = when {
    // 会话会反复使用；没有新回复时最后一条仍是上一次执行的结果。
    reply == null || reply.id == previousReplyId -> localizedText("任务没有产生回复", "The task produced no reply")
    reply.status != MessageStatus.COMPLETE -> reply.error ?: reply.status.name.lowercase()
    reply.text.isBlank() -> localizedText("模型没有产出文本", "No model output")
    else -> null
}
