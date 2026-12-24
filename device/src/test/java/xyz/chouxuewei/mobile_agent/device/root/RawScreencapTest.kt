package xyz.chouxuewei.mobile_agent.device.root

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RawScreencapTest {
    private val pixels = ByteArray(2 * 3 * 4) { it.toByte() }

    @Test fun readsFramesWithAndWithoutColorSpaceField() {
        for (extra in listOf(emptyList(), listOf(1))) {
            val frame = parse(stream(listOf(2, 3, 1) + extra, pixels))!!
            assertEquals(2, frame.width)
            assertEquals(3, frame.height)
            assertArrayEquals(pixels, ByteArray(frame.pixels.remaining()).also(frame.pixels::get))
        }
    }

    @Test fun truncatedFrameIsRejectedInsteadOfShownAsTheCurrentScreen() {
        assertNull(parse(stream(listOf(2, 3, 1), pixels.copyOf(pixels.size - 1))))
        assertNull(RawScreencap.readHeader(ByteArrayInputStream(ByteArray(5))))
    }

    @Test fun otherPixelFormatsAndImplausibleSizesFallBackToPng() {
        assertFalse(RawScreencap.isSupported(header(listOf(2, 3, 4))))
        assertFalse(RawScreencap.isSupported(header(listOf(0, 3, 1))))
        assertFalse(RawScreencap.isSupported(header(listOf(2, 1_000_000, 1))))
    }

    private fun parse(input: ByteArrayInputStream): RawScreencap? {
        val header = RawScreencap.readHeader(input)!!
        assertEquals(true, RawScreencap.isSupported(header))
        return RawScreencap.read(header, input)
    }

    private fun stream(fields: List<Int>, body: ByteArray) = ByteArrayInputStream(header(fields) + body)

    private fun header(fields: List<Int>): ByteArray = ByteBuffer.allocate(fields.size * 4)
        .order(ByteOrder.LITTLE_ENDIAN).apply { fields.forEach(::putInt) }.array()
}
