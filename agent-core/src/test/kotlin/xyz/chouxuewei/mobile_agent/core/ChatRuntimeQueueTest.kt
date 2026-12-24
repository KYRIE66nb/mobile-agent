package xyz.chouxuewei.mobile_agent.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 排队消息与其执行策略必须同生共死：策略丢失时宁可不执行，也不能按交互式权限执行。 */
class ChatRuntimeQueueTest {
    private val provider = FakeToolProvider(listOf(
        fakeTool("read"), fakeTool("send_message", ToolSideEffect.EXTERNAL_WRITE),
    )) { ToolResult("{}", "done") }
    private val policy = RunPolicy(setOf("read"), gate = ScopeGate(setOf("read"), "测试"))

    @Test fun `policy survives a failed run start`() = runtimeTest { scope ->
        var failures = 1
        val store = object : RecordingConversationStore() {
            override suspend fun beginRun(id: String, triggerId: String, model: String): Run {
                if (failures-- > 0) throw IllegalStateException("数据库暂时不可用")
                return memory.beginRun(id, triggerId, model)
            }
        }
        val gateway = ScriptedGateway { _, _ -> say("完成") }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope,
            tools = ToolRegistry(listOf(provider)), toolPermissions = fullAccess)
        runtime.send("c", "触发器任务", emptyList(), policy = policy); runtime.awaitIdle()
        assertEquals(0, gateway.requests.size)
        runtime.send("c", "用户消息", emptyList())
        waitUntil { gateway.requests.size == 2 }; runtime.awaitIdle()
        assertEquals("触发器任务", gateway.requests[0].messages.last().content)
        assertEquals(listOf("read"), gateway.requests[0].tools.map { it.id })
        assertEquals(listOf("read", "send_message"), gateway.requests[1].tools.map { it.id })
    }

    @Test fun `queued message of unknown origin is refused without calling the model`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val gateway = ScriptedGateway { _, _ -> say("完成") }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope,
            tools = ToolRegistry(listOf(provider)), toolPermissions = fullAccess)
        runtime.ready()
        // 例如导入的备份里残留的排队消息：本进程从未收到过它的策略。
        store.memory.enqueue("c", "来源不明的触发器任务", emptyList())
        runtime.send("c", "用户消息", emptyList())
        waitUntil { store.memory.runs.size == 2 }; runtime.awaitIdle()
        assertEquals(listOf(RunStatus.FAILED, RunStatus.SUCCEEDED), store.memory.runs.map { it.status })
        assertEquals("用户消息", gateway.requests.single().messages.last { it.role == "user" }.content)
    }

    @Test fun `message queued during a failed manual summary is still answered`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        repeat(4) { store.memory.add(MessageRole.USER, "问题$it"); store.memory.add(MessageRole.ASSISTANT, "回答$it") }
        val summarizing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val gateway = ScriptedGateway { index, _ ->
            if (index == 0) { summarizing.complete(Unit); release.await(); emit(ModelEvent.Error("摘要失败")) } else say("回复")
        }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope)
        runtime.compact("c"); summarizing.await()
        runtime.send("c", "整理期间发送", emptyList())
        release.complete(Unit)
        waitUntil(2_000) { store.memory.runs.singleOrNull()?.status == RunStatus.SUCCEEDED }
        assertTrue(store.memory.history.none { it.status == MessageStatus.QUEUED })
    }

    /** 触发器以“会话离开 active”判断任务结束；接续排队消息时出现空档会让它读到上一条的结果。 */
    @Test fun `conversation stays active while handing over to the queued message`() = runtimeTest { scope ->
        val started = CompletableDeferred<Unit>()
        val gateway = ScriptedGateway { index, _ -> if (index == 0) { started.complete(Unit); awaitCancellation() } else say("回复") }
        val store = RecordingConversationStore()
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope)
        val seen = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        val watcher = launch(Dispatchers.Unconfined) { runtime.active.collect { seen += it } }
        runtime.send("c", "第一条", emptyList()); started.await()
        runtime.send("c", "补充", emptyList()); runtime.stop("c")
        waitUntil { store.memory.runs.lastOrNull()?.status == RunStatus.SUCCEEDED }; runtime.awaitIdle()
        watcher.cancel()
        assertEquals(listOf(emptySet(), setOf("c"), emptySet()), seen.toList())
    }
}
