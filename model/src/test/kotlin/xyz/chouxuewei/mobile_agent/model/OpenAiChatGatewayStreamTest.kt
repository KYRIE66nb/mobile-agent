package xyz.chouxuewei.mobile_agent.model

import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.ChatRequest
import xyz.chouxuewei.mobile_agent.core.ChatTurn
import xyz.chouxuewei.mobile_agent.core.ModelConfig
import xyz.chouxuewei.mobile_agent.core.ModelEvent
import xyz.chouxuewei.mobile_agent.core.RequestedToolCall
import xyz.chouxuewei.mobile_agent.core.RetryingGateway

/** 各家“OpenAI 兼容”服务的流式差异，以及中断、限流和断网后的可恢复性。 */
class OpenAiChatGatewayStreamTest {
    private val server = MockWebServer()
    private val request = ChatRequest(listOf(ChatTurn("user", "hello")), 128)

    @After fun tearDown() = server.shutdown()

    private fun config() = ModelConfig(server.url("/v1").toString(), "test", "test-secret")
    private fun gateway() = OpenAiChatGateway(config(), OkHttpClient())
    private fun sse(vararg events: String) = MockResponse().setBody(events.joinToString("") { "data: $it\n\n" })
    private fun toolDelta(vararg calls: String) = """{"choices":[{"delta":{"tool_calls":[${calls.joinToString(",")}]}}]}"""
    private fun finish(reason: String) = """{"choices":[{"delta":{},"finish_reason":"$reason"}]}"""
    private fun collect(response: MockResponse): List<ModelEvent> = runBlocking {
        server.enqueue(response); gateway().stream(request).toList()
    }
    private fun List<ModelEvent>.calls(): List<RequestedToolCall> = filterIsInstance<ModelEvent.ToolCall>().map { it.call }

    /** 阿里云 DashScope 的后续分片固定携带 "id": ""，不能覆盖首个分片里的真实 ID。 */
    @Test fun blankIdInLaterDeltasDoesNotDropTheCall() {
        val events = collect(sse(
            toolDelta("""{"index":0,"id":"call_1","function":{"name":"read","arguments":""}}"""),
            toolDelta("""{"index":0,"id":"","function":{"name":"","arguments":"{\"path\":"}}"""),
            toolDelta("""{"index":0,"id":"","function":{"arguments":"\"a\"}"}}"""),
            finish("tool_calls"), "[DONE]",
        ))
        assertEquals(listOf(RequestedToolCall("call_1", "read", """{"path":"a"}""")), events.calls())
        assertEquals("tool_calls", (events.last() as ModelEvent.Completed).reason)
    }

    @Test fun missingIdsAreGeneratedInsteadOfDroppingTheCall() {
        val calls = collect(sse(
            toolDelta("""{"index":0,"function":{"name":"read","arguments":"{}"}}""", """{"index":1,"id":null,"function":{"name":"list","arguments":"{}"}}"""),
            finish("tool_calls"), "[DONE]",
        )).calls()
        assertEquals(listOf("read", "list"), calls.map { it.toolId })
        assertEquals(2, calls.map { it.id }.toSet().size)
        // OpenAI 限制 tool_call_id 不超过 40 个字符。
        assertTrue(calls.toString(), calls.all { it.id.isNotBlank() && it.id.length <= 40 })
    }

    @Test fun deltasWithoutIndexContinueThePreviousCall() {
        val calls = collect(sse(
            toolDelta("""{"id":"a","function":{"name":"read","arguments":"{\"path\":"}}"""),
            toolDelta("""{"function":{"arguments":"\"x\"}"}}"""),
            toolDelta("""{"id":"b","function":{"name":"list","arguments":"{}"}}"""),
            finish("tool_calls"), "[DONE]",
        )).calls()
        assertEquals(listOf(RequestedToolCall("a", "read", """{"path":"x"}"""), RequestedToolCall("b", "list", "{}")), calls)
    }

    @Test fun explicitNullFieldsAreTreatedAsAbsent() {
        val events = collect(sse(
            """{"error":null,"usage":null,"choices":[{"delta":{"content":"正文","tool_calls":null},"finish_reason":null}]}""",
            """{"error":null,"choices":[{"delta":null,"finish_reason":"stop"}]}""",
            """{"choices":null,"usage":{"prompt_tokens":3,"completion_tokens":1}}""", "[DONE]",
        ))
        assertEquals(listOf(ModelEvent.TextDelta("正文"), ModelEvent.Usage(3, 1), ModelEvent.Completed("stop")), events)
    }

    @Test fun blankFinishReasonIsNotAnEarlyEnd() {
        val events = collect(sse("""{"choices":[{"delta":{"content":"正文"},"finish_reason":""}]}""", "[DONE]"))
        assertEquals(listOf(ModelEvent.TextDelta("正文"), ModelEvent.Completed("stop")), events)
    }

    @Test fun multiLineDataAndMissingDoneMarkerAreAccepted() {
        val body = "data: {\"choices\":\ndata: [{\"delta\":{\"content\":\"多行\"},\"finish_reason\":\"stop\"}]}\n\n"
        assertEquals(listOf(ModelEvent.TextDelta("多行"), ModelEvent.Completed("stop")), collect(MockResponse().setBody(body)))
    }

    /** 参数只收到一半时连接断开：残缺调用不得下发，且本次请求仍可安全重试。 */
    @Test fun disconnectDuringToolArgumentsIsRetriedWithoutEmittingAPartialCall() = runBlocking {
        server.enqueue(sse(toolDelta("""{"index":0,"id":"c","function":{"name":"write","arguments":"{\"text\":\"写到"}}""")))
        server.enqueue(sse(toolDelta("""{"index":0,"id":"c","function":{"name":"write","arguments":"{}"}}"""), finish("tool_calls"), "[DONE]"))
        val events = RetryingGateway(gateway(), sleeper = {}).stream(request).toList()
        assertEquals(2, server.requestCount)
        assertEquals(listOf(RequestedToolCall("c", "write", "{}")), events.calls())
        assertTrue(events.last() is ModelEvent.Completed)
    }

    @Test fun rateLimitWaitsForRetryAfterHeader() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7"))
        server.enqueue(sse("""{"choices":[{"delta":{"content":"恢复"},"finish_reason":"stop"}]}""", "[DONE]"))
        val waits = mutableListOf<Long>()
        val events = RetryingGateway(gateway(), sleeper = { waits += it }).stream(request).toList()
        assertEquals(listOf(7_000L), waits)
        assertTrue(events.last() is ModelEvent.Completed)
    }

    @Test fun connectionFailureIsRetriedBecauseNothingWasSent() = runBlocking {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        var waits = 0
        val offline = OpenAiChatGateway(ModelConfig("http://127.0.0.1:$port/v1", "test", "k"), OkHttpClient())
        val events = RetryingGateway(offline, maxAttempts = 3, sleeper = { waits++ }).stream(request).toList()
        assertEquals(2, waits)
        assertTrue(events.single() is ModelEvent.Error)
    }

    /** 已返回 200 才在流内报错：超限仍要走压缩重试，而不是原样重发。 */
    @Test fun overflowReportedInsideTheStreamIsRecognized() {
        val error = collect(sse("""{"error":{"code":"context_length_exceeded","message":"maximum context length is 8192 tokens"}}""")).single() as ModelEvent.Error
        assertTrue(error.contextOverflow)
        assertEquals(false, error.retryable)
        assertFalse(error.message, error.message.contains("8192"))
    }

    @Test fun gatewaysCreatedPerRunReuseTheSameConnection() = runBlocking {
        repeat(2) { server.enqueue(sse(finish("stop"), "[DONE]")) }
        repeat(2) { OpenAiChatGateway(config()).stream(request).toList() }
        // 应用每次执行都会新建网关；复用连接才能省去每次的 TLS 握手。
        assertEquals(listOf(0, 1), List(2) { server.takeRequest().sequenceNumber })
    }

    @Test fun toolArgumentsAreForwardedVerbatim() {
        val calls = collect(sse(toolDelta("""{"index":0,"id":"c","function":{"name":"ping","arguments":""}}"""), finish("tool_calls"), "[DONE]")).calls()
        assertTrue(Json.parseToJsonElement(calls.single().argumentsJson) is JsonObject)
    }
}
