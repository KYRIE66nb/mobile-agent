package xyz.chouxuewei.mobile_agent.core

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只有当前执行真正被取消才算“用户已停止”；下游超时是故障，停止在任何时刻都要落到终态。 */
class ChatRuntimeCancellationTest {

    @Test fun `tool internal timeout becomes a tool error and the run continues`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val provider = FakeToolProvider("slow") { withTimeout(30) { delay(60_000) }; error("unreachable") }
        val gateway = ScriptedGateway { index, _ -> if (index == 0) callTool("slow") else say("已改用其它方式") }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope,
            tools = ToolRegistry(listOf(provider)), toolPermissions = fullAccess)
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        assertEquals(RunStatus.SUCCEEDED, store.memory.runs.single().status)
        assertEquals(ToolCallStatus.FAILED, store.toolRecords.single().status)
        val toolTurn = gateway.requests.last().messages.last { it.role == "tool" }
        assertTrue(toolTurn.content, toolTurn.content.asJsonObject().containsKey("error"))
    }

    @Test fun `tool awaiting work cancelled elsewhere is a tool error`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val dead = CompletableDeferred<ToolResult>().apply { cancel() }
        val provider = FakeToolProvider("dead") { dead.await() }
        val gateway = ScriptedGateway { index, _ -> if (index == 0) callTool("dead") else say("继续") }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope,
            tools = ToolRegistry(listOf(provider)), toolPermissions = fullAccess)
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        assertEquals(RunStatus.SUCCEEDED, store.memory.runs.single().status)
        assertEquals(ToolCallStatus.FAILED, store.toolRecords.single().status)
    }

    @Test fun `user stop during a tool is still a cancellation`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val entered = CompletableDeferred<Unit>()
        val provider = FakeToolProvider("wait") { entered.complete(Unit); awaitCancellation() }
        val gateway = ScriptedGateway { _, _ -> callTool("wait") }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope,
            tools = ToolRegistry(listOf(provider)), toolPermissions = fullAccess)
        runtime.send("c", "执行", emptyList()); entered.await(); runtime.stop("c"); runtime.awaitIdle()
        assertEquals(RunStatus.CANCELLED, store.memory.runs.single().status)
        assertEquals(ToolCallStatus.CANCELLED, store.toolRecords.single().status)
        assertEquals(1, gateway.requests.size)
    }

    @Test fun `timeout while resolving the connection is reported as a failure`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val runtime = ChatRuntime(store, { withTimeout(30) { awaitCancellation() } }, scope)
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        assertEquals(RunStatus.FAILED, store.memory.runs.single().status)
        assertFalse(store.reply.error.orEmpty(), store.reply.error.orEmpty().contains("Timed out"))
    }

    @Test fun `safety check timeout asks the user instead of ending the run`() = runBlocking {
        val gate = LlmDecisionGate(ScriptedGateway { _, _ -> awaitCancellation() }, timeoutMs = 30)
        val verdict = gate.gate(GateRequest("请求", "tool", "工具", "{}"))
        assertTrue(verdict.toString(), verdict is GateVerdict.Confirm)
    }

    @Test fun `stop during failure bookkeeping never leaves the reply generating`() = runtimeTest { scope ->
        val entered = CompletableDeferred<Unit>()
        val store = object : RecordingConversationStore() {
            override suspend fun finishRun(
                run: Run, text: String, assistantSteps: List<AssistantStep>,
                reasoningDurationMillis: Long?, status: RunStatus, error: String?,
            ) {
                if (status == RunStatus.FAILED) { entered.complete(Unit); delay(80) }
                memory.finishRun(run, text, assistantSteps, reasoningDurationMillis, status, error)
            }
        }
        val gateway = ScriptedGateway { _, _ -> emit(ModelEvent.Error("服务异常")) }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope)
        runtime.send("c", "执行", emptyList()); entered.await(); runtime.stop("c"); runtime.awaitIdle()
        assertEquals(RunStatus.FAILED, store.memory.runs.single().status)
        assertEquals(MessageStatus.FAILED, store.reply.status)
    }

    @Test fun `stop while loading an image is a cancellation not an image error`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val loading = CompletableDeferred<Unit>()
        val runtime = ChatRuntime(store, { connectionTo(ScriptedGateway { _, _ -> say("不应到达") }) }, scope,
            attachmentLoader = { loading.complete(Unit); awaitCancellation() })
        runtime.send("c", "看图", listOf(AttachmentRef("content://a", "a.png", "image/png")))
        loading.await(); runtime.stop("c"); runtime.awaitIdle()
        assertEquals(RunStatus.CANCELLED, store.memory.runs.single().status)
    }

    /** Unconfined 让等待方在 stop 持锁期间就地恢复，稳定复现“已取消协程抢锁失败”的窗口。 */
    @Test fun `stopping while waiting for approval removes the approval card`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = RecordingConversationStore()
            val askEveryTime = object : ToolPermissionStore by fullAccess {
                override val accesses = flowOf(emptyMap<String, ToolAccess>())
                override suspend fun access(capabilityId: String) = ToolAccess()
            }
            val provider = FakeToolProvider(listOf(fakeTool("write", ToolSideEffect.LOCAL_WRITE, requiresApproval = true))) {
                ToolResult("{}", "done")
            }
            val runtime = ChatRuntime(store, { connectionTo(ScriptedGateway { _, _ -> callTool("write") }) }, scope,
                tools = ToolRegistry(listOf(provider)), toolPermissions = askEveryTime)
            runtime.send("c", "写入", emptyList())
            waitUntil { runtime.approvals.value.isNotEmpty() }
            runtime.stop("c"); runtime.awaitIdle()
            assertTrue(runtime.approvals.value.toString(), runtime.approvals.value.isEmpty())
            assertEquals(ToolCallStatus.CANCELLED, store.toolRecords.single().status)
        } finally { scope.cancel() }
    }

    /** 调度器暂扣启动任务，稳定复现“停止先于协程体执行”。 */
    @Test fun `conversation stays usable after stopping an undispatched run`() = runBlocking {
        val gated = object : CoroutineDispatcher() {
            val held = ConcurrentLinkedQueue<Runnable>()
            @Volatile var hold = false
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (hold) held += block else Dispatchers.Default.dispatch(context, block)
            }
            fun releaseAll() { hold = false; while (true) (held.poll() ?: return).run() }
        }
        val runScope = CoroutineScope(SupervisorJob() + gated)
        try {
            val store = RecordingConversationStore()
            val gateway = ScriptedGateway { _, _ -> say("回复") }
            val runtime = ChatRuntime(store, { connectionTo(gateway) }, runScope)
            runtime.ready()
            gated.hold = true
            runtime.send("c", "发送后立即停止", emptyList())
            runtime.stop("c")
            gated.releaseAll()
            runtime.awaitIdle()
            // 停止针对的就是这条消息：必须落成“已停止”，不能在清理阶段又把它重新跑一遍。
            assertEquals(0, gateway.requests.size)
            assertEquals(RunStatus.CANCELLED, store.memory.runs.single().status)
            runtime.send("c", "下一条", emptyList())
            waitUntil { store.memory.runs.size == 2 && store.memory.runs.last().status == RunStatus.SUCCEEDED }
            runtime.awaitIdle()
        } finally { runScope.cancel() }
    }
}
