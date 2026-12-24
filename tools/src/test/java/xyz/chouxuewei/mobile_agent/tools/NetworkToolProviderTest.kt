package xyz.chouxuewei.mobile_agent.tools

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.RequestedToolCall
import xyz.chouxuewei.mobile_agent.core.ToolExecutionContext

class NetworkToolProviderTest {
    private val context = ToolExecutionContext("c", "r", "m", "")

    private fun call(url: String) = RequestedToolCall("1", "network_fetch", """{"url":"$url"}""")

    private fun provider(interceptor: Interceptor) =
        NetworkToolProvider(OkHttpClient.Builder().followRedirects(false).addInterceptor(interceptor).build())

    private fun respond(chain: Interceptor.Chain, body: String, code: Int = 200, location: String? = null) =
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
            .apply { location?.let { header("Location", it) } }
            .body(body.toResponseBody("text/html; charset=utf-8".toMediaType())).build()

    @Test fun `every spelling of a local address is blocked before a request is sent`() = runBlocking {
        val requests = AtomicInteger()
        val provider = provider { requests.incrementAndGet(); respond(it, "secret") }
        for (host in listOf(
            "127.0.0.1", "192.168.1.1", "2130706433", "[::1]", "[::ffff:127.0.0.1]",
            "[::7f00:1]", "[64:ff9b::c0a8:101]", "[2002:c0a8:101::1]", "[fd00::1]",
        )) {
            assertTrue(host, provider.execute(call("http://$host/"), context).isError)
        }
        assertEquals(0, requests.get())
    }

    @Test fun `redirect to a local address is blocked`() = runBlocking {
        val requests = AtomicInteger()
        val provider = provider { requests.incrementAndGet(); respond(it, "", 302, "http://2130706433/admin") }
        assertTrue(provider.execute(call("http://93.184.216.34/"), context).isError)
        assertEquals(1, requests.get())
    }

    @Test fun `public addresses still work including translated ipv6`() = runBlocking {
        val provider = provider { respond(it, "<html><title>标题</title><body>正文</body></html>") }
        for (host in listOf("93.184.216.34", "[64:ff9b::5db8:d822]")) {
            val result = provider.execute(call("http://$host/"), context)
            assertFalse(result.content, result.isError)
            assertTrue(result.content.contains("正文"))
        }
    }

    @Test fun `cancelling the tool aborts the request instead of waiting for it`() = runBlocking {
        val started = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val provider = provider { chain ->
            started.countDown()
            // 上限只为旧行为下测试也能结束；正常情况下取消会立即打断等待。
            repeat(500) {
                if (chain.call().isCanceled()) { aborted.countDown(); throw IOException("Canceled") }
                Thread.sleep(10)
            }
            respond(chain, "late")
        }
        val job = launch(Dispatchers.Default) { provider.execute(call("http://93.184.216.34/"), context) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        withTimeout(1_000) { job.cancelAndJoin() }
        assertTrue(aborted.await(1, TimeUnit.SECONDS))
    }
}
