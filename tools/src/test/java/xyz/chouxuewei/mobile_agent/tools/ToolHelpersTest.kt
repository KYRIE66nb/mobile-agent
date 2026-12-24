package xyz.chouxuewei.mobile_agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolHelpersTest {
    @Test fun `name query does not match every phone number`() {
        assertTrue(matchesPhoneContact("张三", "张三丰", "138 0000 0000"))
        assertFalse(matchesPhoneContact("张三", "李四", "138 0000 0000"))
        assertFalse(matchesPhoneContact("张3", "李四", "138 0000 0000"))
    }

    @Test fun `number query ignores formatting`() {
        assertTrue(matchesPhoneContact("138-0000", "李四", "+86 138 0000 1234"))
        assertFalse(matchesPhoneContact("139", "李四", "138 0000 1234"))
        assertFalse(matchesPhoneContact("+", "李四", "+86 138"))
        assertTrue(matchesPhoneContact("", "李四", "138"))
    }

    @Test fun `pdf lines wrap by measured width`() {
        // 中文按 2 个单位、拉丁字母按 1 个单位计宽，一行 4 个单位。
        fun wrap(line: String) = wrapLine(line) { start ->
            var width = 0
            line.substring(start).takeWhile { width += if (it.code > 127) 2 else 1; width <= 4 }.length
        }
        assertEquals(listOf("中文", "很长", "ab"), wrap("中文很长ab"))
        assertEquals(listOf("abcd", "e"), wrap("abcde"))
        assertEquals(listOf(""), wrap(""))
        assertEquals(listOf("a", "b"), wrapLine("ab") { 0 })
    }

    @Test fun `bounded read refuses instead of truncating`() {
        assertEquals(5, ByteArray(5).inputStream().readAtMost(5)!!.size)
        assertNull(ByteArray(6).inputStream().readAtMost(5))
    }

    @Test fun `text files exported as gbk are readable`() {
        val gb = java.nio.charset.Charset.forName("GB18030")
        fun read(bytes: ByteArray) = bytes.inputStream().textReader().use { it.readText() }
        assertEquals("姓名,金额\n张三,10", read("姓名,金额\n张三,10".toByteArray(gb)))
        assertEquals("姓名", read("姓名".toByteArray()))
        assertEquals("姓名", read(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "姓名".toByteArray()))
        assertEquals("姓名", read(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "姓名".toByteArray(Charsets.UTF_16LE)))
        // 探测窗口恰好切在一个汉字中间时，不能误判为别的编码。
        val long = "a" + "汉".repeat(60_000)
        assertEquals(long, read(long.toByteArray()))
        assertEquals("", read(ByteArray(0)))
    }

    @Test fun `only missing root access asks for root access`() {
        assertTrue(toolErrorSummary("请先授予 Root 权限").contains("授予 Root 权限"))
        assertFalse(toolErrorSummary("命令没有结束；如果手机上正显示 Root 或 Shizuku 授权弹窗，请先处理再重试").contains("通用设置"))
        assertFalse(toolErrorSummary("Root Shell 已断开，命令没有完整执行").contains("通用设置"))
    }

    @Test fun `running out of memory fails only this call`() {
        assertTrue(toolResult { throw OutOfMemoryError() }.isError)
    }
}
