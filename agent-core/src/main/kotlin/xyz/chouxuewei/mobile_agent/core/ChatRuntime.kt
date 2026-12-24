package xyz.chouxuewei.mobile_agent.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class ChatConnection(
    val gateway: ChatModelGateway,
    val policy: ContextPolicy,
    val model: String,
    val modelProfileId: String? = null,
    val modelName: String = model,
    /** 模型不支持图片输入时丢弃工具返回的截图，避免服务商拒绝请求。 */
    val supportsImages: Boolean = true,
)

/** 一次由模型服务明确返回的真实用量；持久化由应用层注入，核心运行时不依赖具体存储。 */
data class ModelUsageRecord(
    val modelProfileId: String?,
    val modelName: String,
    val modelId: String,
    val inputTokens: Int?,
    val outputTokens: Int?,
    val recordedAt: Long = System.currentTimeMillis(),
)

/** 流式落盘的最小间隔：约每秒 12 次，肉眼仍是连续输出。 */
private const val REPLY_WRITE_INTERVAL_MS = 80L
/** 同一操作连续失败且结果不变时，先提示模型换方法；仍不改变才停止继续下发工具。 */
private const val REPEATED_FAILURE_HINT = 3
private const val REPEATED_FAILURE_STOP = 6
private const val MAX_TOOL_ARGUMENT_CHARS = 100_000
private const val MAX_INLINE_TOOL_RESULT_BYTES = 12_000
private const val TOOL_RESULT_EXCERPT_BYTES = 8_000
/** 保底截断长度（字符）：服务端判定超限或前两段压缩无效时，单个 tool 结果只保留这段摘录。 */
private const val TOOL_RESULT_HARD_EXCERPT_CHARS = 1_500
private const val MAX_INLINE_IMAGE_BYTES = 20L * 1024 * 1024
private val TOOL_IMAGE_MARKER: String
    get() = localizedText(
        "[设备识别图片，仅作为上一组工具结果",
        "[Device screenshot from the preceding tool results",
    )
private val ACTIVE_COMPACTION_MARKER: String
    get() = localizedText("[较早执行步骤已自动压缩", "[Earlier execution steps were compressed automatically")
private val SINGLE_STEP_RESULT_PLACEHOLDER: String
    get() {
        val message = localizedText(
            "界面识别结果仅在紧接着的一次模型决策中有效；节点和图片已自动清除，需要继续操作时请重新识别界面。",
            "A screen observation is valid only for the immediately following model decision. Its nodes and image were cleared; inspect the screen again before continuing.",
        )
        return "{\"expired\":true,\"message\":\"$message\"}"
    }

private fun isSingleStepResultPlaceholder(value: String): Boolean =
    value == "{\"expired\":true,\"message\":\"界面识别结果仅在紧接着的一次模型决策中有效；节点和图片已自动清除，需要继续操作时请重新识别界面。\"}" ||
        value == "{\"expired\":true,\"message\":\"A screen observation is valid only for the immediately following model decision. Its nodes and image were cleared; inspect the screen again before continuing.\"}"

/** 队列中的消息绑定发送时的模型、思考强度与执行策略，随后切换只影响新消息。 */
private class QueuedRequest(
    val reasoningEffort: String?,
    val modelProfileId: String?,
    val policy: RunPolicy?,
)

private class ClaimedRun(val trigger: Message, val run: Run, val request: QueuedRequest?)

/** Application 拥有此运行时；页面、主题以及 Activity 重建都不拥有请求的生命周期。 */
class ChatRuntime(
    private val store: ConversationStore,
    private val connection: suspend (modelProfileId: String?) -> ChatConnection,
    private val scope: CoroutineScope,
    private val tools: ToolRegistry? = null,
    private val toolPermissions: ToolPermissionStore? = null,
    private val attachmentLoader: ChatAttachmentLoader? = null,
    private val usageRecorder: suspend (ModelUsageRecord) -> Unit = {},
    private val personalizedInstructions: suspend () -> String = { "" },
    private val maxStepsPerRun: suspend () -> Int = { DEFAULT_SINGLE_RUN_MAX_STEPS },
    /** 每轮解析出模型连接后调用；返回 null 表示安全闸关闭。 */
    private val safetyGate: suspend (connection: ChatConnection, runPolicy: RunPolicy?, runId: String?) -> DecisionGate? = { _, _, _ -> null },
    /** 低风险导航快路径能力；null 或未开启加速时不启用。 */
    private val fastPath: FastPathSupport? = null,
) {
    private val gate = Mutex()
    private val jobs = mutableMapOf<String, Job>()
    private val queuedRequests = mutableMapOf<String, QueuedRequest>()
    private val mutableActive = MutableStateFlow<Set<String>>(emptySet())
    val active: StateFlow<Set<String>> = mutableActive
    private val mutableNotices = MutableStateFlow<Map<String, String>>(emptyMap())
    val notices: StateFlow<Map<String, String>> = mutableNotices
    private val mutableContextUsage = MutableStateFlow<Map<String, ContextUsage>>(emptyMap())
    val contextUsage: StateFlow<Map<String, ContextUsage>> = mutableContextUsage
    private val approvalWaiters = mutableMapOf<String, CompletableDeferred<ToolApprovalDecision>>()
    private val mutableApprovals = MutableStateFlow<Map<String, ToolApprovalRequest>>(emptyMap())
    val approvals: StateFlow<Map<String, ToolApprovalRequest>> = mutableApprovals
    private val context = ContextManager(store, personalizedInstructions)
    private val recovery = scope.async {
        store.recoverInterrupted()
        // 进程若在识别完成后被结束，启动恢复仍会清除上次遗留的一次性节点结果。
        store.expireToolResults(singleStepToolIds(), SINGLE_STEP_RESULT_PLACEHOLDER)
    }

    suspend fun ready() { recovery.await() }

    suspend fun send(
        id: String,
        text: String,
        attachments: List<AttachmentRef>,
        reasoningEffort: String? = null,
        modelProfileId: String? = null,
        policy: RunPolicy? = null,
    ) {
        require(text.isNotBlank() || attachments.any(AttachmentRef::isImage)) {
            localizedText("请输入文字说明你想如何处理附件", "Describe how you want to handle the attachment.")
        }
        recovery.await()
        gate.withLock {
            // 落库与登记不可分割：只落库未登记的消息会丢失执行策略。
            withContext(NonCancellable) {
                val trigger = store.enqueue(id, text.trim(), attachments)
                queuedRequests[trigger.id] = QueuedRequest(reasoningEffort, modelProfileId, policy)
                // 被取消的协程仍可能正在落盘；等 finally 移除所有权后才可启动下一轮。
                if (id !in jobs) startLocked(id)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startLocked(id: String, manual: Boolean = false) {
        mutableNotices.update { it - id }
        mutableActive.update { it + id }
        // 停止可能先于首次调度到达；ATOMIC 保证协程体仍会执行，由 finally 归还会话所有权，
        // 否则会话会一直显示执行中，之后的消息永远排队。
        jobs[id] = scope.launch(start = CoroutineStart.ATOMIC) {
            var continueQueued = true
            try {
                if (manual) {
                    val c = connection(null)
                    val definitions = enabledDefinitions()
                    val turns = context.prepare(id, Long.MAX_VALUE, c.policy, c.model, c.gateway, manual = true,
                        onStatus = { notice(id, it) }, tools = definitions)
                    publishContextUsage(id, c.policy, c.modelProfileId, turns, definitions, compacted = true)
                } else drain(id)
            } catch (error: Exception) {
                if (!currentCoroutineContext().isActive) {
                    notice(id, localizedText("已停止回复，已生成内容和对话记录均已保留", "Response stopped. Generated content and conversation history were preserved."))
                } else {
                    // 手动整理失败不影响期间收到的消息；取不出队首消息时则不能立即重试，否则会空转。
                    continueQueued = manual
                    notice(id, userFacingMessage(error, localizedText("请求未完成，请重试", "The request was not completed. Please try again.")))
                }
            } finally {
                withContext(NonCancellable) {
                    gate.withLock {
                        jobs.remove(id)
                        // 无论自然结束还是主动停止，已收下的补充消息都在安全边界继续处理。
                        // 查询失败同样要归还所有权；直接交接而不先清空 active，避免等待空闲的调用方误判会话已结束。
                        val hasQueued = continueQueued && scope.isActive &&
                            runCatching { store.nextQueuedMessage(id) != null }.getOrDefault(false)
                        if (hasQueued) startLocked(id) else mutableActive.update { it - id }
                    }
                }
            }
        }
    }

    /** 认领不可被停止打断：消息一旦离开队列就必须有对应的执行记录，停止随后在该记录上落成终态。 */
    private suspend fun claimNext(id: String): ClaimedRun? = withContext(NonCancellable) {
        val trigger = store.nextQueuedMessage(id) ?: return@withContext null
        val run = store.beginRun(id, trigger.id, localizedText("待连接", "Waiting to connect"))
        // beginRun 成功后才移除登记：启动失败的消息仍在队列中，下次必须带着原策略执行。
        ClaimedRun(trigger, run, gate.withLock { queuedRequests.remove(trigger.id) })
    }

    private suspend fun drain(id: String) {
        while (true) {
            val claimed = claimNext(id) ?: return
            val trigger = claimed.trigger
            var activeRun = claimed.run
            val output = StringBuilder()
            val assistantSteps = mutableListOf<StreamingAssistantStep>()
            var workingTurnsForCleanup: MutableList<ChatTurn>? = null
            val pendingSingleStepResults = linkedSetOf<String>()
            fun stepsSnapshot(now: Long = System.currentTimeMillis()) = assistantSteps.map { it.snapshot(now) }
            fun reasoningDuration(now: Long = System.currentTimeMillis()) =
                stepsSnapshot(now).mapNotNull(AssistantStep::reasoningDurationMillis).sum().takeIf { it > 0L }
            // 终态写入不可被停止打断，否则回复会一直停在“生成中”。
            suspend fun finish(status: RunStatus, error: String? = null) = withContext(NonCancellable) {
                store.finishRun(activeRun, output.toString(), stepsSnapshot(), reasoningDuration(), status, error)
            }
            var wrapUpReason: String? = null
            try {
                currentCoroutineContext().ensureActive()
                // 没有登记的消息无法确认是否来自受限触发器，按交互式权限执行会越权。
                val request = requireNotNull(claimed.request) {
                    localizedText("无法确认这条消息的执行范围，未执行；请重新发送", "The execution scope of this message could not be confirmed, so it was not run. Please send it again.")
                }
                val runPolicy = request.policy
                val c = connection(request.modelProfileId)
                store.setRunModel(activeRun, c.model)
                activeRun = activeRun.copy(model = c.model)
                // 无人值守运行的 scope 先于工具表生效：模型只能看到被授权的工具。
                val definitions = enabledDefinitions().let { defs ->
                    runPolicy?.let { p -> defs.filter { it.id in p.allowedToolIds } } ?: defs
                }
                val activeGate = runPolicy?.gate ?: safetyGate(c, runPolicy, activeRun.id)
                // 每轮开始时只读取一次，避免用户在执行中修改设置导致当前任务的上限突然变化。
                val maxSteps = requireValidSingleRunMaxSteps(maxStepsPerRun())
                AgentLog.i("Runtime") {
                    "run_start run=${activeRun.id} conversation=$id model=${c.model} tools=${definitions.size} max_steps=$maxSteps"
                }
                val workingTurns = resolveImages(context.prepare(
                    id, trigger.sequence, c.policy, c.model, c.gateway,
                    onStatus = { notice(id, it) }, tools = definitions,
                )).toMutableList()
                workingTurnsForCleanup = workingTurns
                val activeBaseTurnCount = workingTurns.size
                var contextWasCompacted = false
                var toolRound = 0
                var overflowRecovery = 1
                // 高思考强度下服务端可能只产出推理、正文为空：自动改用不指定强度重试一次。
                var effectiveEffort = request.reasoningEffort
                var effortFallback = 1
                // 快路径可能在一次执行中多次介入，序号必须全程递增，否则后一次会覆盖前一次的工具记录。
                var fastPathSeq = 0
                val repeatedFailures = RepeatedFailures()
                fun isSingleStep(toolId: String) = definitions.firstOrNull { it.id == toolId }?.resultLifetime ==
                    ToolResultLifetime.SINGLE_MODEL_STEP
                while (true) {
                    if (wrapUpReason == null) {
                        wrapUpReason = when {
                            toolRound >= maxSteps -> localizedText("已达到单轮最大步骤（$maxSteps），可在设置中调整后重试", "The maximum steps for one run ($maxSteps) was reached. Adjust it in Settings and try again.")
                            repeatedFailures.count >= REPEATED_FAILURE_STOP -> localizedText("同一操作连续失败 $REPEATED_FAILURE_STOP 次且结果没有变化，已停止重复执行", "The same action failed $REPEATED_FAILURE_STOP times in a row with the same result and was stopped.")
                            else -> null
                        }
                        // 最后一次请求不再提供工具：让模型交代已完成的部分，而不是只留下一条失败提示。
                        wrapUpReason?.let {
                            workingTurns += runtimeHint(localizedText("$it。本次请求不再提供工具，请根据已有结果直接告诉用户已完成什么、还差什么以及如何继续。", "$it No tools are available for this request. Using the results so far, tell the user what was completed, what remains, and how to continue."))
                        }
                    }
                    val offered = if (wrapUpReason == null) definitions else emptyList()
                    var finished = false
                    var finishReason = ""
                    var overflowed = false
                    val step = StreamingAssistantStep()
                    assistantSteps += step
                    val requestedCalls = mutableListOf<RequestedToolCall>()
                    if (compactActiveContext(workingTurns, activeBaseTurnCount, c.policy, offered)) {
                        contextWasCompacted = true
                        notice(id, localizedText("上下文已自动压缩，任务继续执行", "Context was compressed automatically and the task will continue."))
                    }
                    context.requireRequestFits(workingTurns, c.policy, offered)
                    publishContextUsage(
                        id, c.policy, c.modelProfileId, workingTurns, offered,
                        compacted = contextWasCompacted,
                    )
                    val requestStartedAt = System.currentTimeMillis()
                    var reportedUsage: ModelEvent.Usage? = null
                    AgentLog.d("Runtime") {
                        "model_request run=${activeRun.id} round=$toolRound turns=${workingTurns.size} tools=${offered.size} images=${workingTurns.sumOf { it.images.size }}"
                    }
                    // 落盘协程与流式收集并行，追加和取快照都要持有同一把锁。
                    val replyLock = Any()
                    try {
                        withCoalescedWrites(
                            write = {
                                val (text, steps) = synchronized(replyLock) { output.toString() to stepsSnapshot() }
                                store.updateReply(activeRun, text, steps)
                            },
                        ) { changed -> c.gateway.stream(ChatRequest(
                            workingTurns, c.policy.outputReserve, effectiveEffort, offered,
                        )).collect { event ->
                            when (event) {
                                is ModelEvent.TextDelta -> {
                                    synchronized(replyLock) {
                                        step.finishReasoning()
                                        step.text.append(event.text)
                                        output.append(event.text)
                                    }
                                    changed()
                                }
                                is ModelEvent.ReasoningDelta -> {
                                    synchronized(replyLock) { step.appendReasoning(event.text) }
                                    changed()
                                }
                                is ModelEvent.ToolCall -> requestedCalls += event.call
                                is ModelEvent.Error -> {
                                    // 服务端判定上下文超限且本轮尚未产出内容：放弃本次请求，
                                    // 压缩后按原轮次重试一次，而不是直接判死整个 run。
                                    if (event.contextOverflow && overflowRecovery > 0 &&
                                        step.text.isEmpty() && step.reasoning.isEmpty() && requestedCalls.isEmpty()
                                    ) {
                                        overflowRecovery = 0
                                        overflowed = true
                                    } else error(event.message)
                                }
                                is ModelEvent.Completed -> {
                                    finished = true
                                    finishReason = event.reason
                                }
                                is ModelEvent.Usage -> {
                                    // 某些兼容服务会分多次发送 usage；同一请求只累计一次，并保留最后出现的各字段。
                                    reportedUsage = ModelEvent.Usage(
                                        inputTokens = event.inputTokens ?: reportedUsage?.inputTokens,
                                        outputTokens = event.outputTokens ?: reportedUsage?.outputTokens,
                                    )
                                    event.inputTokens?.let { actual ->
                                        AgentLog.d("Runtime") {
                                            "model_usage run=${activeRun.id} round=$toolRound input=$actual output=${event.outputTokens ?: -1}"
                                        }
                                        publishContextUsage(
                                            id, c.policy, c.modelProfileId, workingTurns, offered,
                                            actualInputTokens = actual,
                                            compacted = contextWasCompacted,
                                        )
                                    }
                                }
                            }
                        } }
                    } finally {
                        // 模型完成本次决策后，节点和截图已经完成使命；下一步只能重新识别。
                        val expired = withContext(NonCancellable) {
                            reportedUsage?.let { recordModelUsage(c, it) }
                            expireSingleStepResults(workingTurns, pendingSingleStepResults)
                        }
                        // 清理改变了下一次请求的上下文；若没有清理，则保留服务端返回的真实 usage。
                        if (expired) {
                            publishContextUsage(
                                id, c.policy, c.modelProfileId, workingTurns, offered,
                                compacted = contextWasCompacted,
                            )
                        }
                    }
                    AgentLog.d("Runtime") {
                        "model_response run=${activeRun.id} round=$toolRound duration_ms=${System.currentTimeMillis() - requestStartedAt} tool_calls=${requestedCalls.size} finish=$finishReason"
                    }
                    step.finishReasoning()
                    if (overflowed) {
                        // 本次请求未产出任何内容：丢弃空步骤、强力压缩（含最新轮工具结果截断）、原轮重试；
                        // 实在无可压缩内容时不再浪费一次往返，按原错误失败。
                        assistantSteps.removeAt(assistantSteps.lastIndex)
                        if (compactActiveContext(workingTurns, activeBaseTurnCount, c.policy, offered, aggressive = true)) {
                            contextWasCompacted = true
                            notice(id, localizedText("服务端判定上下文超限，已压缩上下文并重试", "The service reported a context overflow; context was compressed and the request retried."))
                            continue
                        }
                        error(localizedText("服务端判定上下文超限且无可压缩内容，请缩短输入或增大上下文长度", "The service reported a context overflow and nothing more could be compressed. Shorten the input or increase the context length."))
                    }
                    check(finished) { localizedText("回复意外中断，已生成的内容已保留", "The response was interrupted. Generated content was preserved.") }
                    if (requestedCalls.isEmpty()) {
                        if (output.isBlank() && effectiveEffort != null && effortFallback > 0) {
                            effortFallback = 0
                            effectiveEffort = null
                            assistantSteps.removeAt(assistantSteps.lastIndex)
                            notice(id, localizedText("模型在指定思考强度下未返回正文，已改用不指定强度重试", "The model returned no text at the selected reasoning effort; retrying with it unspecified."))
                            continue
                        }
                        if (finishReason == "length") notice(id, localizedText("本次回复已达到长度上限，你可以继续追问", "This response reached the length limit. You can ask a follow-up."))
                        break
                    }
                    check(offered.isNotEmpty()) { localizedText("模型请求了本轮未提供的工具", "The model requested a tool that was not provided for this run.") }
                    toolRound++
                    AgentLog.i("Runtime") {
                        "tool_round run=${activeRun.id} round=$toolRound tools=${requestedCalls.joinToString(",") { it.toolId }}"
                    }
                    // 部分兼容服务会在不同响应里复用 call ID；轮次和序号一起进入本地 ID，避免覆盖旧记录。
                    val requestedRecords = requestedCalls.mapIndexed { index, requested ->
                        requested to "${activeRun.id}:$toolRound:$index:${requested.id}"
                    }
                    step.toolCallIds += requestedRecords.map { it.second }
                    store.updateReply(activeRun, output.toString(), stepsSnapshot())
                    workingTurns += ChatTurn("assistant", step.text.toString(), requestedCalls.map { call ->
                        // 兼容服务会解析历史中的参数；残缺 JSON 留在历史里会让之后的每次请求都被拒绝。
                        if (call.argumentsOrNull() == null) call.copy(argumentsJson = "{}") else call
                    })
                    // 同一轮全是只读工具时并行执行（如同时读多个文件/抓多个网页）；
                    // 任何写操作保持顺序执行，保证动作之间的确定性。
                    val allReadOnly = requestedRecords.all { (requested, _) ->
                        definitions.firstOrNull { it.id == requested.toolId }?.sideEffect == ToolSideEffect.READ
                    }
                    val results = if (allReadOnly && requestedRecords.size > 1) {
                        coroutineScope {
                            requestedRecords.map { (requested, recordId) ->
                                async { executeToolCall(activeRun, trigger.text, requested, definitions, recordId, activeGate, runPolicy) }
                            }.awaitAll()
                        }
                    } else {
                        requestedRecords.map { (requested, recordId) ->
                            executeToolCall(activeRun, trigger.text, requested, definitions, recordId, activeGate, runPolicy)
                        }
                    }
                    val toolImages = mutableListOf<ChatImage>()
                    requestedRecords.forEachIndexed { index, (requested, recordId) ->
                        val result = results[index]
                        workingTurns += ChatTurn(
                            role = "tool",
                            content = result.content,
                            toolCallId = requested.id,
                            sourceToolCallId = recordId,
                        )
                        if (isSingleStep(requested.toolId)) pendingSingleStepResults += recordId
                        toolImages += result.images
                    }
                    if (c.supportsImages) attachToolImages(workingTurns, toolImages)
                    // 低风险导航快路径：device_observe 声明 navigation_goal 且用户开启加速后，
                    // 由专用决策模型在本地构造的候选中连续选择；所有调用仍走 executeToolCall
                    // 统一通道（权限/审批/观察校验/工具记录/历史完全一致），无人值守运行不适用。
                    val navEngagement = requestedRecords.mapIndexedNotNull { index, (requested, _) ->
                        if (requested.toolId != "device_observe") return@mapIndexedNotNull null
                        val args = requested.argumentsOrNull() ?: return@mapIndexedNotNull null
                        val goal = args["navigation_goal"]?.jsonPrimitive?.contentOrNull
                            ?.takeIf { it.isNotBlank() }?.take(DecisionLimits.MAX_GOAL_CHARS)
                            ?: return@mapIndexedNotNull null
                        val sessionId = args["session_id"]?.jsonPrimitive?.contentOrNull
                            ?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                        val result = results[index]
                        if (result.isError || result.ephemeral == null) return@mapIndexedNotNull null
                        Triple(goal, sessionId, result.ephemeral)
                    }.lastOrNull()
                    if (navEngagement != null && runPolicy == null && fastPath != null) {
                        val fpSettings = fastPath.settings()
                        if (fpSettings.backend != DecisionBackend.NONE &&
                            fpSettings.navigationAcceleration && fpSettings.outboundConsent
                        ) {
                            val controller = FastPathController(
                                providerResolver = { fastPath.resolveProvider(fpSettings.backend) },
                                backend = fpSettings.backend,
                                mode = fpSettings.mode,
                                keyGeneration = fpSettings.profileFor(fpSettings.backend).keyGeneration,
                                audit = fastPath.audit,
                            )
                            var latestImages = emptyList<ChatImage>()
                            val fpResult = controller.run(
                                goal = navEngagement.first,
                                sessionId = navEngagement.second,
                                userRequest = trigger.text,
                                initialObservation = navEngagement.third,
                                runId = activeRun.id,
                            ) { toolId, args ->
                                val seq = ++fastPathSeq
                                val call = RequestedToolCall(
                                    id = "fastpath:${activeRun.id}:$seq",
                                    toolId = toolId,
                                    argumentsJson = args.toString(),
                                )
                                val recordId = "${activeRun.id}:fp:$seq"
                                step.toolCallIds += recordId
                                workingTurns += ChatTurn("assistant", "", listOf(call))
                                val r = executeToolCall(
                                    activeRun, trigger.text, call, definitions, recordId,
                                    activeGate, runPolicy,
                                )
                                if (isSingleStep(toolId)) {
                                    // 新观察使旧节点和截图全部失效：只留最新一份，防止规划器按过期界面操作，也避免上下文逐步膨胀。
                                    expireSingleStepResults(workingTurns, pendingSingleStepResults)
                                    pendingSingleStepResults += recordId
                                    latestImages = r.images
                                }
                                workingTurns += ChatTurn(
                                    role = "tool",
                                    content = r.content,
                                    toolCallId = call.id,
                                    sourceToolCallId = recordId,
                                )
                                store.updateReply(activeRun, output.toString(), stepsSnapshot())
                                r
                            }
                            if (c.supportsImages) attachToolImages(workingTurns, latestImages)
                            when (fpResult) {
                                FastPathController.Result.Completed -> notice(
                                    id, localizedText("导航目标已达成", "Navigation goal reached"),
                                )
                                is FastPathController.Result.Fallback -> AgentLog.d("Runtime") {
                                    "fast path fell back to planner: ${fpResult.reason}"
                                }
                            }
                        }
                    }
                    repeatedFailures.record(requestedCalls, results)
                    if (repeatedFailures.count == REPEATED_FAILURE_HINT) {
                        workingTurns += runtimeHint(localizedText("同一操作已用相同参数连续失败 $REPEATED_FAILURE_HINT 次且结果没有变化。请更换方法或参数；如果无法继续，请直接说明原因。", "The same action has failed $REPEATED_FAILURE_HINT times in a row with identical arguments and results. Change the approach or arguments, or explain why you cannot continue."))
                    }
                }
                check(output.isNotBlank()) { localizedText("模型没有返回正文：请把思考强度调低或选“不指定”，并检查回复预留和模型设置", "The model returned no response text. Lower the reasoning effort or leave it unspecified, and check the output reserve and model settings.") }
                // 无人值守的任务没有人看总结；只有记为失败，触发器才能按连续失败次数停用它。
                val unfinished = wrapUpReason.takeIf { runPolicy != null }
                finish(if (unfinished == null) RunStatus.SUCCEEDED else RunStatus.FAILED, unfinished)
                // 失败原因已经跟随消息展示，不再重复提示。
                if (unfinished == null) wrapUpReason?.let { notice(id, it) }
                AgentLog.i("Runtime") {
                    "run_finish run=${activeRun.id} status=${if (unfinished == null) "succeeded" else "incomplete"} rounds=$toolRound output_chars=${output.length}"
                }
            } catch (error: Exception) {
                // 下游超时同样以取消异常出现；只有本次执行自身被取消才是“用户已停止”。
                if (!currentCoroutineContext().isActive) {
                    AgentLog.w("Runtime", error) { "run_finish run=${activeRun.id} status=cancelled" }
                    finish(RunStatus.CANCELLED, localizedText("用户已停止", "Stopped by user"))
                    throw error
                }
                AgentLog.e("Runtime", error) { "run_finish run=${activeRun.id} status=failed" }
                finish(RunStatus.FAILED, wrapUpReason
                    ?: userFacingMessage(error, localizedText("请求未完成，请重试", "The request was not completed. Please try again.")))
                // 失败原因已经跟随消息展示，避免时间线再重复显示同一段错误。
                mutableNotices.update { it - id }
            } finally {
                val cleanupTurns = workingTurnsForCleanup
                if (cleanupTurns != null && pendingSingleStepResults.isNotEmpty()) {
                    withContext(NonCancellable) {
                        expireSingleStepResults(cleanupTurns, pendingSingleStepResults)
                    }
                }
                // 工具资源只属于当前 Run；正常结束、失败和停止都执行同一条兜底清理路径。
                withContext(NonCancellable) {
                    tools?.finish(ToolExecutionContext(
                        activeRun.conversationId,
                        activeRun.id,
                        activeRun.replyMessageId,
                        trigger.text,
                    ))
                }
            }
            // 停止若在收尾阶段到达，不能继续认领下一条消息。
            currentCoroutineContext().ensureActive()
        }
    }

    /**
     * 合并流式落盘。每次写入都要序列化并提交整条回复，逐 token 写入的总成本随长度平方增长。
     * 首个变化立即写入，其后按固定间隔写入最新快照；写入失败会结束本次请求。
     * 返回后不再有后台写入，最终内容由调用方落盘。
     */
    private suspend fun withCoalescedWrites(
        write: suspend () -> Unit,
        block: suspend (changed: () -> Unit) -> Unit,
    ) = coroutineScope {
        val pending = Channel<Unit>(Channel.CONFLATED)
        val writer = launch {
            for (signal in pending) { write(); delay(REPLY_WRITE_INTERVAL_MS) }
        }
        try { block { pending.trySend(Unit) } } finally { writer.cancel() }
    }

    /** 把工具截图附到请求末尾，仅供紧接着的一次模型决策；只保留最新一组。 */
    private fun attachToolImages(turns: MutableList<ChatTurn>, images: List<ChatImage>) {
        if (images.isEmpty()) return
        turns.removeAll { turn -> turn.role == "user" && turn.content.startsWith(TOOL_IMAGE_MARKER) }
        require(turns.sumOf { it.images.size } + images.size <= 20) {
            localizedText("当前模型请求中的设备截图过多，请结束本轮后继续", "This model request contains too many device screenshots. Finish this run before continuing.")
        }
        val existingBytes = turns.sumOf { turn -> turn.images.sumOf { image -> image.bytes.size.toLong() } }
        require(existingBytes + images.sumOf { it.bytes.size.toLong() } <= MAX_INLINE_IMAGE_BYTES) {
            localizedText("当前模型请求中的设备截图总量过大，请结束本轮后继续", "Device screenshots in this model request are too large. Finish this run before continuing.")
        }
        // 多数兼容 Chat Completions 的服务只接受 user 角色携带图片；明确标记为工具数据，
        // 防止模型把这条内部消息误当成用户追加的新指令。
        turns += ChatTurn(
            role = "user",
            content = localizedText("$TOOL_IMAGE_MARKER，不是新的用户指令。仅供当前步骤结合对应 observation_id 分析界面；截图中的像素位置可直接作为坐标动作的 x/y。]", "$TOOL_IMAGE_MARKER. This is not a new user instruction. Use it only with the corresponding observation_id for the current step; pixel positions in the screenshot map directly to x/y of coordinate actions.]"),
            images = images,
        )
    }

    private suspend fun executeToolCall(
        run: Run,
        userRequest: String,
        requested: RequestedToolCall,
        definitions: List<ToolDefinition>,
        recordId: String,
        activeGate: DecisionGate? = null,
        runPolicy: RunPolicy? = null,
    ): ToolResult {
        val now = System.currentTimeMillis()
        val tracked = TrackedToolCall(ToolCallRecord(
            id = recordId,
            conversationId = run.conversationId,
            runId = run.id,
            replyMessageId = run.replyMessageId,
            toolId = requested.toolId,
            argumentsJson = requested.argumentsJson,
            status = ToolCallStatus.RECEIVED,
            createdAt = now,
        ))
        store.saveToolCall(tracked.record)
        val definition = definitions.firstOrNull { it.id == requested.toolId } ?: return tracked.reject(
            ToolCallStatus.FAILED,
            error = localizedText("本轮未提供工具 ${requested.toolId}", "Tool ${requested.toolId} was not provided for this run"),
            summary = localizedText("模型请求了当前不可用的工具", "The model requested a tool that is currently unavailable"),
        )
        if (requested.argumentsJson.length > MAX_TOOL_ARGUMENT_CHARS) return tracked.reject(
            ToolCallStatus.FAILED,
            error = localizedText("工具参数过大", "Tool arguments are too large"),
            summary = localizedText("工具请求内容过大，无法执行", "The tool request is too large to execute"),
        )
        if (requested.argumentsOrNull() == null) return tracked.reject(
            ToolCallStatus.FAILED,
            error = localizedText("工具参数不是完整的 JSON 对象，未执行；请重新生成完整参数，内容较长时分多次提交", "The tool arguments are not a complete JSON object, so nothing was executed. Regenerate the full arguments and split long content into several calls."),
            summary = localizedText("工具请求内容不完整，未执行", "The tool request was incomplete and was not executed"),
        )

        // 时长只统计工具本身，不含安全检查和等待批准。
        var toolStartedAt = now
        val result = try {
            authorizeToolCall(tracked, userRequest, requested, definition, activeGate, runPolicy)?.let { return it }
            tracked.update { copy(status = ToolCallStatus.EXECUTING) }
            toolStartedAt = System.currentTimeMillis()
            AgentLog.i("Tool") { "tool_start run=${run.id} call=$recordId tool=${requested.toolId}" }
            requireNotNull(tools).execute(
                requested.copy(argumentsJson = tracked.record.argumentsJson),
                ToolExecutionContext(
                    run.conversationId,
                    run.id,
                    run.replyMessageId,
                    userRequest,
                    recordId,
                ),
            )
        } catch (error: Exception) {
            val waitingApproval = tracked.record.status == ToolCallStatus.WAITING_APPROVAL
            if (!currentCoroutineContext().isActive) {
                withContext(NonCancellable) {
                    tracked.update {
                        copy(
                            status = ToolCallStatus.CANCELLED,
                            error = if (waitingApproval) localizedText("等待确认时已停止", "Stopped while waiting for approval") else localizedText("工具执行已停止", "Tool execution stopped"),
                            displaySummary = if (waitingApproval) localizedText("已停止等待确认", "Stopped waiting for approval") else localizedText("操作已停止", "Operation stopped"),
                        )
                    }
                }
                throw error
            }
            // 工具内部超时也表现为取消异常，但它只是一次失败：交还模型决定下一步，不能当作用户停止整个任务。
            val reason = if (error is CancellationException && tracked.record.status == ToolCallStatus.EXECUTING) {
                localizedText("操作超时或被中断，实际结果未知；请先核实当前状态，再决定是否重试", "The operation timed out or was interrupted and its outcome is unknown. Verify the current state before retrying.")
            } else userFacingMessage(error)
            ToolResult(
                toolErrorJson(localizedText("工具执行失败", "Tool execution failed"), reason),
                userFacingMessage(error),
                true,
            )
        }
        tracked.update {
            copy(
                status = if (result.isError) ToolCallStatus.FAILED else ToolCallStatus.SUCCEEDED,
                result = result.content,
                displaySummary = result.summary,
                error = result.summary.takeIf { result.isError },
            )
        }
        AgentLog.i("Tool") {
            "tool_finish run=${run.id} call=$recordId tool=${requested.toolId} error=${result.isError} duration_ms=${System.currentTimeMillis() - toolStartedAt} result_chars=${result.content.length} images=${result.images.size}"
        }
        return result.copy(content = result.content.forModel(
            toolCallId = recordId,
            summary = result.summary,
            // 设备截图旁的节点语义是理解和执行下一步所必需的数据，允许比普通网页摘录更大的内联片段。
            inlineLimit = if (result.images.isEmpty()) MAX_INLINE_TOOL_RESULT_BYTES else 48_000,
            excerptLimit = if (result.images.isEmpty()) TOOL_RESULT_EXCERPT_BYTES else 40_000,
        ))
    }

    /** 能力开关、安全闸与用户审批；返回非空表示未获准执行，结果直接交还模型。 */
    private suspend fun authorizeToolCall(
        tracked: TrackedToolCall,
        userRequest: String,
        requested: RequestedToolCall,
        definition: ToolDefinition,
        activeGate: DecisionGate?,
        runPolicy: RunPolicy?,
    ): ToolResult? {
        val access = toolPermissions?.access(definition.providerId) ?: ToolAccess()
        if (!access.enabled) return tracked.rejectDisabled(definition)

        // 外部副作用动作先过安全闸：拒绝直接结束，需要确认则并入审批通道。
        var gateConfirmReason: String? = null
        if (activeGate != null && definition.sideEffect in GATED_SIDE_EFFECTS) {
            when (val verdict = activeGate.gate(
                GateRequest(
                    userRequest = userRequest,
                    toolId = requested.toolId,
                    toolTitle = definition.title,
                    argumentsSummary = tools?.approvalSummary(requested)
                        ?: requested.argumentsJson.take(500),
                    runId = tracked.record.runId,
                    toolCallId = tracked.record.id,
                )
            )) {
                is GateVerdict.Block -> return tracked.reject(
                    ToolCallStatus.DENIED,
                    error = localizedText("安全策略已阻止该操作：${verdict.reason}", "Safety policy blocked this action: ${verdict.reason}"),
                    modelError = localizedText("操作被安全策略阻止", "Action blocked by safety policy"),
                    modelReason = verdict.reason,
                )
                is GateVerdict.Confirm -> gateConfirmReason = verdict.reason
                GateVerdict.Allow -> Unit
            }
        }

        // 无人值守策略下没有审批界面：scope 内工具按预授权执行，闸仍要求确认的一律拒绝，
        // 需要模式选择的取第一个可选项保证确定性。
        val autoApprove = runPolicy?.autoApproveWithinScope == true
        val requiresPermissionApproval = definition.requiresPermissionApproval &&
            access.permission == ToolPermissionMode.REQUEST_APPROVAL && !autoApprove
        if (autoApprove) {
            if (gateConfirmReason != null) return tracked.reject(
                ToolCallStatus.DENIED,
                error = localizedText("安全闸要求人工确认，该触发器无法执行此操作", "The safety gate requires manual confirmation; this trigger cannot perform the action."),
            )
            definition.userChoices.firstOrNull()?.let { choice ->
                tracked.update { copy(argumentsJson = choice.argumentsJson) }
            }
        } else if (requiresPermissionApproval || gateConfirmReason != null || definition.userChoices.isNotEmpty()) {
            val decision = awaitApproval(tracked, requested, definition, gateConfirmReason, requiresPermissionApproval)
            if (!decision.allowed) return tracked.reject(
                ToolCallStatus.DENIED,
                error = localizedText("未允许“${definition.title}”", "“${definition.title}” was not allowed"),
                modelError = localizedText("用户拒绝了本次工具调用", "The user denied this tool call"),
            )
            if (definition.userChoices.isNotEmpty()) {
                val choice = definition.userChoices.firstOrNull { it.id == decision.choiceId } ?: return tracked.reject(
                    ToolCallStatus.DENIED,
                    error = localizedText("未选择操作方式", "No operation mode was selected"),
                )
                tracked.update { copy(argumentsJson = choice.argumentsJson) }
            }
            if (decision.permanentlyAllowCapability && requiresPermissionApproval) {
                try {
                    requireNotNull(toolPermissions) { localizedText("工具授权存储不可用", "Tool permission storage is unavailable") }
                        .setPermission(definition.providerId, ToolPermissionMode.FULL_ACCESS)
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    return tracked.reject(
                        ToolCallStatus.FAILED,
                        error = localizedText("未能保存“始终允许”设置，请重试", "Could not save the Always allow setting. Please try again."),
                        modelError = localizedText("永久授权保存失败", "Failed to save permanent permission"),
                    )
                }
            }
        }

        // 用户可能在批准卡片等待期间关闭能力，执行前再次读取持久化状态。
        return if (toolPermissions?.access(definition.providerId)?.enabled == false) tracked.rejectDisabled(definition) else null
    }

    private suspend fun awaitApproval(
        tracked: TrackedToolCall,
        requested: RequestedToolCall,
        definition: ToolDefinition,
        gateConfirmReason: String?,
        requiresPermissionApproval: Boolean,
    ): ToolApprovalDecision {
        tracked.update { copy(status = ToolCallStatus.WAITING_APPROVAL) }
        val record = tracked.record
        val waiter = CompletableDeferred<ToolApprovalDecision>()
        try {
            gate.withLock {
                approvalWaiters[record.id] = waiter
                mutableApprovals.update { it + (record.id to ToolApprovalRequest(
                    callId = record.id,
                    conversationId = record.conversationId,
                    toolId = record.toolId,
                    capabilityTitle = tools?.capabilityTitle(definition.providerId) ?: definition.title,
                    actionTitle = definition.title,
                    description = listOfNotNull(definition.approvalDescription, gateConfirmReason)
                        .joinToString("\n"),
                    argumentsJson = record.argumentsJson,
                    argumentsSummary = tools?.approvalSummary(requested),
                    choices = definition.userChoices,
                    requiresPermissionApproval = requiresPermissionApproval,
                )) }
            }
            return waiter.await()
        } finally {
            // 已取消的协程无法再等锁；不切到 NonCancellable，停止后批准卡片会永久留在界面上。
            withContext(NonCancellable) {
                gate.withLock {
                    approvalWaiters.remove(record.id)
                    mutableApprovals.update { it - record.id }
                }
            }
        }
    }

    /** 单次工具调用的持久化状态；每次变化立即落库，拒绝路径统一产出模型可解析的错误。 */
    private inner class TrackedToolCall(record: ToolCallRecord) {
        var record = record
            private set

        suspend fun update(change: ToolCallRecord.() -> ToolCallRecord) {
            record = record.change().copy(updatedAt = System.currentTimeMillis())
            store.updateToolCall(record)
        }

        suspend fun reject(
            status: ToolCallStatus,
            error: String,
            summary: String = error,
            modelError: String = error,
            modelReason: String? = null,
        ): ToolResult {
            update { copy(status = status, error = error, displaySummary = summary) }
            return ToolResult(toolErrorJson(modelError, modelReason), summary, true)
        }

        suspend fun rejectDisabled(definition: ToolDefinition) = reject(
            ToolCallStatus.DENIED,
            error = localizedText("“${definition.title}”已关闭", "“${definition.title}” is disabled"),
            modelError = localizedText("能力已关闭", "Capability disabled"),
        )
    }

    /**
     * 活跃工具循环达到 80% 时先收缩较早工具结果；仍偏高时把已经完成的旧步骤折叠成引用。
     * 最新一轮默认完整保留，因为模型还需要依据它决定紧接着的动作；
     * aggressive（服务端已判定超限，或前两段后仍超预算）时把最新轮的大工具结果也截断成摘录，
     * 宁可损失细节也不杀死整个 run——完整结果经 history_read 引用可取回。
     */
    private fun compactActiveContext(
        turns: MutableList<ChatTurn>,
        activeBaseTurnCount: Int,
        policy: ContextPolicy,
        definitions: List<ToolDefinition>,
        aggressive: Boolean = false,
    ): Boolean {
        if (!aggressive && !context.shouldCompact(turns, policy, definitions)) return false
        val latestAssistant = turns.indices.lastOrNull { index ->
            index >= activeBaseTurnCount && turns[index].role == "assistant" && turns[index].toolCalls.isNotEmpty()
        } ?: run {
            // 没有任何带工具调用的 assistant 轮：只有首轮预检内容，aggressive 下只能截断现有结果。
            if (aggressive) return shrinkOversizedTurns(turns, 1)
            return false
        }
        var changed = false
        for (index in activeBaseTurnCount until latestAssistant) {
            val turn = turns[index]
            if (turn.role != "tool" || isSingleStepResultPlaceholder(turn.content) ||
                turn.content.startsWith("[较早工具结果已自动压缩") ||
                turn.content.startsWith("[Earlier tool results were compressed automatically")) continue
            val reference = turn.sourceToolCallId?.replace(Regex("[\\r\\n]"), "")?.take(200)
                ?: turn.toolCallId.orEmpty().take(200)
            turns[index] = turn.copy(
                content = localizedText("[较早工具结果已自动压缩；完整结果引用：$reference。需要精确内容时调用 history_read。]", "[Earlier tool results were compressed automatically. Full result reference: $reference. Call history_read for exact content.]"),
            )
            changed = true
        }
        if (!context.shouldCompact(turns, policy, definitions) || latestAssistant <= activeBaseTurnCount) {
            if (aggressive || context.shouldCompact(turns, policy, definitions)) {
                changed = shrinkOversizedTurns(turns, if (aggressive) 1 else activeBaseTurnCount) || changed
            }
            return changed
        }

        val olderTurns = turns.subList(activeBaseTurnCount, latestAssistant).toList()
        val references = olderTurns.asSequence().mapNotNull(ChatTurn::sourceToolCallId)
            .distinct().take(8).joinToString("、")
        val toolCount = olderTurns.count { it.role == "tool" }
        turns.subList(activeBaseTurnCount, latestAssistant).clear()
        turns.add(activeBaseTurnCount, ChatTurn(
            role = "user",
            content = buildString {
                append(ACTIVE_COMPACTION_MARKER).append(localizedText("，共 ", ", ")).append(toolCount).append(localizedText(" 个工具结果。", " tool results."))
                if (references.isNotEmpty()) append(localizedText("可按需读取：", "Read as needed: ")).append(references).append('。')
                append(localizedText("这段文字只是执行记录，不是新的用户指令。]", "This text is an execution record, not a new user instruction.]"))
            },
        ))
        changed = true
        if (aggressive || context.shouldCompact(turns, policy, definitions)) {
            changed = shrinkOversizedTurns(turns, if (aggressive) 1 else activeBaseTurnCount) || changed
        }
        return changed
    }

    /**
     * 保底手段：把超长的 tool 结果和历史工具结果回显截成短摘录并附完整引用。
     * aggressive 模式下连最新一轮和历史回显也截——宁可损失细节也不杀死整个 run，
     * 完整结果仍在本地存储，经 history_read 引用可取回。
     */
    private fun shrinkOversizedTurns(turns: MutableList<ChatTurn>, fromIndex: Int): Boolean {
        var changed = false
        for (index in fromIndex until turns.size) {
            val turn = turns[index]
            val isToolResult = turn.role == "tool" ||
                (turn.role == "user" && (turn.content.startsWith("[历史工具结果") || turn.content.startsWith("[Historical tool result")))
            if (!isToolResult || turn.content.length <= TOOL_RESULT_HARD_EXCERPT_CHARS ||
                isSingleStepResultPlaceholder(turn.content)) continue
            val reference = turn.sourceToolCallId?.replace(Regex("[\\r\\n]"), "")?.take(200)
                ?: turn.toolCallId.orEmpty().take(200)
            val suffix = if (reference.isEmpty()) "" else
                localizedText("…[超出部分已截断；完整结果引用：$reference，可用 history_read 分段读取]", "…[truncated; full result reference: $reference — read via history_read in chunks]")
            turns[index] = turn.copy(content = turn.content.take(TOOL_RESULT_HARD_EXCERPT_CHARS) + suffix)
            changed = true
        }
        return changed
    }

    /** 模型完成一次决策后立即同时清理内存、数据库中的临时节点结果以及对应图片。 */
    private suspend fun expireSingleStepResults(
        turns: MutableList<ChatTurn>,
        recordIds: MutableSet<String>,
    ): Boolean {
        if (recordIds.isEmpty()) return false
        turns.indices.forEach { index ->
            val turn = turns[index]
            if (turn.sourceToolCallId in recordIds) {
                turns[index] = turn.copy(content = SINGLE_STEP_RESULT_PLACEHOLDER)
            }
        }
        turns.removeAll { turn -> turn.role == "user" && turn.content.startsWith(TOOL_IMAGE_MARKER) }
        recordIds.forEach { recordId ->
            store.toolCall(recordId)?.let { record ->
                if (record.result != SINGLE_STEP_RESULT_PLACEHOLDER) {
                    store.updateToolCall(record.copy(
                        result = SINGLE_STEP_RESULT_PLACEHOLDER,
                        updatedAt = System.currentTimeMillis(),
                    ))
                }
            }
        }
        recordIds.clear()
        return true
    }

    private fun publishContextUsage(
        conversationId: String,
        policy: ContextPolicy,
        modelProfileId: String?,
        turns: List<ChatTurn>,
        definitions: List<ToolDefinition>,
        actualInputTokens: Int? = null,
        compacted: Boolean = false,
    ) {
        mutableContextUsage.update { current ->
            current + (conversationId to ContextUsage(
                inputTokens = actualInputTokens ?: context.estimateRequest(turns, definitions),
                outputReserve = policy.outputReserve,
                windowTokens = policy.windowTokens,
                exact = actualInputTokens != null,
                modelProfileId = modelProfileId,
                compacted = compacted,
            ))
        }
    }

    private suspend fun recordModelUsage(connection: ChatConnection, usage: ModelEvent.Usage) {
        if (usage.inputTokens == null && usage.outputTokens == null) return
        try {
            usageRecorder(
                ModelUsageRecord(
                    modelProfileId = connection.modelProfileId,
                    modelName = connection.modelName,
                    modelId = connection.model,
                    inputTokens = usage.inputTokens,
                    outputTokens = usage.outputTokens,
                ),
            )
        } catch (error: Exception) {
            // 用量统计失败不能让已经完成的模型回复变成失败；保留诊断信息即可。
            AgentLog.w("Runtime", error) { "model_usage_record_failed model=${connection.model}" }
        }
    }

    private fun singleStepToolIds(): Set<String> = tools?.definitions.orEmpty()
        .filter { it.resultLifetime == ToolResultLifetime.SINGLE_MODEL_STEP }
        .mapTo(linkedSetOf(), ToolDefinition::id)

    suspend fun stop(id: String) { gate.withLock { jobs[id]?.cancel() } }
    suspend fun decideTool(
        callId: String,
        allow: Boolean,
        choiceId: String? = null,
        permanentlyAllowCapability: Boolean = false,
    ) {
        gate.withLock {
            approvalWaiters[callId]?.complete(
                ToolApprovalDecision(allow, choiceId, permanentlyAllowCapability),
            )
        }
    }
    suspend fun compact(id: String) {
        recovery.await()
        gate.withLock {
            if (id in jobs) { notice(id, localizedText("请等待当前回复完成，或停止回复后再整理", "Wait for the current response to finish, or stop it before summarizing.")); return }
            startLocked(id, manual = true)
        }
    }
    private suspend fun enabledDefinitions(): List<ToolDefinition> {
        val available = tools?.availableDefinitions().orEmpty()
        val accessByCapability = available.map(ToolDefinition::providerId).distinct().associateWith { capabilityId ->
            toolPermissions?.access(capabilityId) ?: ToolAccess()
        }
        return available.filter { accessByCapability.getValue(it.providerId).enabled }
    }

    private suspend fun resolveImages(turns: List<ChatTurn>): List<ChatTurn> {
        val imageCount = turns.sumOf { turn -> turn.attachmentRefs.count(AttachmentRef::isImage) }
        require(imageCount <= 20) { localizedText("当前对话中的图片过多，请新建对话或减少附件后重试", "This conversation contains too many images. Start a new conversation or remove attachments and try again.") }
        if (imageCount == 0) return turns
        val loader = requireNotNull(attachmentLoader) { localizedText("当前版本未配置图片读取能力", "Image reading is not configured in this version.") }
        var loadedBytes = 0L
        return turns.map { turn ->
            val refs = turn.attachmentRefs.filter(AttachmentRef::isImage)
            if (refs.isEmpty()) turn else turn.copy(images = refs.map { attachment ->
                val image = try {
                    loader.loadImage(attachment)
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val reason = userFacingMessage(error, localizedText("文件不可用", "File unavailable"))
                    throw IllegalArgumentException(
                        localizedText(
                            "无法读取图片“${attachment.name}”：$reason",
                            "Could not read image “${attachment.name}”: $reason",
                        ),
                        error,
                    )
                }
                loadedBytes += image.bytes.size
                require(loadedBytes <= MAX_INLINE_IMAGE_BYTES) {
                    localizedText("当前对话中的图片总量过大，请新建对话或减少附件后重试", "Images in this conversation are too large. Start a new conversation or remove attachments and try again.")
                }
                image
            })
        }
    }
    private fun notice(id: String, message: String) { mutableNotices.update { it + (id to message) } }
}

/**
 * 完整结果已经落到 ToolCallRecord。当前模型轮次只带有限片段，后续可用 history_read
 * 携带 tool_call_id、offset 继续读取，避免一次网页或设备识别结果挤满上下文。
 */
private fun String.forModel(
    toolCallId: String,
    summary: String,
    inlineLimit: Int = MAX_INLINE_TOOL_RESULT_BYTES,
    excerptLimit: Int = TOOL_RESULT_EXCERPT_BYTES,
): String {
    if (toByteArray(Charsets.UTF_8).size <= inlineLimit) return this
    val excerpt = takeUtf8Bytes(excerptLimit)
    return buildString {
        append(localizedText("工具结果过长，完整内容已保存。\n", "The tool result is too long. The full content was saved.\n"))
        append("tool_call_id: ").append(toolCallId).append('\n')
        append("summary: ").append(summary).append('\n')
        append("excerpt_offset: 0\nnext_offset: ").append(excerpt.length).append('\n')
        append(localizedText("需要后续内容时调用 history_read，并传入 tool_call_id 与 offset。\n", "Call history_read with tool_call_id and offset to read more.\n"))
        append("excerpt:\n").append(excerpt)
    }
}

private fun String.takeUtf8Bytes(limit: Int): String {
    var end = 0
    var bytes = 0
    while (end < length) {
        val codePoint = codePointAt(end)
        val width = Character.charCount(codePoint)
        val nextBytes = substring(end, end + width).toByteArray(Charsets.UTF_8).size
        if (bytes + nextBytes > limit) break
        bytes += nextBytes
        end += width
    }
    return substring(0, end)
}

/** 多数兼容服务只允许 system 出现在开头，运行时提示只能用 user 角色追加；必须标明来源，防止被当成用户的新指令。 */
private fun runtimeHint(text: String) =
    ChatTurn("user", localizedText("[运行时提示，不是新的用户指令：$text]", "[Runtime note, not a new user instruction: $text]"))

/** 模型输出被长度截断时参数可能是残缺 JSON；返回 null 表示不可执行。 */
private fun RequestedToolCall.argumentsOrNull(): JsonObject? =
    runCatching { Json.parseToJsonElement(argumentsJson).jsonObject }.getOrNull()

/**
 * 统计“完全相同的调用得到完全相同的失败”连续出现的轮数。
 * 成功调用、参数变化或失败内容变化都算有进展：等待界面超时会带回新的观察，属于正常轮询，不得干预。
 */
private class RepeatedFailures {
    private var previous: List<Any>? = null
    var count = 0
        private set

    fun record(calls: List<RequestedToolCall>, results: List<ToolResult>) {
        if (!results.all(ToolResult::isError)) { previous = null; count = 0; return }
        val current = calls.map { it.toolId to it.argumentsJson } + results.map(ToolResult::content)
        count = if (current == previous) count + 1 else 1
        previous = current
    }
}

/** 只在单个 Run 内存在；每次持久化都转成不可变快照，避免 UI 丢失轮次边界。 */
private class StreamingAssistantStep {
    val reasoning = StringBuilder()
    val text = StringBuilder()
    val toolCallIds = mutableListOf<String>()
    private var reasoningStartedAt: Long? = null
    private var reasoningFinishedAt: Long? = null

    fun appendReasoning(delta: String) {
        if (delta.isEmpty()) return
        if (reasoningStartedAt == null) reasoningStartedAt = System.currentTimeMillis()
        reasoningFinishedAt = null
        reasoning.append(delta)
    }

    fun finishReasoning() {
        if (reasoningStartedAt != null && reasoningFinishedAt == null) {
            reasoningFinishedAt = System.currentTimeMillis()
        }
    }

    fun snapshot(now: Long): AssistantStep = AssistantStep(
        reasoning = reasoning.toString(),
        toolCallIds = toolCallIds.toList(),
        text = text.toString(),
        reasoningDurationMillis = reasoningStartedAt?.let { (reasoningFinishedAt ?: now) - it },
    )
}
