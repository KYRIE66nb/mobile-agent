package xyz.chouxuewei.mobile_agent.device.root

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** screencap 不带 -p 时输出的原始帧：宽、高、像素格式（各 4 字节小端），新系统再加 4 字节色彩空间，然后是紧密排列的像素。 */
internal class RawScreencap(val width: Int, val height: Int, val pixels: ByteBuffer) {
    companion object {
        private const val HEADER_BYTES = 12
        private const val MAX_EDGE = 16_384
        // HAL_PIXEL_FORMAT_RGBA_8888 与 RGBX_8888，内存布局都和 Bitmap.ARGB_8888 一致。
        private val SUPPORTED_FORMATS = setOf(1, 2)

        fun readHeader(input: InputStream): ByteArray? {
            val header = ByteArray(HEADER_BYTES)
            return header.takeIf { input.readFully(it) == HEADER_BYTES }
        }

        fun isSupported(header: ByteArray): Boolean {
            val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            return fields.getInt(0) in 1..MAX_EDGE && fields.getInt(4) in 1..MAX_EDGE &&
                fields.getInt(8) in SUPPORTED_FORMATS
        }

        /** header 已由 [isSupported] 确认；像素不完整时返回 null，不能把半张图当成当前界面。 */
        fun read(header: ByteArray, input: InputStream): RawScreencap? {
            val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val width = fields.getInt(0)
            val height = fields.getInt(4)
            val size = width * height * 4
            // 多读 4 字节用于判断是否带色彩空间字段，不必按系统版本猜测头部长度。
            val data = ByteArray(size + 4)
            val offset = input.readFully(data) - size
            if (offset != 0 && offset != 4) return null
            return RawScreencap(width, height, ByteBuffer.wrap(data, offset, size))
        }

        private fun InputStream.readFully(target: ByteArray): Int {
            var count = 0
            while (count < target.size) {
                val read = read(target, count, target.size - count)
                if (read < 0) break
                count += read
            }
            return count
        }
    }
}
