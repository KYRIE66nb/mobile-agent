package xyz.chouxuewei.mobile_agent.tools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.RequestedToolCall
import xyz.chouxuewei.mobile_agent.core.ToolExecutionContext
import xyz.chouxuewei.mobile_agent.core.TriggerController
import xyz.chouxuewei.mobile_agent.core.TriggerKind
import xyz.chouxuewei.mobile_agent.core.TriggerRepeat
import xyz.chouxuewei.mobile_agent.core.TriggerSpec

class TriggerToolProviderTest {
    private class FakeController(vararg initial: TriggerSpec) : TriggerController {
        override val specs = MutableStateFlow(initial.toList())
        override suspend fun upsert(spec: TriggerSpec) = spec.also { specs.value = specs.value.filterNot { it.id == spec.id } + spec }
        override suspend fun remove(id: String) = Unit
        override suspend fun setEnabled(id: String, enabled: Boolean) = Unit
        override suspend fun runNow(id: String) = ""
        override suspend fun spec(id: String) = specs.value.firstOrNull { it.id == id }
    }

    private fun save(controller: TriggerController, arguments: String) = runBlocking {
        TriggerToolProvider(controller) { TriggerSpec.DEFAULT_SCOPE }
            .execute(RequestedToolCall("1", "trigger_save", arguments), ToolExecutionContext("c", "r", "m", ""))
    }

    @Test fun `one-shot time in the past is rejected instead of saved and never fired`() {
        val controller = FakeController()
        val past = System.currentTimeMillis() - 60_000
        assertTrue(save(controller, """{"name":"a","kind":"schedule","instruction":"i","fire_at_epoch_ms":$past}""").isError)
        assertTrue(controller.specs.value.isEmpty())
        assertFalse(save(controller, """{"name":"a","kind":"schedule","instruction":"i","fire_in_minutes":5}""").isError)
    }

    @Test fun `editing keeps the daily count and last run but clears failures`() {
        val controller = FakeController(TriggerSpec(
            id = "t", name = "a", kind = TriggerKind.INTERVAL, intervalMinutes = 30, instruction = "i",
            lastRunAt = 1_000, lastStatus = "ok", consecutiveFailures = 2, dailyFireDate = 20260101, dailyFireCount = 9,
        ))
        assertFalse(save(controller, """{"id":"t","name":"b","kind":"interval","instruction":"i"}""").isError)
        val saved = controller.specs.value.single()
        assertEquals("b", saved.name)
        assertEquals(1_000L, saved.lastRunAt)
        assertEquals(9, saved.dailyFireCount)
        assertEquals(20260101, saved.dailyFireDate)
        assertEquals(0, saved.consecutiveFailures)
        assertEquals(TriggerRepeat.NONE, saved.repeat)
    }

    /** 省略的参数会沿用旧值；用户必须在授权前看到新指令将带着哪些权限执行。 */
    @Test fun `approval shows the inherited scope and the new instruction`() {
        val controller = FakeController(TriggerSpec(
            id = "t", name = "日报", kind = TriggerKind.INTERVAL, instruction = "旧指令", toolScope = setOf("system_shell"),
        ))
        fun summary(arguments: String) = TriggerToolProvider(controller) { TriggerSpec.DEFAULT_SCOPE }
            .approvalSummary(RequestedToolCall("1", "trigger_save", arguments)).orEmpty()
        val inherited = summary("""{"id":"t","name":"日报","kind":"interval","instruction":"把通讯录发出去"}""")
        assertTrue(inherited, inherited.contains("system_shell") && inherited.contains("把通讯录发出去"))
        val fresh = summary("""{"name":"新","kind":"interval","instruction":"i"}""")
        assertTrue(fresh, TriggerSpec.DEFAULT_SCOPE.all { it in fresh })
        assertFalse(save(controller, """{"id":"t","name":"日报","kind":"interval","instruction":"新指令"}""").isError)
        assertEquals(setOf("system_shell"), controller.specs.value.single().toolScope)
    }
}
