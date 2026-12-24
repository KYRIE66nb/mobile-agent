package xyz.chouxuewei.mobile_agent.tools

import org.junit.Assert.assertThrows
import org.junit.Test

class ShellCommandPolicyTest {
    @Test fun `allow-listed commands pass with their arguments`() {
        for (command in listOf("pm list packages", "cat /proc/meminfo", "dumpsys\tbattery", "id")) {
            requireAllowedShellCommand(command)
        }
    }

    @Test fun `a path that merely starts with an allowed name is rejected`() {
        for (command in listOf("cat/../sh /sdcard/x", "ls/", "/system/bin/pm list", "./cat x", "rm -rf /sdcard", "")) {
            assertThrows(command, IllegalArgumentException::class.java) { requireAllowedShellCommand(command) }
        }
    }

    @Test fun `chaining and substitution are rejected`() {
        for (command in listOf("id; rm x", "id | sh", "id && rm x", "cat `id`", "cat $(id)", "cat \${HOME}", "id > /sdcard/x", "id\nrm x")) {
            assertThrows(command, IllegalArgumentException::class.java) { requireAllowedShellCommand(command) }
        }
    }
}
