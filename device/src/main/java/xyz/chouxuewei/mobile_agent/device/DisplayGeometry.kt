package xyz.chouxuewei.mobile_agent.device

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import xyz.chouxuewei.mobile_agent.core.Action
import xyz.chouxuewei.mobile_agent.core.ActionResult
import xyz.chouxuewei.mobile_agent.core.NodeBounds
import xyz.chouxuewei.mobile_agent.core.Viewport
import xyz.chouxuewei.mobile_agent.core.localizedText

/** 目标显示当前的逻辑尺寸与方向，也就是节点边界和触摸注入使用的坐标系。 */
internal data class DisplayGeometry(val width: Int, val height: Int, val rotation: Int) {
    val viewport get() = Viewport(width, height)
}

internal fun Context.displayGeometry(displayId: Int): DisplayGeometry? {
    val display = getSystemService(DisplayManager::class.java)?.getDisplay(displayId) ?: return null
    val size = Point()
    @Suppress("DEPRECATION")
    display.getRealSize(size)
    return if (size.x > 0 && size.y > 0) DisplayGeometry(size.x, size.y, display.rotation) else null
}

/** 识别之后屏幕旋转、折叠或切换分辨率，旧坐标会落到别的控件上；节点动作按引用重新查找，不受影响。 */
internal fun staleCoordinates(
    action: Action,
    observed: DisplayGeometry?,
    current: () -> DisplayGeometry?,
): ActionResult? {
    val usesCoordinates = action is Action.Tap || action is Action.LongPress ||
        action is Action.Swipe || action is Action.MultiStrokeGesture
    if (!usesCoordinates || observed == current()) return null
    return ActionResult.ObservationMismatch(
        localizedText("屏幕方向或尺寸已变化，请重新识别界面后执行", "The screen orientation or size changed. Inspect the screen again before acting."),
    )
}

/**
 * 虚拟屏画面固定为 Surface 尺寸。应用请求横屏时系统只旋转逻辑显示，再把内容等比缩放、居中放进画面，
 * 因此截图坐标与节点、触摸坐标不再相同。计算方式与 LogicalDisplay 的 letterbox 规则一致。
 */
internal class LetterboxMapper(frame: Viewport, private val display: Viewport) {
    private val content: NodeBounds = run {
        val letterbox = frame.width.toLong() * display.height < frame.height.toLong() * display.width
        val width = if (letterbox) frame.width else display.width * frame.height / display.height
        val height = if (letterbox) display.height * frame.width / display.width else frame.height
        val left = (frame.width - width) / 2
        val top = (frame.height - height) / 2
        NodeBounds(left, top, left + width, top + height)
    }

    fun toDisplay(point: MappedPoint): MappedPoint {
        require(point.x in content.left until content.right && point.y in content.top until content.bottom) {
            localizedText("坐标落在画面黑边，不属于应用内容", "The coordinates fall in the letterbox area, outside the app content.")
        }
        return CoordinateMapper.map(
            point.x - content.left, point.y - content.top,
            Viewport(content.right - content.left, content.bottom - content.top), display, 0,
        )
    }

    fun toFrame(bounds: NodeBounds): NodeBounds {
        fun x(value: Int) = content.left + value * (content.right - content.left) / display.width
        fun y(value: Int) = content.top + value * (content.bottom - content.top) / display.height
        return NodeBounds(x(bounds.left), y(bounds.top), x(bounds.right), y(bounds.bottom))
    }
}
