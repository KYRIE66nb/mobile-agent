package xyz.chouxuewei.mobile_agent.substitution

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.substitution.SideTimer
import xyz.chouxuewei.mobile_agent.core.substitution.TimerSide

class OverlayPlacementTest {

    @Test fun `offscreen position is pulled back fully into view`() {
        assertEquals(1080 - 300, clampToScreen(2100, 300, 1080)) // 横屏保存、竖屏显示
        assertEquals(0, clampToScreen(-900, 300, 1080))
        assertEquals(200, clampToScreen(200, 300, 1080))
        assertEquals(0, clampToScreen(50, 1200, 1080))
    }

    @Test fun `alternative deadline stays visible after the main one expires`() {
        val timer = SideTimer(TimerSide.ENEMY, active = true, endAtMs = 15_000, altEndAtMs = 20_000)
        assertEquals("敌方 5.0s? (备选 10.0s)", timerText("敌方", timer, 10_000))
        assertEquals("敌方 备选 4.0s?", timerText("敌方", timer, 16_000))
        assertEquals("敌方 推测已恢复", timerText("敌方", timer, 20_000))
    }

    @Test fun `bounds map onto a scaled frame`() {
        val bounds = OverlayBounds(240, 108, 480, 216, screenW = 2400, screenH = 1080)
        assertArrayEquals(intArrayOf(120, 54, 240, 108), bounds.inFrame(1200, 540))
    }

    @Test fun `mapping is refused while orientations disagree`() {
        val bounds = OverlayBounds(0, 0, 100, 100, screenW = 1080, screenH = 2400)
        assertNull(bounds.inFrame(2400, 1080))
        assertNull(OverlayBounds(0, 0, 0, 0, 0, 0).inFrame(2400, 1080))
    }
}
