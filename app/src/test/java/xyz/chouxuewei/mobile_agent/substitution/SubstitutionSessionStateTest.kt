package xyz.chouxuewei.mobile_agent.substitution

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.substitution.LaunchEvent
import xyz.chouxuewei.mobile_agent.core.substitution.TimerServiceState

class SubstitutionSessionStateTest {
    private val coordinator = SubstitutionTimerCoordinator

    @After fun reset() { coordinator.transition(LaunchEvent.Stop) }

    @Test fun `session can monitor again after a failed start`() {
        coordinator.transition(LaunchEvent.Failed("boom"))
        coordinator.transition(LaunchEvent.AppOpened)
        assertEquals(TimerServiceState.NEEDS_PERMISSION, coordinator.state.value)
        coordinator.transition(LaunchEvent.PermissionGranted)
        coordinator.transition(LaunchEvent.Calibrated)
        assertEquals(TimerServiceState.MONITORING, coordinator.transition(LaunchEvent.GameForeground))
    }

    @Test fun `losing an uncalibrated session asks for consent again`() {
        coordinator.transition(LaunchEvent.AppOpened)
        coordinator.transition(LaunchEvent.PermissionGranted)
        assertEquals(TimerServiceState.NEEDS_CALIBRATION, coordinator.state.value)
        coordinator.transition(LaunchEvent.SessionLost)
        assertEquals(TimerServiceState.NEEDS_PERMISSION, coordinator.state.value)
    }

    @Test fun `usage query only reads the increment and survives clock changes`() {
        val now = 10_000_000L
        assertEquals(now - 120_000, usageQueryStart(now, null))
        assertEquals(now - 10_900, usageQueryStart(now, now - 900))
        // 休眠半小时醒来要补查整段，否则漏掉期间的切换
        assertEquals(now - 1_810_000, usageQueryStart(now, now - 1_800_000))
        // 墙钟被调回一小时：不能拿未来时刻当起点
        assertEquals(now - 120_000, usageQueryStart(now, now + 3_600_000))
    }
}
