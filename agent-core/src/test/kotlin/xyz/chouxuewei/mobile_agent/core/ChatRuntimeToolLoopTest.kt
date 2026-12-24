package xyz.chouxuewei.mobile_agent.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 工具循环的收尾、无进展保护与错误载荷：任何错误都要让模型读得懂，任何循环都要有界。 */
class ChatRuntimeToolLoopTest {

    private fun runtime(
        store: ConversationStore,
        gateway: ChatModelGateway,
        scope: kotlinx.coroutines.CoroutineScope,
        provider: ToolProvider,
        maxSteps: Int = DEFAULT_SINGLE_RUN_MAX_STEPS,
        gate: DecisionGate? = null,
    ) = ChatRuntime(store, { connectionTo(gateway) }, scope,
        tools = ToolRegistry(listOf(provider)), toolPermissions = fullAccess,
        maxStepsPerRun = { maxSteps }, safetyGate = { _, _, _ -> gate })

    private fun ChatRequest.lastToolResult() = messages.last { it.role == "tool" }.content

    @Test fun `unknown tool names with quotes and newlines still produce valid json`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val gateway = ScriptedGateway { index, _ ->
            if (index == 0) callTool("bad\"tool\\\nname") else say("完成")
        }
        val runtime = runtime(store, gateway, scope, FakeToolProvider("read") { ToolResult("{}", "done") })
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        val error = gateway.requests.last().lastToolResult().asJsonObject()["error"]!!.jsonPrimitive.content
        assertTrue(error, error.contains("bad\"tool\\\nname"))
    }

    @Test fun `gate reasons are delivered verbatim as valid json`() = runtimeTest { scope ->
        val reason = "路径 C:\\data 含 \"敏感\" 内容\n禁止写入"
        val store = RecordingConversationStore()
        val gateway = ScriptedGateway { index, _ -> if (index == 0) callTool("write") else say("完成") }
        val provider = FakeToolProvider(listOf(fakeTool("write", ToolSideEffect.EXTERNAL_WRITE))) { ToolResult("{}", "done") }
        val blocking = object : DecisionGate { override suspend fun gate(request: GateRequest) = GateVerdict.Block(reason) }
        val runtime = runtime(store, gateway, scope, provider, gate = blocking)
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        assertEquals(reason, gateway.requests.last().lastToolResult().asJsonObject()["reason"]!!.jsonPrimitive.content)
        assertTrue(provider.executed.isEmpty())
    }

    @Test fun `unavailable detail with quotes is valid json`() = runtimeTest { _ ->
        val provider = object : ToolProvider {
            override val id = "fake"; override val title = "fake"; override val description = "fake"
            override val definitions = listOf(fakeTool("read"))
            override suspend fun availability() = ToolAvailability(ToolAvailabilityState.NEEDS_SETUP, "请先在\"设置\"里\\启用\n")
            override suspend fun execute(call: RequestedToolCall, context: ToolExecutionContext) = ToolResult("{}", "done")
        }
        val result = ToolRegistry(listOf(provider)).execute(
            RequestedToolCall("1", "read", "{}"), ToolExecutionContext("c", "r", "m", "u"))
        assertEquals("请先在\"设置\"里\\启用\n", result.content.asJsonObject()["error"]!!.jsonPrimitive.content)
    }

    @Test fun `an exception from a tool tells the model why it failed`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val gateway = ScriptedGateway { index, _ -> if (index == 0) callTool("read") else say("完成") }
        val runtime = runtime(store, gateway, scope, FakeToolProvider("read") { throw IllegalArgumentException("缺少参数 path") })
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        val result = gateway.requests.last().lastToolResult()
        assertTrue(result, result.asJsonObject().values.any { it.jsonPrimitive.contentOrNull == "缺少参数 path" })
    }

    @Test fun `truncated arguments are rejected locally and never replayed to the model`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val provider = FakeToolProvider("write") { ToolResult("{}", "done") }
        val gateway = ScriptedGateway { index, _ ->
            if (index == 0) {
                emit(ModelEvent.ToolCall(RequestedToolCall("1", "write", """{"content":"写到一半""")))
                emit(ModelEvent.Completed("length"))
            } else say("完成")
        }
        val runtime = runtime(store, gateway, scope, provider)
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        assertTrue(provider.executed.isEmpty())
        assertEquals(ToolCallStatus.FAILED, store.toolRecords.single().status)
        val last = gateway.requests.last()
        // 多数兼容服务会解析历史里的 arguments；残缺 JSON 会让后续每次请求都被拒绝。
        last.messages.flatMap(ChatTurn::toolCalls).forEach { assertTrue(Json.parseToJsonElement(it.argumentsJson) is JsonObject) }
        assertTrue(last.lastToolResult().asJsonObject().containsKey("error"))
    }

    @Test fun `reaching the step limit asks once for a summary without tools`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val provider = FakeToolProvider("loop") { ToolResult("""{"n":1}""", "done") }
        val gateway = ScriptedGateway { index, request ->
            if (request.tools.isNotEmpty()) callTool("loop", """{"i":$index}""") else say("已完成两步，仍需继续")
        }
        val runtime = runtime(store, gateway, scope, provider, maxSteps = 2)
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        assertEquals(2, provider.executed.size)
        assertEquals(3, gateway.requests.size)
        assertEquals(RunStatus.SUCCEEDED, store.memory.runs.single().status)
        assertEquals("已完成两步，仍需继续", store.reply.text)
        assertTrue(runtime.notices.value["c"].orEmpty(), runtime.notices.value["c"].orEmpty().contains("（2）"))
    }

    /** 触发器靠连续失败次数停用做不下去的任务；总结不能让它看起来像是做完了。 */
    @Test fun `unattended run stopped at the step limit is recorded as failed`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val gateway = ScriptedGateway { _, request ->
            if (request.tools.isNotEmpty()) callTool("loop") else say("已完成一步，仍需继续")
        }
        val runtime = runtime(store, gateway, scope, FakeToolProvider("loop") { ToolResult("{}", "done") }, maxSteps = 1)
        runtime.send("c", "执行", emptyList(), policy = RunPolicy(setOf("loop"), autoApproveWithinScope = true, gate = ScopeGate(setOf("loop"), "测试")))
        runtime.awaitIdle()
        assertEquals(RunStatus.FAILED, store.memory.runs.single().status)
        assertEquals("已完成一步，仍需继续", store.reply.text)
        assertTrue(store.reply.error.orEmpty(), store.reply.error.orEmpty().contains("单轮最大步骤（1）"))
    }

    @Test fun `summary request failure still reports the step limit`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val gateway = ScriptedGateway { _, request ->
            if (request.tools.isNotEmpty()) callTool("loop") else emit(ModelEvent.Error("模型服务拒绝了本次请求 (HTTP 400)"))
        }
        val runtime = runtime(store, gateway, scope, FakeToolProvider("loop") { ToolResult("{}", "done") }, maxSteps = 1)
        runtime.send("c", "执行", emptyList()); runtime.awaitIdle()
        assertEquals(RunStatus.FAILED, store.memory.runs.single().status)
        assertTrue(store.reply.error.orEmpty(), store.reply.error.orEmpty().contains("单轮最大步骤（1）"))
    }

    @Test fun `identical failing calls are pointed out and then stopped`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val provider = FakeToolProvider("read") { ToolResult("""{"error":"不存在"}""", "失败", true) }
        val gateway = ScriptedGateway { _, request ->
            if (request.tools.isNotEmpty()) callTool("read", """{"path":"a"}""") else say("文件不存在，无法继续")
        }
        val runtime = runtime(store, gateway, scope, provider)
        runtime.send("c", "读取", emptyList()); runtime.awaitIdle()
        println("NO_PROGRESS executions=${provider.executed.size} requests=${gateway.requests.size}")
        assertTrue("executed=${provider.executed.size}", provider.executed.size in 4..10)
        // 必须先告知模型，再停止下发工具。
        val firstHint = gateway.requests.indexOfFirst { r -> r.messages.any { it.role == "user" && it.content.contains("连续失败") } }
        val firstWithoutTools = gateway.requests.indexOfFirst { it.tools.isEmpty() }
        assertTrue("hint=$firstHint final=$firstWithoutTools", firstHint in 1 until firstWithoutTools)
        assertEquals(RunStatus.SUCCEEDED, store.memory.runs.single().status)
        assertEquals("文件不存在，无法继续", store.reply.text)
    }

    /** device_wait_for 超时会标记为错误，但每次都带回新的观察；反复等待同一目标是正常用法。 */
    @Test fun `waiting repeatedly for the same target is not treated as a stuck loop`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val provider = FakeToolProvider("wait_for") { ToolResult("""{"observation_id":"${java.util.UUID.randomUUID()}","error":"超时"}""", "超时", true) }
        val gateway = ScriptedGateway { index, _ -> if (index < 12) callTool("wait_for", """{"text":"下载完成"}""") else say("完成") }
        val runtime = runtime(store, gateway, scope, provider)
        runtime.send("c", "等待下载", emptyList()); runtime.awaitIdle()
        assertEquals(12, provider.executed.size)
        assertFalse(gateway.requests.last().messages.any { it.content.contains("连续失败") })
    }

    @Test fun `successful polling and changed arguments are never interfered with`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val provider = FakeToolProvider("observe", "read") { call ->
            if (call.toolId == "observe") ToolResult("""{"screen":"加载中"}""", "done")
            else ToolResult("""{"error":"不存在"}""", "失败", true)
        }
        val gateway = ScriptedGateway { index, request ->
            when {
                index < 20 -> callTool("observe")
                index < 40 -> callTool("read", """{"path":"$index"}""")
                else -> say("完成${request.tools.size}")
            }
        }
        val runtime = runtime(store, gateway, scope, provider)
        runtime.send("c", "等待", emptyList()); runtime.awaitIdle()
        assertEquals(40, provider.executed.size)
        assertEquals("完成2", store.reply.text)
        assertFalse(gateway.requests.last().messages.any { it.content.contains("连续失败") })
    }
}
