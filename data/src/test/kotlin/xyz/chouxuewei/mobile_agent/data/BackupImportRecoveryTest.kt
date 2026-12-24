package xyz.chouxuewei.mobile_agent.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.MessageStatus
import xyz.chouxuewei.mobile_agent.core.RunStatus
import xyz.chouxuewei.mobile_agent.core.ToolCallStatus

/** 回复进行中导出的备份在本机没有执行者，导入后不能留下任何“进行中”的状态。 */
class BackupImportRecoveryTest {
    private fun message(id: String, status: MessageStatus) =
        MessageEntity(id, "c", 1, "USER", "正文", status.name, 1, "[]", 3, null, "", null)
    private fun run(id: String, status: RunStatus) = RunEntity(id, "c", "t", "r", status.name, "m", 1, null, null)
    private fun call(id: String, status: ToolCallStatus) =
        ToolCallEntity(id, "c", "r", "m", "tool", "{}", status.name, null, null, null, 1, 1)

    private val settled = ConversationBackup.Bundle(
        conversations = emptyList(),
        messages = MessageStatus.entries.map { message(it.name, it) },
        runs = RunStatus.entries.map { run(it.name, it) },
        toolCalls = ToolCallStatus.entries.map { call(it.name, it) },
        snapshots = emptyList(),
    ).withInterruptedWorkSettled(now = 9)

    @Test fun `unfinished rows become interrupted with a reason`() {
        val messages = settled.messages.filter { it.id in setOf("QUEUED", "GENERATING") }
        assertEquals(listOf("INTERRUPTED", "INTERRUPTED"), messages.map { it.status })
        messages.forEach { assertNotNull(it.error) }
        val run = settled.runs.single { it.id == "GENERATING" }
        assertEquals("INTERRUPTED" to 9L, run.status to run.finishedAt)
        val calls = settled.toolCalls.filter { it.id in setOf("RECEIVED", "WAITING_APPROVAL", "EXECUTING") }
        assertEquals(List(3) { "INTERRUPTED" }, calls.map { it.status })
    }

    @Test fun `finished rows are untouched so snapshots still match`() {
        val unfinished = setOf("QUEUED", "GENERATING", "RECEIVED", "WAITING_APPROVAL", "EXECUTING")
        settled.messages.filter { it.id !in unfinished }.forEach { assertEquals(message(it.id, MessageStatus.valueOf(it.id)), it) }
        settled.runs.filter { it.id !in unfinished }.forEach { assertEquals(run(it.id, RunStatus.valueOf(it.id)), it) }
        settled.toolCalls.filter { it.id !in unfinished }.forEach { assertEquals(call(it.id, ToolCallStatus.valueOf(it.id)), it) }
    }
}
