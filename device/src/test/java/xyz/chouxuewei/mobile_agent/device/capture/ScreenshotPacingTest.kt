package xyz.chouxuewei.mobile_agent.device.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotPacingTest {
    @Test fun `next request clears the system limit without wasting a retry round`() {
        for (captureCost in listOf(0L, 40L, 90L, 332L)) {
            val interval = captureCost + screenshotDelayMs(captureCost)
            assertTrue("$interval", interval in 334..400)
        }
    }

    @Test fun `slow capture is followed immediately`() {
        assertEquals(0L, screenshotDelayMs(900))
    }
}
