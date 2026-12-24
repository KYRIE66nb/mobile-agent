package xyz.chouxuewei.mobile_agent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.Action
import xyz.chouxuewei.mobile_agent.core.ActionResult
import xyz.chouxuewei.mobile_agent.core.DeviceGateway
import xyz.chouxuewei.mobile_agent.core.DeviceResult
import xyz.chouxuewei.mobile_agent.core.ExecutionMode
import xyz.chouxuewei.mobile_agent.core.ExecutionSession
import xyz.chouxuewei.mobile_agent.core.NodeBounds
import xyz.chouxuewei.mobile_agent.core.NodeRef
import xyz.chouxuewei.mobile_agent.core.NodeSnapshot
import xyz.chouxuewei.mobile_agent.core.Observation
import xyz.chouxuewei.mobile_agent.core.RequestedToolCall
import xyz.chouxuewei.mobile_agent.core.ToolExecutionContext
import xyz.chouxuewei.mobile_agent.core.Viewport

class DeviceToolProviderWaitTest {
    private val context = ToolExecutionContext("c", "r", "m", "")

    /** 依次返回预设的界面，最后一个一直重复。 */
    private class FakeGateway(private val screens: List<Observation>) : DeviceGateway {
        var inspections = 0
        override suspend fun openSession(mode: ExecutionMode) =
            DeviceResult.Success(ExecutionSession("s", mode, emptySet()))
        override suspend fun observe(sessionId: String) = DeviceResult.Success(screens.last())
        override suspend fun inspect(sessionId: String) =
            DeviceResult.Success(screens[minOf(inspections++, screens.lastIndex)])
        override suspend fun execute(sessionId: String, observationId: String?, action: Action) = ActionResult.Performed("")
        override suspend fun closeSession(sessionId: String) = DeviceResult.Success(Unit)
    }

    private fun screen(packageName: String?, vararg nodes: NodeSnapshot) =
        Observation("o", "s", 0, 0, Viewport(100, 100), 0, packageName, null, nodes.toList())

    private fun node(text: String, viewId: String? = null) = NodeSnapshot(
        NodeRef("n-$text"), NodeBounds(0, 0, 10, 10), text, null, "android.widget.Button", "app",
        editable = false, focused = false, enabled = true, visible = true, viewId = viewId,
    )

    private fun run(gateway: FakeGateway, toolId: String, arguments: String) = runBlocking {
        val provider = DeviceToolProvider(gateway)
        assertFalse(provider.execute(RequestedToolCall("1", "device_open", """{"mode":"main"}"""), context).isError)
        provider.execute(RequestedToolCall("2", toolId, arguments), context)
    }

    @Test fun `a transition with no readable window does not count as the target disappearing`() {
        val gateway = FakeGateway(listOf(
            screen(null), screen("app", node("加载中")), screen("app", node("完成")),
        ))
        val result = run(gateway, "device_wait_for", """{"session_id":"s","state":"absent","text":"加载中","interval_ms":200}""")
        assertFalse(result.isError)
        assertEquals(3, gateway.inspections)
    }

    @Test fun `an app that cannot be determined has not been left yet`() {
        val gateway = FakeGateway(listOf(screen(null), screen("app"), screen("launcher")))
        assertFalse(run(gateway, "device_wait_for", """{"session_id":"s","state":"absent","package_name":"app","interval_ms":200}""").isError)
        assertEquals(3, gateway.inspections)
    }

    @Test fun `batch waits accept the short view id returned by observations`() {
        val screens = listOf(screen("app", node("提交", "app:id/submit")))
        for (id in listOf("submit", "app:id/submit")) {
            val result = run(FakeGateway(screens), "device_batch",
                """{"session_id":"s","final_observation":false,"steps":[{"action":"wait_until","target_view_id":"$id","timeout_ms":0}]}""")
            assertFalse(result.content, result.isError)
        }
        // 目标仍在屏幕上时，不能因为写法不同就报告已经消失。
        val absent = run(FakeGateway(screens), "device_batch",
            """{"session_id":"s","final_observation":false,"steps":[{"action":"wait_until","state":"absent","target_view_id":"submit","timeout_ms":0}]}""")
        assertTrue(absent.isError)
    }

    @Test fun `present waits time out with the latest screen`() {
        val result = run(FakeGateway(listOf(screen("app", node("别的")))), "device_wait_for",
            """{"session_id":"s","text":"目标","timeout_ms":0}""")
        assertTrue(result.isError)
        assertEquals("false", Json.parseToJsonElement(result.content).jsonObject["matched"]!!.jsonPrimitive.content)
    }
}
