package xyz.chouxuewei.mobile_agent.model

import java.io.IOException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/**
 * 在 OkHttp 回调线程内用 [read] 读完响应再恢复协程：读取期间取消会立即中断连接，响应体总会关闭。
 * [read] 抛出的异常必须交还调用方；OkHttp 对回调异常只记录日志，漏掉它协程会永远挂起。
 */
internal suspend fun <T> Call.await(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWith(Result.failure(e))
        override fun onResponse(call: Call, response: Response) =
            continuation.resumeWith(runCatching { response.use(read) })
    })
}
