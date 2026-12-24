package xyz.chouxuewei.mobile_agent.core

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class GatewayResilienceTest {

    private fun ok(text: String = "完成") = ChatModelGateway { flow {
        emit(ModelEvent.TextDelta(text)); emit(ModelEvent.Completed("stop"))
    } }

    private fun failing(vararg messages: String) = ChatModelGateway { flow {
        messages.forEach { emit(ModelEvent.Error(it)) }
    } }

    private fun request() = ChatRequest(listOf(ChatTurn("user", "你好")), 128)

    @Test fun retryingGatewaySucceedsFirstTryWithoutDelay() = runBlocking {
        var calls = 0
        val upstream = ChatModelGateway { calls++; ok().stream(it) }
        val events = RetryingGateway(upstream, sleeper = {}).stream(request()).toList()
        assertEquals(1, calls)
        assertTrue(events.any { it is ModelEvent.Completed })
    }

    @Test fun retryingGatewayRetriesTransientErrorThenSucceeds() = runBlocking {
        var calls = 0
        val upstream = ChatModelGateway { flow {
            calls++
            if (calls < 3) emit(ModelEvent.Error("请求超时 (HTTP 408)"))
            else { emit(ModelEvent.TextDelta("恢复")); emit(ModelEvent.Completed("stop")) }
        } }
        val events = RetryingGateway(upstream, maxAttempts = 3, sleeper = {}).stream(request()).toList()
        assertEquals(3, calls)
        assertEquals("恢复", events.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
        assertFalse(events.any { it is ModelEvent.Error })
    }

    @Test fun retryableHttpStatusesAreRecognizedWithAndWithoutBusinessCodes() {
        listOf(408, 429, 500, 503, 599).forEach { status ->
            listOf("(HTTP $status)", "(HTTP $status · server_busy)", "(HTTP $status · 1302)").forEach { diagnostic ->
                assertTrue(diagnostic, isRetryableModelError("模型请求失败 $diagnostic"))
            }
        }
    }

    @Test fun otherHttpStatusesDoNotRetryEvenWhenMessageMentionsTimeout() {
        listOf(200, 400, 401, 403, 404, 409, 413, 499, 600).forEach { status ->
            listOf("(HTTP $status)", "(HTTP $status · permission_denied)").forEach { diagnostic ->
                assertFalse(diagnostic, isRetryableModelError("timeout 中断 $diagnostic"))
            }
        }
    }

    @Test fun retryingGatewayRecoversFromTransientErrorWithBusinessCode() = runBlocking {
        listOf("(HTTP 408 · request_timeout)", "(HTTP 429 · 1302)", "(HTTP 503 · server_busy)").forEach { diagnostic ->
            var calls = 0
            val upstream = ChatModelGateway { flow {
                calls++
                if (calls == 1) emit(ModelEvent.Error("模型请求失败 $diagnostic"))
                else { emit(ModelEvent.TextDelta("恢复")); emit(ModelEvent.Completed("stop")) }
            } }
            val events = RetryingGateway(upstream, maxAttempts = 2, sleeper = {}).stream(request()).toList()
            assertEquals(diagnostic, 2, calls)
            assertEquals("恢复", events.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
            assertFalse(diagnostic, events.any { it is ModelEvent.Error })
        }
    }

    @Test fun retryingGatewayDoesNotRetryPermanentError() = runBlocking {
        var calls = 0
        val upstream = ChatModelGateway { calls++; failing("API 密钥无效 (HTTP 401)").stream(it) }
        val events = RetryingGateway(upstream, sleeper = {}).stream(request()).toList()
        assertEquals(1, calls)
        assertTrue(events.single() is ModelEvent.Error)
    }

    @Test fun retryingGatewayStopsRetryingAfterContentStarted() = runBlocking {
        var calls = 0
        val upstream = ChatModelGateway { flow {
            calls++
            emit(ModelEvent.TextDelta("半截回复"))
            emit(ModelEvent.Error("回复意外中断，已生成的内容已保留"))
        } }
        val events = RetryingGateway(upstream, sleeper = {}).stream(request()).toList()
        assertEquals(1, calls)
        assertEquals("半截回复", events.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
        assertTrue(events.last() is ModelEvent.Error)
    }

    @Test fun retryingGatewayExhaustsAttemptsAndReportsLastError() = runBlocking {
        var calls = 0
        val upstream = ChatModelGateway { calls++; failing("服务不可用 (HTTP 503)").stream(it) }
        val events = RetryingGateway(upstream, maxAttempts = 2, sleeper = {}).stream(request()).toList()
        assertEquals(2, calls)
        assertTrue(events.last() is ModelEvent.Error)
    }

    @Test fun failoverGatewaySwitchesToBackupOnPreContentFailure() = runBlocking {
        var backupCalls = 0
        val backup = ChatModelGateway { backupCalls++; ok("备用回答").stream(it) }
        val gateway = FailoverGateway(failing("密钥无效 (HTTP 401)"), backup)
        val events = gateway.stream(request()).toList()
        assertEquals(1, backupCalls)
        assertEquals("备用回答", events.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
    }

    @Test fun failoverGatewayKeepsPartialPrimaryOutput() = runBlocking {
        var backupCalls = 0
        val backup = ChatModelGateway { backupCalls++; ok("备用").stream(it) }
        val primary = ChatModelGateway { flow {
            emit(ModelEvent.TextDelta("主模型半截"))
            emit(ModelEvent.Error("回复意外中断"))
        } }
        val events = FailoverGateway(primary, backup).stream(request()).toList()
        assertEquals(0, backupCalls)
        assertEquals("主模型半截", events.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
        assertTrue(events.last() is ModelEvent.Error)
    }

    @Test fun failoverGatewayPassesThroughWhenPrimarySucceeds() = runBlocking {
        var backupCalls = 0
        val backup = ChatModelGateway { backupCalls++; ok().stream(it) }
        val events = FailoverGateway(ok("主回答"), backup).stream(request()).toList()
        assertEquals(0, backupCalls)
        assertTrue(events.any { it is ModelEvent.Completed })
    }

    @Test fun composedResilienceRetriesEachEndpointThenFailsOver() = runBlocking {
        var primaryCalls = 0
        val primary = ChatModelGateway { primaryCalls++; failing("超时 (HTTP 408)").stream(it) }
        var backupCalls = 0
        val backup = ChatModelGateway { backupCalls++; ok("备用恢复").stream(it) }
        val gateway = FailoverGateway(
            RetryingGateway(primary, maxAttempts = 2, sleeper = {}),
            RetryingGateway(backup, sleeper = {}),
        )
        val events = gateway.stream(request()).toList()
        assertEquals(2, primaryCalls)
        assertEquals(1, backupCalls)
        assertEquals("备用恢复", events.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
    }

    /** 前若干次以 [failure] 失败，随后成功；返回（调用次数，各次等待时长，收到的事件）。 */
    private fun retryOnce(failure: suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.() -> Unit) = runBlocking {
        var calls = 0
        val waits = mutableListOf<Long>()
        val upstream = ChatModelGateway { flow {
            if (calls++ == 0) failure() else { emit(ModelEvent.TextDelta("恢复")); emit(ModelEvent.Completed("stop")) }
        } }
        val events = RetryingGateway(upstream, sleeper = { waits += it }).stream(request()).toList()
        Triple(calls, waits.toList(), events)
    }

    @Test fun retryWaitsAtLeastAsLongAsTheServerAsked() {
        val (calls, waits, _) = retryOnce { emit(ModelEvent.Error("限流 (HTTP 429)", retryAfterMillis = 5_000)) }
        assertEquals(2, calls)
        assertEquals(listOf(5_000L), waits)
        // 服务端要求比退避还短时，仍按退避等待。
        assertEquals(listOf(1_000L), retryOnce { emit(ModelEvent.Error("限流 (HTTP 429)", retryAfterMillis = 10)) }.second)
    }

    @Test fun retryIsAbandonedWhenTheServerAsksForAnUnreasonableWait() {
        val (calls, waits, events) = retryOnce { emit(ModelEvent.Error("额度用尽 (HTTP 429)", retryAfterMillis = 3_600_000)) }
        assertEquals(1, calls)
        assertTrue(waits.isEmpty())
        assertEquals("额度用尽 (HTTP 429)", (events.single() as ModelEvent.Error).message)
    }

    @Test fun gatewayVerdictOverridesMessageGuessing() {
        assertEquals(1, retryOnce { emit(ModelEvent.Error("证书校验中断", retryable = false)) }.first)
        assertEquals(2, retryOnce { emit(ModelEvent.Error("无法连接模型服务", retryable = true)) }.first)
    }

    @Test fun onlyTransportExceptionsAreRetried() {
        assertEquals(2, retryOnce { throw IOException("unexpected end of stream") }.first)
        assertEquals(1, retryOnce { throw IllegalArgumentException("服务地址无效") }.first)
    }

    @Test fun upstreamInternalTimeoutIsRetriedButRealCancellationIsNot() = runBlocking {
        assertEquals(2, retryOnce { withTimeout(10) { awaitCancellation() } }.first)
        var calls = 0
        val entered = CompletableDeferred<Unit>()
        val upstream = ChatModelGateway { flow { calls++; entered.complete(Unit); awaitCancellation() } }
        val job = launch { RetryingGateway(upstream, sleeper = {}).stream(request()).collect {} }
        entered.await(); job.cancelAndJoin()
        assertEquals(1, calls)
    }

    @Test fun backupFailureReasonReachesTheCollectorIntact() = runBlocking {
        val gateway = FailoverGateway(failing("主模型不可用 (HTTP 503)"), failing("备用密钥无效 (HTTP 401)"))
        // 与 ChatRuntime 相同：收集方在收到错误事件时直接抛出。
        val thrown = runCatching {
            gateway.stream(request()).collect { if (it is ModelEvent.Error) error(it.message) }
        }.exceptionOrNull()
        assertEquals("备用密钥无效 (HTTP 401)", thrown?.message)
    }
}
