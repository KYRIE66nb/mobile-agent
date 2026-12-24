package xyz.chouxuewei.mobile_agent.device.accessibility

import android.accessibilityservice.AccessibilityService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import xyz.chouxuewei.mobile_agent.core.TextInputMode

class AccessibilityInputTest {
    @Test fun appendIgnoresThePlaceholderHint() {
        assertEquals("你好", resultingInputText("搜索", showingHint = true, password = false, text = "你好", mode = TextInputMode.APPEND))
        assertEquals("ab", resultingInputText("a", showingHint = false, password = false, text = "b", mode = TextInputMode.APPEND))
        assertEquals("b", resultingInputText("a", showingHint = false, password = false, text = "b", mode = TextInputMode.REPLACE))
    }

    @Test fun appendingToAMaskedPasswordIsRefusedInsteadOfCorruptingIt() {
        assertThrows(IllegalArgumentException::class.java) {
            resultingInputText("••••", showingHint = false, password = true, text = "x", mode = TextInputMode.APPEND)
        }
        assertEquals("x", resultingInputText("••••", showingHint = false, password = true, text = "x", mode = TextInputMode.REPLACE))
        assertEquals("x", resultingInputText("", showingHint = false, password = true, text = "x", mode = TextInputMode.APPEND))
    }

    @Test fun rateLimitedScreenshotIsRetriedButOtherErrorsAreNot() = runBlocking {
        var calls = 0
        val value = retryRateLimitedScreenshot {
            calls++
            if (calls < 3) throw AccessibilityScreenshotException(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
            "frame"
        }
        assertEquals("frame", value)
        assertEquals(3, calls)

        calls = 0
        assertThrows(AccessibilityScreenshotException::class.java) {
            runBlocking {
                retryRateLimitedScreenshot {
                    calls++
                    throw AccessibilityScreenshotException(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS)
                }
            }
        }
        assertEquals(1, calls)
    }
}
