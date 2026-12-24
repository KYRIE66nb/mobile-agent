package xyz.chouxuewei.mobile_agent.device.bridge

import java.io.EOFException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeHttpTest {
    @Test fun parsesConsecutiveKeepAliveRequests() {
        val reader = reader("POST /action HTTP/1.1\r\nAuthorization: Bearer t\r\nContent-Length: 5\r\n\r\nhello" +
            "GET /health?x=1 HTTP/1.1\r\n\r\n")
        val first = reader.readHead()!!
        assertEquals("POST", first.method)
        assertEquals("/action", first.path)
        assertEquals("Bearer t", first.authorization)
        assertEquals("hello", String(reader.readBody(first.contentLength)))
        val second = reader.readHead()!!
        assertEquals("/health", second.path)
        assertEquals(0, second.contentLength)
        assertNull(reader.readHead())
    }

    @Test fun rejectedBodyIsConsumedSoTheNextRequestStaysAligned() {
        val reader = reader("POST /a HTTP/1.1\r\nContent-Length: 5\r\n\r\nhelloGET /b HTTP/1.1\r\n\r\n")
        reader.discardBody(reader.readHead()!!.contentLength)
        assertEquals("/b", reader.readHead()!!.path)
    }

    @Test fun connectionReuseFollowsTheProtocolVersion() {
        assertTrue(head("GET / HTTP/1.1\r\n\r\n").keepAlive)
        assertFalse(head("GET / HTTP/1.1\r\nConnection: Close\r\n\r\n").keepAlive)
        assertFalse(head("GET / HTTP/1.0\r\n\r\n").keepAlive)
        assertTrue(head("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n").keepAlive)
    }

    @Test fun invalidLengthsAndChunkedBodiesAreRejected() {
        assertEquals(400, rejection("POST / HTTP/1.1\r\nContent-Length: -1\r\n\r\n"))
        assertEquals(400, rejection("POST / HTTP/1.1\r\nContent-Length: abc\r\n\r\n"))
        assertEquals(413, rejection("POST / HTTP/1.1\r\nContent-Length: 1048577\r\n\r\n"))
        assertEquals(413, rejection("POST / HTTP/1.1\r\nContent-Length: 99999999999\r\n\r\n"))
        assertEquals(400, rejection("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n"))
    }

    @Test fun oversizedHeadersAreRejectedInsteadOfSplitIntoNewLines() {
        // 旧实现截断到 8192 后把剩余部分当成下一行，可借此伪造头部。
        assertEquals(431, rejection("GET / HTTP/1.1\r\nX: ${"a".repeat(9_000)}\r\n\r\n"))
        assertEquals(431, rejection("GET / HTTP/1.1\r\n" + (0..64).joinToString("") { "h$it: v\r\n" } + "\r\n"))
        assertEquals(400, rejection("nonsense\r\n\r\n"))
    }

    @Test fun malformedTokenEncodingCountsAsMissing() {
        assertEquals("a b", head("GET /screen?token=a%20b HTTP/1.1\r\n\r\n").queryParameter("token"))
        assertNull(head("GET /screen?token=%zz HTTP/1.1\r\n\r\n").queryParameter("token"))
        assertNull(head("GET /screen?xtoken=1 HTTP/1.1\r\n\r\n").queryParameter("token"))
    }

    @Test fun truncatedRequestIsAnErrorRatherThanAnEmptyBody() {
        assertThrows(EOFException::class.java) { reader("GET / HTT").readHead() }
        assertThrows(EOFException::class.java) { reader("abc").readBody(5) }
    }

    private fun reader(text: String) = HttpReader(text.toByteArray().inputStream())
    private fun head(text: String) = reader(text).readHead()!!
    private fun rejection(text: String): Int =
        assertThrows(HttpRejection::class.java) { reader(text).readHead() }.status
}
