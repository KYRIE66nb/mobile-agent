package xyz.chouxuewei.mobile_agent.device.accessibility

import java.security.MessageDigest
import xyz.chouxuewei.mobile_agent.core.NodeRef

/**
 * 节点引用只携带稳定身份指纹，不保存 AccessibilityNodeInfo。
 * 编辑框用平台 ID 或窗口内结构路径维持布局变化前后的身份；其余节点仍绑定窗口与位置。
 */
internal object NodeReference {
    fun create(
        windowId: Int,
        viewId: String?,
        packageName: String?,
        className: String?,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        uniqueId: String? = null,
    ): NodeRef {
        val identity = buildString {
            part(windowId.toString())
            part(viewId)
            part(packageName)
            part(className)
            if (!uniqueId.isNullOrBlank()) {
                part("unique")
                part(uniqueId)
            } else {
                part(left.toString())
                part(top.toString())
                part(right.toString())
                part(bottom.toString())
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        // 引用会随每个节点写进模型上下文；48 位足够区分同屏最多 2000 个节点，重复时执行层也会拒绝。
        val hex = buildString(12) {
            for (index in 0 until 6) {
                val value = digest[index].toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0x0f])
            }
        }
        return NodeRef("node-v1-$hex")
    }

    private fun StringBuilder.part(value: String?) {
        if (value == null) {
            append("-1:")
        } else {
            append(value.length).append(':').append(value)
        }
        append('|')
    }

    private const val HEX = "0123456789abcdef"
}
