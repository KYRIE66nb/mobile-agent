package xyz.chouxuewei.mobile_agent.core

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 流式落盘合并：写入次数有界，但任何结束路径都不丢字，首字仍立即可见。 */
class ChatRuntimeStreamingTest {

    @Test fun `thousand deltas do not cause a thousand writes`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val gateway = ScriptedGateway { _, _ ->
            repeat(1_000) { emit(ModelEvent.TextDelta("字")); delay(1) }
            emit(ModelEvent.Completed("stop"))
        }
        val startedAt = System.currentTimeMillis()
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope)
        runtime.send("c", "长回复", emptyList())
        runtime.awaitIdle()
        val elapsed = System.currentTimeMillis() - startedAt
        println("STREAM_WRITES deltas=1000 writes=${store.replyWrites.size} elapsed_ms=$elapsed")
        assertEquals("字".repeat(1_000), store.reply.text)
        assertEquals(MessageStatus.COMPLETE, store.reply.status)
        assertTrue("writes=${store.replyWrites.size}", store.replyWrites.size <= elapsed / 50 + 3)
    }

    @Test fun `first token and text before a pause are visible while the stream is open`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val first = CompletableDeferred<Unit>()
        val gateway = ScriptedGateway { _, _ ->
            emit(ModelEvent.TextDelta("首")); first.await()
            emit(ModelEvent.TextDelta("二")); emit(ModelEvent.TextDelta("三"))
            awaitCancellation()
        }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope)
        runtime.send("c", "开始", emptyList())
        waitUntil { store.memory.history.any { it.text == "首" } }
        first.complete(Unit)
        // 模型停顿期间没有新事件驱动写入，尾部文本仍必须自行落盘。
        waitUntil(1_000) { store.reply.text == "首二三" }
    }

    @Test fun `stop keeps every received delta`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val received = CompletableDeferred<Unit>()
        val gateway = ScriptedGateway { _, _ ->
            emit(ModelEvent.ReasoningDelta("思考"))
            repeat(200) { emit(ModelEvent.TextDelta("$it,")) }
            received.complete(Unit); awaitCancellation()
        }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope)
        runtime.send("c", "开始", emptyList())
        received.await(); runtime.stop("c"); runtime.awaitIdle()
        assertEquals((0 until 200).joinToString("") { "$it," }, store.reply.text)
        assertEquals("思考", store.reply.assistantSteps.single().reasoning)
        assertEquals(MessageStatus.CANCELLED, store.reply.status)
    }

    @Test fun `failure keeps every received delta`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val gateway = ScriptedGateway { _, _ ->
            repeat(200) { emit(ModelEvent.TextDelta("$it,")) }
            emit(ModelEvent.Error("服务异常"))
        }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope)
        runtime.send("c", "开始", emptyList()); runtime.awaitIdle()
        assertEquals((0 until 200).joinToString("") { "$it," }, store.reply.text)
        assertEquals(MessageStatus.FAILED, store.reply.status)
    }

    @Test fun `text and call ids are persisted before the tool runs`() = runtimeTest { scope ->
        val store = RecordingConversationStore()
        val seen = CopyOnWriteArrayList<Message>()
        val provider = FakeToolProvider("read") { seen += store.reply; ToolResult("{}", "done") }
        val gateway = ScriptedGateway { index, _ ->
            if (index == 0) { repeat(50) { emit(ModelEvent.TextDelta("$it,")) }; callTool("read") } else say("完成")
        }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope,
            tools = ToolRegistry(listOf(provider)), toolPermissions = fullAccess)
        runtime.send("c", "开始", emptyList()); runtime.awaitIdle()
        assertEquals((0 until 50).joinToString("") { "$it," }, seen.single().text)
        assertEquals(1, seen.single().assistantSteps.single().toolCallIds.size)
    }

    @Test fun `failing store write fails the run instead of being swallowed`() = runtimeTest { scope ->
        val store = object : RecordingConversationStore() {
            override suspend fun updateReply(run: Run, text: String, assistantSteps: List<AssistantStep>): Unit =
                throw IllegalStateException("磁盘已满")
        }
        val gateway = ScriptedGateway { _, _ -> emit(ModelEvent.TextDelta("内容")); awaitCancellation() }
        val runtime = ChatRuntime(store, { connectionTo(gateway) }, scope)
        runtime.send("c", "开始", emptyList()); runtime.awaitIdle()
        assertEquals(MessageStatus.FAILED, store.reply.status)
        assertEquals("内容", store.reply.text)
        assertEquals("磁盘已满", store.reply.error)
    }
}
