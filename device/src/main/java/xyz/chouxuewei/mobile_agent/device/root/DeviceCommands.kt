package xyz.chouxuewei.mobile_agent.device.root

import android.os.Build
import xyz.chouxuewei.mobile_agent.core.localizedText
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Process.waitFor(timeout) 从 Android 8 才有；更早的系统只能轮询退出码，否则 NoSuchMethodError 会打死 Root 进程。 */
internal fun Process.waitForCompat(timeoutMs: Long): Boolean {
    if (Build.VERSION.SDK_INT >= 26) return waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        try {
            exitValue()
            return true
        } catch (_: IllegalThreadStateException) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(20)
        }
    }
}

/** 只保留前 limit 个字符，但必须读到流结束：提前停读会让子进程写满管道后一直阻塞到超时。 */
internal fun InputStream.readTextBounded(limit: Int): String = bufferedReader().use { reader ->
    val kept = StringBuilder(minOf(limit, 8_192))
    val buffer = CharArray(8_192)
    while (true) {
        val count = reader.read(buffer)
        if (count < 0) break
        kept.append(buffer, 0, minOf(count, limit - kept.length))
    }
    kept.toString()
}

internal object DeviceCommands {
    /**
     * ProcessBuilder 使用独立参数，不把包名、文字或坐标拼成 shell 脚本。
     * am、input 等命令失败时仍可能返回 0，需要检查输出；dumpsys 的内容来自其他应用
     * （例如标题为 “Application Error: …” 的崩溃弹窗），不能拿来判断命令本身的成败。
     */
    fun run(vararg arguments: String, checkOutput: Boolean = true): String {
        val process = ProcessBuilder(*arguments).redirectErrorStream(true).start()
        val reader = Executors.newSingleThreadExecutor()
        val output = reader.submit<String> {
            process.inputStream.bufferedReader().use { it.readText() }
        }
        try {
            check(process.waitForCompat(10_000)) { localizedText("设备命令超时：${arguments.first()}", "Device command timed out: ${arguments.first()}") }
            val text = output.get(2, TimeUnit.SECONDS)
            check(process.exitValue() == 0 &&
                (!checkOutput || (!text.contains("Error:") && !text.contains("Exception")))) {
                text.take(1000).ifBlank { localizedText("设备命令失败：${process.exitValue()}", "Device command failed: ${process.exitValue()}") }
            }
            return text
        } finally {
            process.destroy()
            output.cancel(true)
            reader.shutdownNow()
        }
    }

    /** input 从 Android 10 才接受 -d；更早的系统只有主屏，带上它会让每次点击和按键都失败。 */
    fun inputCommand(sdk: Int, displayId: Int, vararg action: String): Array<String> =
        if (sdk >= 29) arrayOf("/system/bin/input", "-d", displayId.toString(), *action)
        else arrayOf("/system/bin/input", *action)

    /** am start 从 Android 8 才接受 --display。 */
    fun startCommand(sdk: Int, displayId: Int, component: String): Array<String> =
        if (sdk >= 26) arrayOf("/system/bin/am", "start", "-W", "--display", displayId.toString(), "-n", component)
        else arrayOf("/system/bin/am", "start", "-W", "-n", component)

    // 仅解析任务的显示归属，不返回其他应用的页面内容给界面。
    fun packageDisplays(dump: String, packageName: String): Set<Int> {
        check(Regex("(?m)^\\s*Display #0").containsMatchIn(dump)) { localizedText("无法识别任务显示归属，停止启动应用", "Could not determine the task display; app launch stopped.") }
        var display: Int? = null
        val result = mutableSetOf<Int>()
        val activity = Regex("\\b${Regex.escape(packageName)}/")
        for (line in dump.lineSequence()) {
            // Display 列表之后会再次汇总 Resumed Activity；该摘要没有 displayId，不能沿用上一个虚拟屏编号。
            if (line.trimStart().startsWith("Resumed activities in task display areas")) break
            TASK_DISPLAY.find(line)?.let { display = it.groupValues[1].toInt() }
            if (line.contains("ActivityRecord{") && activity.containsMatchIn(line)) {
                display?.let(result::add)
            }
        }
        return result
    }

    /** WindowManager 的逐显示段用于确认刚启动的可见窗口最终落在哪块屏。 */
    fun packageWindowDisplays(dump: String, packageName: String): Set<Int> {
        // RootService 在 HyperOS 上只会看到自己拥有的虚拟屏，因此这里只要求存在可识别的显示段。
        check(Regex("(?m)^\\s*Display: mDisplayId=\\d+\\b").containsMatchIn(dump)) {
            localizedText("无法识别窗口显示归属，停止启动应用", "Could not determine the window display; app launch stopped.")
        }
        var display: Int? = null
        val result = mutableSetOf<Int>()
        // 前后都要断开：com.foo 不能被 com.foo.helper 或 org.com.foo 的窗口冒充。
        val owner = Regex("(?<![\\w.])${Regex.escape(packageName)}(?![\\w.])")
        for (line in dump.lineSequence()) {
            WINDOW_DISPLAY.find(line)?.let { display = it.groupValues[1].toInt() }
            if (owner.containsMatchIn(line)) display?.let(result::add)
        }
        return result
    }

    fun browserDisplays(dump: String): Set<Int> = packageDisplays(dump, "com.android.browser")

    private val TASK_DISPLAY = Regex("^\\s*Display #(\\d+)")
    private val WINDOW_DISPLAY = Regex("^\\s*Display: mDisplayId=(\\d+)\\b")
}

/**
 * 作为 libsu 的输出列表使用：命令输出没有上限，而 libsu 会逐行全部留在内存里。
 * 超出的行直接丢弃，libsu 仍会把输出读完，命令不会因为管道写满而卡住。
 */
internal class BoundedLines(private val limit: Int) : java.util.AbstractList<String>() {
    private val lines = ArrayList<String>()
    private var length = 0

    override val size: Int get() = lines.size
    override fun get(index: Int): String = lines[index]

    override fun add(element: String): Boolean {
        val room = limit - length
        if (room <= 0) return false
        lines += element.take(room)
        // 换行也计入长度，否则大量空行仍能无限增长。
        length += minOf(element.length, room) + 1
        return true
    }

    fun text(): String = lines.joinToString("\n")
}
