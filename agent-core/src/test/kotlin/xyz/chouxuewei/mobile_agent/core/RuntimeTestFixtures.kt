package xyz.chouxuewei.mobile_agent.core

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** 记录流式落盘次数与工具状态，供运行时测试断言持久化行为。 */
internal open class RecordingConversationStore(
    val memory: MemoryConversationStore = MemoryConversationStore(),
) : ConversationStore by memory {
    val replyWrites = CopyOnWriteArrayList<String>()
    val toolRecords = CopyOnWriteArrayList<ToolCallRecord>()

    override suspend fun updateReply(run: Run, text: String, assistantSteps: List<AssistantStep>) {
        replyWrites += text
        memory.updateReply(run, text, assistantSteps)
    }

    override suspend fun saveToolCall(call: ToolCallRecord) = updateToolCall(call)
    override suspend fun updateToolCall(call: ToolCallRecord) {
        val index = toolRecords.indexOfFirst { it.id == call.id }
        if (index >= 0) toolRecords[index] = call else toolRecords += call
    }
    override suspend fun toolCall(id: String) = toolRecords.firstOrNull { it.id == id }

    val reply: Message get() = memory.history.last { it.role == MessageRole.ASSISTANT }
}

internal class FakeToolProvider(
    override val definitions: List<ToolDefinition>,
    private val body: suspend (RequestedToolCall) -> ToolResult,
) : ToolProvider {
    constructor(vararg ids: String, body: suspend (RequestedToolCall) -> ToolResult) :
        this(ids.map { fakeTool(it) }, body)

    override val id = "fake"
    override val title = "fake"
    override val description = "fake"
    val executed = CopyOnWriteArrayList<RequestedToolCall>()
    override suspend fun execute(call: RequestedToolCall, context: ToolExecutionContext): ToolResult {
        executed += call
        return body(call)
    }
}

internal fun fakeTool(
    id: String,
    sideEffect: ToolSideEffect = ToolSideEffect.READ,
    requiresApproval: Boolean = false,
) = ToolDefinition(
    id = id, title = id, description = id, inputSchema = """{"type":"object"}""",
    sideEffect = sideEffect, providerId = "fake", requiresPermissionApproval = requiresApproval,
)

/** 按请求序号脚本化模型回复；记录每次请求便于断言发送给模型的内容。 */
internal class ScriptedGateway(
    private val script: suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.(index: Int, request: ChatRequest) -> Unit,
) : ChatModelGateway {
    val requests = CopyOnWriteArrayList<ChatRequest>()
    override fun stream(request: ChatRequest) = flow {
        // 运行时会就地修改工作上下文，必须拷贝才能看到请求发出时的内容。
        requests += request.copy(messages = request.messages.toList())
        script(requests.size - 1, request)
    }
}

internal suspend fun kotlinx.coroutines.flow.FlowCollector<ModelEvent>.say(text: String) {
    emit(ModelEvent.TextDelta(text)); emit(ModelEvent.Completed("stop"))
}

internal suspend fun kotlinx.coroutines.flow.FlowCollector<ModelEvent>.callTool(
    toolId: String,
    arguments: String = "{}",
    id: String = "call",
) {
    emit(ModelEvent.ToolCall(RequestedToolCall(id, toolId, arguments)))
    emit(ModelEvent.Completed("tool_calls"))
}

internal val fullAccess = object : ToolPermissionStore {
    override val accesses = flowOf(emptyMap<String, ToolAccess>())
    override suspend fun access(capabilityId: String) = ToolAccess(permission = ToolPermissionMode.FULL_ACCESS)
    override suspend fun setEnabled(capabilityId: String, enabled: Boolean) = Unit
    override suspend fun setPermission(capabilityId: String, mode: ToolPermissionMode) = Unit
}

internal fun runtimeTest(block: suspend CoroutineScope.(scope: CoroutineScope) -> Unit) = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try { block(scope) } finally { scope.cancel() }
}

internal suspend fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) =
    withTimeout(timeoutMs) { while (!condition()) delay(2) }

internal suspend fun ChatRuntime.awaitIdle() = waitUntil(10_000) { active.value.isEmpty() }

internal fun connectionTo(gateway: ChatModelGateway, policy: ContextPolicy = ContextPolicy(32_000, 1_024)) =
    ChatConnection(gateway, policy, "test")

/** 工具结果必须始终是合法 JSON 对象；解析失败即测试失败。 */
internal fun String.asJsonObject(): JsonObject = Json.parseToJsonElement(this).jsonObject
