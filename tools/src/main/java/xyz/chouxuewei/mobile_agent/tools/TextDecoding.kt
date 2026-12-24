package xyz.chouxuewei.mobile_agent.tools

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.Reader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset

private const val SNIFF_BYTES = 64 * 1024

/**
 * 国内软件导出的 txt/csv 和部分网页是 GBK 编码；一律按 UTF-8 读取会静默变成乱码，模型也无从察觉。
 * 只有开头不是合法 UTF-8、又完全符合 GB18030 时才改用后者，个别坏字节不会让整份 UTF-8 文件换编码。
 */
internal fun InputStream.textReader(): Reader {
    val input = BufferedInputStream(this, SNIFF_BYTES)
    input.mark(SNIFF_BYTES)
    val head = ByteArray(SNIFF_BYTES)
    var size = 0
    while (size < head.size) {
        val count = input.read(head, size, head.size - size)
        if (count < 0) break
        size += count
    }
    input.reset()
    fun startsWith(vararg bom: Int) = size >= bom.size && bom.indices.all { head[it] == bom[it].toByte() }
    // 结尾可能截断在一个字符中间，因此不能按“输入已结束”校验。
    fun valid(charset: Charset) = !charset.newDecoder()
        .decode(ByteBuffer.wrap(head, 0, size), CharBuffer.allocate(size + 1), false).isError
    return when {
        startsWith(0xFF, 0xFE) || startsWith(0xFE, 0xFF) -> input.reader(Charsets.UTF_16)
        startsWith(0xEF, 0xBB, 0xBF) -> input.also { it.skip(3) }.reader(Charsets.UTF_8)
        valid(Charsets.UTF_8) -> input.reader(Charsets.UTF_8)
        else -> Charset.forName("GB18030").let { input.reader(if (valid(it)) it else Charsets.UTF_8) }
    }
}
