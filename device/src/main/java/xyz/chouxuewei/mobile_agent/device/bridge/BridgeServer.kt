package xyz.chouxuewei.mobile_agent.device.bridge

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import xyz.chouxuewei.mobile_agent.core.AgentLog

/**
 * 只绑 127.0.0.1 的最小 HTTP/1.1 服务：协程 accept、连接 keep-alive、
 * Bearer 鉴权（本机其它 App 即使扫到端口也只会拿到 401）、GET /screen 走 MJPEG 流。
 */
class BridgeServer(
    private val controller: BridgeController,
    private val tokenProvider: () -> String,
    private val port: Int = BridgeSettings.DEVICE_PORT,
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val connections = java.util.Collections.synchronizedSet(mutableSetOf<Socket>())

    @Volatile
    var listening: Boolean = false
        private set

    fun start(scope: CoroutineScope) {
        if (acceptJob != null) return
        val socket = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        listening = true
        // 每个连接都会阻塞一个线程等待输入；独立额度避免空闲连接占满全应用共用的 IO 线程。
        val dispatcher = Dispatchers.IO.limitedParallelism(MAX_CONNECTIONS + 1)
        acceptJob = scope.launch(dispatcher) {
            AgentLog.i("Bridge") { "listening port=$port" }
            while (isActive) {
                val client = try {
                    socket.accept()
                } catch (error: SocketException) {
                    if (!isActive || socket.isClosed) break
                    // 描述符临时耗尽等情况会自行恢复；直接退出会让桥停止响应却仍显示为已开启。
                    AgentLog.w("Bridge", error) { "accept_failed" }
                    delay(ACCEPT_RETRY_DELAY_MS)
                    continue
                }
                if (connections.size >= MAX_CONNECTIONS) {
                    runCatching {
                        client.use {
                            writeResponse(BufferedOutputStream(it.getOutputStream()), 503,
                                BridgeProtocol.errorJson("too_many_connections", "too many open connections"), close = true)
                        }
                    }
                    continue
                }
                connections += client
                launch(dispatcher) {
                    try {
                        serve(client)
                    } catch (error: Exception) {
                        if (error !is IOException) {
                            AgentLog.d("Bridge") { "connection_error ${error.message}" }
                        }
                    } finally {
                        connections -= client
                        runCatching { client.close() }
                    }
                }
            }
        }
    }

    fun stop() {
        listening = false
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(connections) {
            connections.forEach { runCatching { it.close() } }
            connections.clear()
        }
        AgentLog.i("Bridge") { "stopped" }
    }

    private suspend fun serve(socket: Socket) {
        val source = DeadlineInputStream(socket)
        val reader = HttpReader(BufferedInputStream(source))
        val output = BufferedOutputStream(socket.getOutputStream())
        // 首次鉴权前只给很短的时间：本机任意应用都能连上来占名额，不能让它们挤掉桌面端。
        var idleTimeoutMs = FIRST_REQUEST_TIMEOUT_MS
        try {
            while (true) {
                source.expectWithin(idleTimeoutMs)
                val head = reader.readHead() ?: return
                source.expectWithin(BODY_TIMEOUT_MS)
                if (!isAuthorized(head)) {
                    reader.discardBody(head.contentLength)
                    writeResponse(output, 401, BridgeProtocol.errorJson("unauthorized", "missing or invalid bearer token"), close = true)
                    return
                }
                idleTimeoutMs = IDLE_TIMEOUT_MS
                val body = if (head.contentLength > 0) {
                    runCatching { JSONObject(String(reader.readBody(head.contentLength), Charsets.UTF_8)) }.getOrElse { error ->
                        if (error is IOException) throw error
                        throw HttpRejection(400, "invalid_json", "body is not a JSON object")
                    }
                } else null

                if (head.method == "OPTIONS") {
                    writeResponse(output, 200, JSONObject().put("ok", true))
                } else if (head.method == "GET" && head.path == "/screen") {
                    streamScreen(socket, output)
                    return
                } else {
                    val response = controller.handle(BridgeController.Request(head.method, head.path, body))
                    writeResponse(output, response.status, response.body)
                }
                if (!head.keepAlive) return
            }
        } catch (rejected: HttpRejection) {
            writeResponse(output, rejected.status, BridgeProtocol.errorJson(rejected.code, rejected.message.orEmpty()), close = true)
        }
    }

    private fun isAuthorized(head: HttpHead): Boolean {
        val token = tokenProvider()
        return matches(head.authorization, "Bearer $token") ||
            // 预览页 <img> 无法加 Authorization 头：仅 GET /screen 接受 ?token= 等价凭据。
            (head.method == "GET" && head.path == "/screen" && matches(head.queryParameter("token"), token))
    }

    /** 本机任意应用都能连上端口反复尝试；比较耗时不能泄露已经猜对的前缀。 */
    private fun matches(candidate: String?, expected: String): Boolean =
        candidate != null && MessageDigest.isEqual(candidate.toByteArray(), expected.toByteArray())

    /** soTimeout 只限制单次读取；逐字节慢发的客户端能一直占住连接，因此按整段请求计时。 */
    private class DeadlineInputStream(private val socket: Socket) : FilterInputStream(socket.getInputStream()) {
        private var deadline = 0L

        fun expectWithin(timeoutMs: Int) {
            deadline = System.nanoTime() + timeoutMs * 1_000_000L
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val remaining = (deadline - System.nanoTime()) / 1_000_000L
            if (remaining <= 0) throw SocketTimeoutException()
            socket.soTimeout = remaining.toInt()
            return super.read(buffer, offset, length)
        }
    }

    /** 流式阶段客户端不再发送数据，读到末尾即已离开。 */
    private fun peerClosed(socket: Socket): Boolean = try {
        socket.soTimeout = 1
        socket.getInputStream().read() < 0
    } catch (_: SocketTimeoutException) {
        false
    }

    /** MJPEG 流：客户端断开或桥停止时返回。预览暂停期间不产帧，连接保持。 */
    private suspend fun streamScreen(socket: Socket, output: BufferedOutputStream) {
        try {
            val header = ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
            output.write(header)
            output.flush()
            while (true) {
                val frame = controller.capturePreviewFrame(PREVIEW_JPEG_QUALITY, PREVIEW_MAX_WIDTH)
                if (frame != null) {
                    output.write("--$BOUNDARY\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n".toByteArray(Charsets.UTF_8))
                    output.write(frame)
                    output.write("\r\n".toByteArray(Charsets.UTF_8))
                    output.flush()
                } else if (peerClosed(socket)) {
                    // 不出帧就没有写失败可以暴露断开；桌面端会不断重连，漏掉的连接很快占满名额。
                    return
                }
                // 暂停、限频或服务断开时本帧跳过；连接保持，不发明文注释避免污染严格解析器。
                delay(FRAME_INTERVAL_MS)
            }
        } catch (_: Exception) {
            // 客户端断开或桥停止：读写失败即结束流。
        }
    }

    private fun writeResponse(output: BufferedOutputStream, status: Int, body: JSONObject, close: Boolean = false) {
        val payload = body.toString().toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"
            409 -> "Conflict"; 410 -> "Gone"; 413 -> "Payload Too Large"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"; 501 -> "Not Implemented"; 503 -> "Service Unavailable"; else -> "OK"
        }
        output.write(("HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Headers: Authorization, Content-Type\r\n" +
            (if (close) "Connection: close\r\n" else "") +
            "Content-Length: ${payload.size}\r\n\r\n").toByteArray(Charsets.UTF_8))
        output.write(payload)
        output.flush()
    }

    companion object {
        private const val FIRST_REQUEST_TIMEOUT_MS = 5_000
        private const val IDLE_TIMEOUT_MS = 30_000
        private const val BODY_TIMEOUT_MS = 10_000
        private const val ACCEPT_RETRY_DELAY_MS = 200L
        // 桌面端常驻一条控制连接和一条画面流，其余留给重连与预览页。
        private const val MAX_CONNECTIONS = 16
        private const val BOUNDARY = "mobileagent"
        private const val FRAME_INTERVAL_MS = 400L
        private const val PREVIEW_JPEG_QUALITY = 70
        private const val PREVIEW_MAX_WIDTH = 480
    }
}
