package xyz.chouxuewei.mobile_agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.Action
import xyz.chouxuewei.mobile_agent.core.ActionResult
import xyz.chouxuewei.mobile_agent.core.DeviceKey
import xyz.chouxuewei.mobile_agent.core.NodeBounds
import xyz.chouxuewei.mobile_agent.core.Viewport

class DisplayGeometryTest {
    private val portrait = DisplayGeometry(1080, 2400, 0)

    @Test fun coordinatesFromBeforeARotationAreRejected() {
        val result = staleCoordinates(Action.Tap(900, 2300), portrait) { DisplayGeometry(2400, 1080, 1) }
        assertTrue(result is ActionResult.ObservationMismatch)
        // 上下颠倒时宽高不变，同一坐标同样指向别的控件。
        assertTrue(staleCoordinates(Action.Tap(1, 1), portrait) { portrait.copy(rotation = 2) } is ActionResult.ObservationMismatch)
    }

    @Test fun unchangedDisplayAndActionsWithoutCoordinatesPass() {
        assertNull(staleCoordinates(Action.Tap(1, 1), portrait) { portrait })
        assertNull(staleCoordinates(Action.PressKey(DeviceKey.BACK), portrait) { error("不需要查询显示") })
    }

    @Test fun landscapeAppInPortraitFrameMapsThroughTheLetterbox() {
        // 1920x1080 的内容缩放到 1080 宽，高 607，居中放在 1920 高的画面里。
        val mapper = LetterboxMapper(frame = Viewport(1080, 1920), display = Viewport(1920, 1080))
        assertEquals(NodeBounds(0, 656, 1080, 1263), mapper.toFrame(NodeBounds(0, 0, 1920, 1080)))
        val point = mapper.toDisplay(MappedPoint(540, 960))
        assertEquals(960.0, point.x.toDouble(), 2.0)
        assertEquals(540.0, point.y.toDouble(), 3.0)
        assertThrows(IllegalArgumentException::class.java) { mapper.toDisplay(MappedPoint(540, 100)) }
    }

    @Test fun nodeCenterInTheScreenshotMapsBackInsideTheNode() {
        val mapper = LetterboxMapper(frame = Viewport(1080, 1920), display = Viewport(1920, 1080))
        val node = NodeBounds(1700, 40, 1900, 140)
        val shown = mapper.toFrame(node)
        val target = mapper.toDisplay(MappedPoint((shown.left + shown.right) / 2, (shown.top + shown.bottom) / 2))
        assertTrue(target.x in node.left until node.right && target.y in node.top until node.bottom)
    }

    @Test fun sameOrientationIsIdentity() {
        val mapper = LetterboxMapper(frame = Viewport(1080, 1920), display = Viewport(1080, 1920))
        assertEquals(MappedPoint(33, 1919), mapper.toDisplay(MappedPoint(33, 1919)))
        assertEquals(NodeBounds(1, 2, 3, 4), mapper.toFrame(NodeBounds(1, 2, 3, 4)))
    }
}
