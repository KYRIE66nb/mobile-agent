package xyz.chouxuewei.mobile_agent.device.bridge

import java.io.EOFException
import java.io.InputStream
import java.net.URLDecoder

/** 请求不符合本服务接受的 HTTP 子集；携带要返回的状态码，返回后关闭连接。 */
internal class HttpRejection(val status: Int, val code: String, message: String) : Exception(message)

/** 请求行与头部。正文长度在这里校验，但要等鉴权通过后才分配和读取。 */
internal class HttpHead(
    val method: String,
    target: String,
    private val version: String,
    private val headers: Map<String, String>,
) {
    val path: String = target.substringBefore('?')
    private val query: String = target.substringAfter('?', "")
    val authorization: String? get() = headers["authorization"]
    private val connection: String? get() = headers["connection"]?.lowercase()
    private val requestsKeepAlive: Boolean get() = connection == "keep-alive"
    /** HTTP/1.1 默认复用连接，除非客户端要求关闭；1.0 则相反。 */
    val keepAlive: Boolean get() = if (version == "HTTP/1.0") requestsKeepAlive else connection != "close"

    val contentLength: Int = run {
        // 忽略分块编码会把正文当成下一条请求解析，必须明确拒绝。
        if ("transfer-encoding" in headers) throw HttpRejection(400, "bad_request", "transfer-encoding is not supported")
        val raw = headers["content-length"] ?: return@run 0
        val length = raw.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw HttpRejection(400, "bad_request", "invalid content-length")
        if (length > MAX_BODY_BYTES) throw HttpRejection(413, "payload_too_large", "body exceeds 1MB")
        length.toInt()
    }

    fun queryParameter(name: String): String? = query.split('&').firstOrNull { it.startsWith("$name=") }
        ?.removePrefix("$name=")
        // 编码错误的参数按缺失处理，而不是中断连接。
        ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }

    private companion object {
        const val MAX_BODY_BYTES = 1_048_576
    }
}

/** 所有输入都来自本机任意进程，因此行长、头部数量和正文长度都有上限。 */
internal class HttpReader(private val input: InputStream) {
    /** 返回 null 表示对端在两次请求之间正常关闭。 */
    fun readHead(): HttpHead? {
        var requestLine: String
        do requestLine = readLine() ?: return null while (requestLine.isBlank())
        val parts = requestLine.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) {
            throw HttpRejection(400, "bad_request", "malformed request line")
        }
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine() ?: throw EOFException()
            if (line.isEmpty()) break
            if (headers.size >= MAX_HEADERS) throw HttpRejection(431, "headers_too_large", "too many headers")
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        return HttpHead(parts[0].uppercase(), parts[1], parts[2], headers)
    }

    fun readBody(length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(bytes, offset, length - offset)
            if (read < 0) throw EOFException()
            offset += read
        }
        return bytes
    }

    /** 未通过鉴权的正文读完即丢，不解析也不分配；留在缓冲区里会让对端收到连接重置而看不到 401。 */
    fun discardBody(length: Int) {
        val buffer = ByteArray(minOf(length, 8_192))
        var remaining = length
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) return
            remaining -= read
        }
    }

    private fun readLine(): String? {
        val builder = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return if (builder.isEmpty()) null else throw EOFException()
            if (value == '\n'.code) return builder.toString()
            // 截断后继续解析会把剩余部分当成新的一行头部。
            if (builder.length >= MAX_LINE_CHARS) throw HttpRejection(431, "headers_too_large", "header line is too long")
            if (value != '\r'.code) builder.append(value.toChar())
        }
    }

    private companion object {
        const val MAX_HEADERS = 64
        const val MAX_LINE_CHARS = 8_192
    }
}
