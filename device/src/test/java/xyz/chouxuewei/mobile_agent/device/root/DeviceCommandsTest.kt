package xyz.chouxuewei.mobile_agent.device.root

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCommandsTest {
    @Test fun browserTasksOnAnotherDisplayAreDetectedEvenWhenNotResumed() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{123 visible=false}
                * Hist #0: ActivityRecord{a u0 com.android.browser/.BrowserActivity t80}
            Display #7 (activities from top to bottom):
              topResumedActivity=ActivityRecord{b u0 com.android.browser/.BrowserActivity t81}
        """.trimIndent()
        assertEquals(setOf(0, 7), DeviceCommands.browserDisplays(dump))
    }

    @Test fun unrelatedPackageDoesNotBlockBrowser() {
        assertEquals(emptySet<Int>(), DeviceCommands.browserDisplays("""
            Display #0 (activities from top to bottom):
              topResumedActivity=ActivityRecord{b u0 com.android.browser.fake/.BrowserActivity t81}
        """.trimIndent()))
    }

    @Test fun packageParserCanValidateAnotherFixedTestApp() {
        val dump = """
            Display #0 (activities from top to bottom):
            Display #9 (activities from top to bottom):
              topResumedActivity=ActivityRecord{b u0 com.miui.calculator/.cal.CalculatorActivity t91}
        """.trimIndent()
        assertEquals(setOf(9), DeviceCommands.packageDisplays(dump, "com.miui.calculator"))
    }

    @Test fun resumedSummaryIsNotAssignedToLastVirtualDisplay() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Hist #0: ActivityRecord{a u0 com.miui.calculator/.cal.CalculatorActivity t90}
            Display #20 (activities from top to bottom):
              * Hist #0: ActivityRecord{b u0 com.android.browser/.BrowserActivity t91}
              Resumed activities in task display areas (from top to bottom):
              Resumed: ActivityRecord{a u0 com.miui.calculator/.cal.CalculatorActivity t90}
        """.trimIndent()
        assertEquals(setOf(0), DeviceCommands.packageDisplays(dump, "com.miui.calculator"))
    }

    @Test fun visibleWindowIsAssignedToItsWindowManagerDisplay() {
        val dump = """
            Display: mDisplayId=0 (organized)
              mCurrentFocus=Window{a u0 xyz.chouxuewei.mobile_agent/xyz.chouxuewei.mobile_agent.MainActivity}
            Display: mDisplayId=21
              mCurrentFocus=Window{b u0 com.android.browser/com.android.browser.BrowserActivity}
        """.trimIndent()
        assertEquals(setOf(21), DeviceCommands.packageWindowDisplays(dump, "com.android.browser"))
    }

    @Test fun unrecognizedTaskDumpCannotBeTreatedAsNoConflicts() {
        assertThrows(IllegalStateException::class.java) { DeviceCommands.browserDisplays("Permission denied") }
    }

    @Test fun windowOfSimilarlyNamedPackageIsNotCountedAsTheTarget() {
        val dump = """
            Display: mDisplayId=0 (organized)
              mCurrentFocus=Window{a u0 com.foo.helper/com.foo.helper.MainActivity}
            Display: mDisplayId=21
              mCurrentFocus=Window{b u0 org.com.foo/.MainActivity}
            Display: mDisplayId=22
              mCurrentFocus=Window{c u0 com.foo/com.foo.MainActivity}
        """.trimIndent()
        assertEquals(setOf(22), DeviceCommands.packageWindowDisplays(dump, "com.foo"))
    }

    @Test fun displayArgumentsAreOmittedWhereThePlatformRejectsThem() {
        assertEquals(listOf("/system/bin/input", "tap", "1", "2"), DeviceCommands.inputCommand(28, 0, "tap", "1", "2").toList())
        assertEquals(listOf("/system/bin/input", "-d", "7", "tap", "1", "2"), DeviceCommands.inputCommand(29, 7, "tap", "1", "2").toList())
        assertEquals(false, "--display" in DeviceCommands.startCommand(25, 0, "a/.B"))
        assertEquals(true, "--display" in DeviceCommands.startCommand(26, 0, "a/.B"))
    }

    @Test fun appControlledDumpTextIsNotMistakenForCommandFailure() {
        val title = "Application Error: com.foo"
        assertEquals(title, DeviceCommands.run("/bin/echo", title, checkOutput = false).trim())
        assertThrows(IllegalStateException::class.java) { DeviceCommands.run("/bin/echo", title) }
    }

    // 单元测试中 SDK_INT 为 0，走的正是 Android 7 的轮询分支。
    @Test fun processWaitReportsExitAndTimeoutWithoutTheApi26Overload() {
        assertTrue(ProcessBuilder("/bin/echo").start().waitForCompat(5_000))
        val running = ProcessBuilder("/bin/sleep", "30").start()
        try {
            assertFalse(running.waitForCompat(60))
        } finally {
            running.destroy()
        }
    }

    @Test fun boundedReadKeepsThePrefixButDrainsTheStream() {
        val source = ByteArrayInputStream("x".repeat(100_000).toByteArray())
        assertEquals("x".repeat(10), source.readTextBounded(10))
        assertEquals(0, source.available())
    }

    @Test fun commandOutputLinesStayWithinTheLimit() {
        val lines = BoundedLines(10)
        listOf("abcd", "efgh", "ijkl", "mnop").forEach(lines::add)
        assertEquals("abcd\nefgh", lines.text())
        val blank = BoundedLines(10)
        repeat(1_000) { blank.add("") }
        assertEquals(10, blank.size)
    }
}
