package xyz.chouxuewei.mobile_agent.model

import xyz.chouxuewei.mobile_agent.core.localizedText
import java.io.IOException
import java.net.UnknownServiceException
import java.security.cert.CertificateException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import xyz.chouxuewei.mobile_agent.core.*

/** 与设备动作协议完全独立的文本 SSE 适配器。取消 Flow 会同时关闭 Call 和响应体。 */
private fun isSafeServerErrorCode(value: String): Boolean =
    value.length <= 64 && Regex("[A-Za-z0-9][A-Za-z0-9._:-]*").matches(value)

class OpenAiChatGateway(
    private val config: ModelConfig,
    private val client: OkHttpClient,
) : ChatModelGateway {
    constructor(config: ModelConfig) : this(config, sharedStreamingClient)

    override fun stream(request: ChatRequest): Flow<ModelEvent> = callbackFlow {
        val model = config.model?.takeIf { it.isNotBlank() }
        if (model == null) {
            send(
                ModelEvent.Error(
                    localizedText(
                        "请在模型设置中填写模型 ID",
                        "Enter a model ID in Model settings."
                    )
                )
            ); close(); return@callbackFlow
        }
        val payload = buildJsonObject {
            put("model", model);
            put("stream", true);
            // 智谱等严格后端不接受 max_tokens 与 max_completion_tokens 同时出现（1215），
            // 其官方参数名为 max_tokens，故只发这一个。
            put("max_tokens", request.maxOutputTokens)
            // OpenAI 兼容流式接口默认可能不返回用量；显式请求后，vLLM 会在 [DONE] 前追加 usage 尾包。
            putJsonObject("stream_options") { put("include_usage", true) }
            // 仅在确有工具时下发 tools。空数组会被智谱/阿里云等严格后端以 minItems=1 拒绝（400）。
            // 本地 LocalServer 若依赖“缺字段即启用 MCP”，需由后端改为显式开关，此处不再发空数组。
            if (request.tools.isNotEmpty()) putJsonArray("tools") {
                request.tools.forEach { tool ->
                    add(buildJsonObject {
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", tool.id)
                            put("description", tool.description)
                            put(
                                "parameters",
                                runCatching { Json.parseToJsonElement(tool.inputSchema) }
                                    .getOrElse { buildJsonObject { put("type", "object") } })
                        }
                    })
                }
            }
            // “off”在通用 OpenAI 兼容协议中对应 none；但 GLM-5.3 系列不支持关闭思考，
            // 发送 none 会触发 1214/400，只能省略参数并由默认 low/high/max 语义接管。
            val alwaysReasoningModel = model.contains("glm-5.3", ignoreCase = true)
            request.reasoningEffort
                ?.takeUnless { effort ->
                    effort.isBlank() || (effort.equals("none", true) || effort.equals("off", true)) && alwaysReasoningModel
                }
                ?.let { effort ->
                    config.reasoningEffortField.takeIf(String::isNotBlank)
                        ?.let { field -> put(field, effort) }
                }
            putJsonArray("messages") {
                request.messages.forEach { turn ->
                    add(buildJsonObject {
                        put("role", turn.role)
                        if (turn.role == "assistant" && turn.toolCalls.isNotEmpty()) {
                            if (turn.content.isEmpty()) put("content", JsonNull) else put(
                                "content",
                                turn.content
                            )
                            putJsonArray("tool_calls") {
                                turn.toolCalls.forEach { call ->
                                    add(buildJsonObject {
                                        put("id", call.id); put("type", "function")
                                        putJsonObject("function") {
                                            put("name", call.toolId); put(
                                            "arguments",
                                            call.argumentsJson
                                        )
                                        }
                                    })
                                }
                            }
                        } else {
                            if (turn.role == "user" && turn.images.isNotEmpty()) {
                                putJsonArray("content") {
                                    if (turn.content.isNotBlank()) add(buildJsonObject {
                                        put("type", "text")
                                        put("text", turn.content)
                                    })
                                    turn.images.forEach { image ->
                                        add(buildJsonObject {
                                            put("type", "image_url")
                                            putJsonObject("image_url") {
                                                put(
                                                    "url",
                                                    "data:${image.mimeType};base64,${
                                                        image.bytes.toByteString().base64()
                                                    }"
                                                )
                                                put("detail", "auto")
                                            }
                                        })
                                    }
                                }
                            } else {
                                put("content", turn.content)
                            }
                        }
                        turn.toolCallId?.let { put("tool_call_id", it) }
                        turn.name?.let { put("name", it) }
                    })
                }
            }
        }

        // 端点自带版本号（如智谱 /api/paas/v4）时保持原样，否则补 OpenAI 默认 /v1。
        val base = config.baseUrl.trimEnd('/').let { trimmed ->
            if (Regex("/v\\d+$").containsMatchIn(trimmed)) trimmed else "$trimmed/v1"
        }
        val payloadText = payload.toString()
        val requestStartedAt = System.currentTimeMillis()
        AgentLog.i("Model") {
            "request_start model=$model messages=${request.messages.size} tools=${request.tools.size} images=${request.messages.sumOf { it.images.size }} payload_bytes=${payloadText.toByteArray().size} max_output=${request.maxOutputTokens}"
        }
        val call = client.newCall(
            Request.Builder().url("$base/chat/completions")
                .header("Authorization", "Bearer ${config.apiKey}")
                .header("Accept", "text/event-stream")
                .post(payloadText.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        )
        call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    AgentLog.e("Model", e) {
                        "request_failed model=$model cancelled=${call.isCanceled()} duration_ms=${System.currentTimeMillis() - requestStartedAt}"
                    }
                    if (!call.isCanceled()) trySend(
                        ModelEvent.Error(
                            localizedText(
                                "无法连接模型服务，请检查网络和服务地址",
                                "Could not connect to the model service. Check your network and service URL."
                            ),
                            retryable = !e.isConfigurationFailure(),
                        )
                    )
                    close()
                }

                override fun onResponse(call: Call, response: Response) {
                    AgentLog.i("Model") { "response_headers model=$model code=${response.code}" }
                    // Flow 可能已被取消而协程体不再执行，关闭响应不能只依赖协程体内的 finally。
                    launch(Dispatchers.IO) {
                        try {
                            response.use {
                                if (!it.isSuccessful) {
                                    val hasImages =
                                        request.messages.any { turn -> turn.images.isNotEmpty() }
                                    val message = when {
                                        it.code == 401 || it.code == 403 ->
                                            localizedText(
                                                "API 密钥无效或没有访问权限，请检查模型设置",
                                                "The API key is invalid or lacks access. Check Model settings."
                                            )

                                        it.code == 404 ->
                                            localizedText(
                                                "没有找到该服务或模型，请检查服务地址和模型 ID",
                                                "The service or model was not found. Check the service URL and model ID."
                                            )

                                        it.code == 408 -> localizedText(
                                            "请求超时，请稍后重试",
                                            "The request timed out. Please try again later."
                                        )

                                        it.code == 413 -> localizedText(
                                            "本次发送的内容过大，请减少附件或缩短输入后重试",
                                            "This message is too large. Remove attachments or shorten the input and try again."
                                        )

                                        it.code == 429 ->
                                            localizedText(
                                                "请求过于频繁或账户额度不足，请稍后重试或检查账户额度",
                                                "Too many requests or insufficient account quota. Try again later or check your quota."
                                            )

                                        it.code in 500..599 -> localizedText(
                                            "模型服务暂时不可用，请稍后重试",
                                            "The model service is temporarily unavailable. Please try again later."
                                        )

                                        hasImages && it.code in 400..422 ->
                                            localizedText(
                                                "当前模型不支持图片理解，请更换支持图片的模型",
                                                "The current model does not support image understanding. Choose a vision-capable model."
                                            )

                                        else -> localizedText(
                                            "模型服务拒绝了本次请求，请检查模型设置后重试",
                                            "The model service rejected this request. Check Model settings and try again."
                                        )
                                    }
                                    // 只扫描错误体里的溢出标识字段做分类，正文内容不回显（可能含密钥或隐私）。
                                    // 但保留服务端业务错误码（error.code）随消息上抛并按级别记录，便于定位根因。
                                    val errorBody = it.peekBody(16_384).string()
                                    val serverCode = runCatching {
                                        Json.parseToJsonElement(errorBody)
                                            .jsonObject["error"]
                                            ?.jsonObject?.get("code")
                                            ?.jsonPrimitive?.contentOrNull
                                    }.getOrNull()
                                    AgentLog.e("Model") { "http_error code=${it.code} server=${serverCode ?: "n/a"}" }
                                    val overflow = runCatching {
                                        detectContextOverflow(it.code, errorBody)
                                    }.getOrDefault(it.code == 413)
                                    val safeServerCode = serverCode?.takeIf(::isSafeServerErrorCode)
                                    val serverTag = safeServerCode?.let { " · $it" }.orEmpty()
                                    send(ModelEvent.Error(
                                        "$message (HTTP ${it.code}$serverTag)",
                                        contextOverflow = overflow,
                                        retryAfterMillis = it.retryAfterMillis(),
                                    )); return@use
                                }
                                val source = it.body?.source() ?: throw IOException("empty body")
                                val data = StringBuilder()
                                var done = false
                                var finish: String? = null

                                data class PendingCall(
                                    var id: String = "",
                                    var name: String = "",
                                    val arguments: StringBuilder = StringBuilder()
                                )

                                val pendingCalls = linkedMapOf<Int, PendingCall>()
                                suspend fun dispatch() {
                                    val value = data.toString().trim(); data.clear()
                                    if (value.isEmpty()) return
                                    if (value == "[DONE]") {
                                        done = true; return
                                    }
                                    val json = Json.parseToJsonElement(value).jsonObject
                                    json["error"]?.takeUnless { error -> error is JsonNull }?.let { error ->
                                        throw StreamErrorException(detectContextOverflow(400, error.toString()))
                                    }
                                    (json["usage"] as? JsonObject)?.let { usage ->
                                        send(
                                            ModelEvent.Usage(
                                                usage["prompt_tokens"]?.jsonPrimitive?.intOrNull,
                                                usage["completion_tokens"]?.jsonPrimitive?.intOrNull
                                            )
                                        )
                                    }
                                    // 不少兼容服务把“没有”写成显式 null，一律按缺失处理。
                                    val choice =
                                        (json["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                                            ?: return
                                    val delta = choice["delta"] as? JsonObject
                                    (delta?.get("tool_calls") as? JsonArray)?.forEach { element ->
                                        val value = element.jsonObject
                                        // 部分服务在后续分片里把 id 固定写成空串，不能覆盖首个分片的真实 ID。
                                        val id = value.text("id")
                                        val function = value["function"] as? JsonObject
                                        val name = function?.text("name")
                                        // 缺少 index 时，既无 id 也无 name 的分片只能是上一个调用的续传。
                                        val index = value["index"]?.jsonPrimitive?.intOrNull
                                            ?: pendingCalls.keys.lastOrNull()?.takeIf { id == null && name == null }
                                            ?: pendingCalls.size
                                        val pending = pendingCalls.getOrPut(index) { PendingCall() }
                                        id?.let { pending.id = it }
                                        // tool_calls 的 name 与 arguments 都是 delta 片段，必须按到达顺序原样拼接。
                                        name?.let { pending.name += it }
                                        function?.get("arguments")?.jsonPrimitive?.contentOrNull?.let(
                                            pending.arguments::append
                                        )
                                    }
                                    listOf(
                                        "reasoning_content",
                                        "reasoning",
                                        "thinking"
                                    ).firstNotNullOfOrNull { key ->
                                        (delta?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf(
                                            String::isNotEmpty
                                        )
                                    }?.let { text -> send(ModelEvent.ReasoningDelta(text)) }
                                    (delta?.get("content") as? JsonPrimitive)?.contentOrNull
                                        ?.takeIf(String::isNotEmpty)
                                        ?.let { text -> send(ModelEvent.TextDelta(text)) }
                                    choice.text("finish_reason")?.let { reason -> finish = reason }
                                }
                                // Okio 在完整 UTF-8 行上解码，网络包切在中文字符中间也不会乱码。
                                while (!done) {
                                    val line = source.readUtf8Line() ?: break
                                    when {
                                        line.isEmpty() -> dispatch()
                                        line.startsWith("data:") -> {
                                            if (data.isNotEmpty()) data.append('\n'); data.append(
                                                line.removePrefix("data:").trimStart()
                                            )
                                        }
                                    }
                                    check(data.length <= 1_000_000) {
                                        localizedText(
                                            "模型事件过大",
                                            "The model event is too large."
                                        )
                                    }
                                }
                                if (data.isNotEmpty()) dispatch()
                                val interrupted = !done && finish == null
                                // 中断时参数可能只收到一半：不下发残缺调用，本次请求因此仍可安全重试。
                                if (!interrupted) pendingCalls.values.forEach { pending ->
                                    if (pending.name.isNotBlank()) {
                                        send(
                                            ModelEvent.ToolCall(
                                                RequestedToolCall(
                                                    // 服务未提供 ID 时本地生成，否则工具结果无法与调用对应；接口限制最长 40 字符。
                                                    pending.id.ifEmpty { "call_" + UUID.randomUUID().toString().replace("-", "") },
                                                    pending.name,
                                                    pending.arguments.toString().ifBlank { "{}" },
                                                )
                                            )
                                        )
                                    }
                                }
                                AgentLog.i("Model") {
                                    "response_complete model=$model finish=${finish ?: if (done) "stop" else "interrupted"} tool_calls=${pendingCalls.size} duration_ms=${System.currentTimeMillis() - requestStartedAt}"
                                }
                                if (interrupted) send(
                                    ModelEvent.Error(
                                        localizedText(
                                            "回复意外中断，已生成的内容已保留",
                                            "The response was interrupted. Generated content was preserved."
                                        )
                                    )
                                )
                                else if (finish != null && finish !in setOf(
                                        "stop",
                                        "length",
                                        "tool_calls"
                                    )
                                ) send(
                                    ModelEvent.Error(
                                        localizedText(
                                            "模型提前结束，已生成的内容已保留",
                                            "The model ended early. Generated content was preserved."
                                        )
                                    )
                                )
                                else send(ModelEvent.Completed(finish ?: "stop"))
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            AgentLog.e("Model", error) {
                                "response_failed model=$model duration_ms=${System.currentTimeMillis() - requestStartedAt}"
                            }
                            val overflow = error is StreamErrorException && error.contextOverflow
                            if (!call.isCanceled()) send(
                                ModelEvent.Error(
                                    localizedText(
                                        "回复意外中断，已生成的内容已保留",
                                        "The response was interrupted. Generated content was preserved."
                                    ),
                                    contextOverflow = overflow,
                                    // 超限请求原样重发必然再次失败，应交给运行时压缩后重试。
                                    retryable = if (overflow) false else null,
                                )
                            )
                        } finally { close() }
                    }.invokeOnCompletion { response.close() }
                }
        })
        awaitClose { call.cancel() }
    }
}

/**
 * 流式回复可能在模型长时间推理或组装大型工具参数时暂时没有网络数据。
 * 这里保留 OkHttp 默认的建连超时，但不限制读取间隔和请求总时长；用户停止任务仍会取消 Call。
 */
internal fun streamingChatHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .readTimeout(0, TimeUnit.SECONDS)
    .callTimeout(0, TimeUnit.SECONDS)
    // 没有读取超时就需要另一种方式发现已失效的 HTTP/2 连接，否则切换网络后会永远等待。
    .pingInterval(30, TimeUnit.SECONDS)
    // HTTP/1.1 没有 ping，静默断开的空闲连接会让下一次请求一直挂起；缩短保留时间，只覆盖连续的工具循环。
    .connectionPool(ConnectionPool(5, 30, TimeUnit.SECONDS))
    // 客户端由所有会话共享；默认每主机 5 个并发会让更多会话的长时间流式回复互相排队。
    .dispatcher(Dispatcher().apply { maxRequestsPerHost = maxRequests })
    .build()

/** 应用每次执行都会新建网关；共享客户端才能跨执行复用连接，省去重复握手并避免线程池堆积。 */
private val sharedStreamingClient by lazy(::streamingChatHttpClient)

/** 已返回 200 后在流内报告的错误；只保留分类结果，不携带服务端正文。 */
private class StreamErrorException(val contextOverflow: Boolean) : IOException("server error")

/** 缺失、显式 null 与空串在各家兼容服务中含义相同。 */
private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

/** 证书不受信任或明文流量被禁止属于配置问题，重试不会成功；其余连接失败按瞬时故障处理。 */
private fun IOException.isConfigurationFailure(): Boolean =
    this is UnknownServiceException || this is SSLPeerUnverifiedException ||
        generateSequence<Throwable>(this) { it.cause }.any { it is CertificateException }

/** Retry-After 允许秒数或 HTTP 日期两种写法。 */
private fun Response.retryAfterMillis(): Long? {
    val value = header("Retry-After")?.trim() ?: return null
    val millis = value.toLongOrNull()?.let(TimeUnit.SECONDS::toMillis)
        ?: headers.getDate("Retry-After")?.let { it.time - System.currentTimeMillis() }
    return millis?.coerceAtLeast(0)
}
