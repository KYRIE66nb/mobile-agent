package xyz.chouxuewei.mobile_agent.device.root

import xyz.chouxuewei.mobile_agent.core.localizedText
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.Surface
import com.topjohnwu.superuser.ipc.RootService
import java.io.File
import java.io.OutputStream
import xyz.chouxuewei.mobile_agent.core.AgentLog
import xyz.chouxuewei.mobile_agent.device.accessibility.AgentAccessibilityService

class RootDeviceService : RootService() {
    private val lock = Any()
    private var display: VirtualDisplay? = null
    private var ownedSurface: Surface? = null
    private var closed = false

    // Binder 入口先验证调用方，再清除继承的调用身份，以 Root 工作进程身份调用系统。
    private fun <T> call(operation: () -> T): T {
        check(Binder.getCallingUid() == applicationInfo.uid) { localizedText("拒绝其他应用调用 Root 接口", "Calls to the Root interface from other apps are denied.") }
        val identity = Binder.clearCallingIdentity()
        try {
            return synchronized(lock) {
                check(!closed) { localizedText("Root 服务已停止", "Root service stopped.") }
                try { operation() } catch (error: Exception) {
                    val cause = error.cause ?: error
                    AgentLog.e("Root", cause) { localizedText("设备操作失败", "Device operation failed.") }
                    throw IllegalStateException(cause.message ?: cause.javaClass.simpleName)
                }
            }
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    private fun requireDisplay(id: Int) {
        check(id == 0 || (display?.display?.displayId == id && display?.display?.isValid == true)) {
            localizedText("虚拟屏会话已失效，拒绝操作 displayId=$id", "The virtual display session expired; refusing operation for displayId=$id.")
        }
    }

    private fun requireCoordinates(displayId: Int, vararg coordinates: Pair<Int, Int>) {
        val target = checkNotNull(getSystemService(DisplayManager::class.java).getDisplay(displayId)) {
            localizedText("找不到目标显示，拒绝操作 displayId=$displayId", "Target display not found; refusing operation for displayId=$displayId.")
        }
        val size = Point()
        // 主屏分辨率与虚拟屏不同，必须从实际目标显示读取尺寸，不能套用虚拟屏常量。
        @Suppress("DEPRECATION")
        target.getRealSize(size)
        check(size.x > 0 && size.y > 0) { localizedText("目标显示尺寸无效：${size.x}x${size.y}", "Invalid target display size: ${size.x}x${size.y}") }
        require(coordinates.all { (x, y) -> x in 0 until size.x && y in 0 until size.y }) {
            localizedText("坐标超出目标显示 ${size.x}x${size.y}", "Coordinates are outside the target display ${size.x}x${size.y}.")
        }
    }

    private val binder = object : IRootDevice.Stub() {
        override fun enableNodeService() = call {
            val userId = (applicationInfo.uid / 100000).toString()
            val component = "$packageName/${AgentAccessibilityService::class.java.name}"
            val current = DeviceCommands.run("/system/bin/settings", "--user", userId,
                "get", "secure", "enabled_accessibility_services").trim()
            // 只加入自己的节点服务，保留用户已经启用的其他无障碍服务。
            val services = current.takeUnless { it == "null" || it.isBlank() }
                ?.split(':')?.toMutableSet() ?: mutableSetOf()
            services.remove("$packageName/$packageName.prototype.accessibility.AgentAccessibilityService")
            if (services.remove(component)) {
                // 更新 APK 或测试进程退出后，系统可能保留 enabled 但不再绑定；仅重启自己的服务。
                DeviceCommands.run("/system/bin/settings", "--user", userId,
                    "put", "secure", "enabled_accessibility_services", services.joinToString(":"))
                android.os.SystemClock.sleep(250)
            }
            services += component
            DeviceCommands.run("/system/bin/settings", "--user", userId,
                "put", "secure", "enabled_accessibility_services", services.joinToString(":"))
            DeviceCommands.run("/system/bin/settings", "--user", userId,
                "put", "secure", "accessibility_enabled", "1")
            Unit
        }

        override fun createDisplay(surface: Surface): Int = call {
            check(display == null) { localizedText("只允许一个虚拟屏", "Only one virtual display is allowed.") }
            check(surface.isValid) { localizedText("画面接收 Surface 无效", "The frame receiver Surface is invalid.") }
            try {
                display = DisplayAdapter.create(this@RootDeviceService, surface)
                ownedSurface = surface
                display!!.display.displayId.also { AgentLog.i("Root") { "created_display id=$it" } }
            } catch (error: Exception) {
                surface.release()
                throw error
            }
        }

        override fun releaseDisplay(displayId: Int) = call {
            requireDisplay(displayId)
            release()
        }

        override fun launchApp(displayId: Int, packageName: String): String = call {
            require(packageName.length <= 255 && PACKAGE_PATTERN.matches(packageName)) { localizedText("应用包名格式无效", "Invalid app package name.") }
            val launchIntent = checkNotNull(packageManager.getLaunchIntentForPackage(packageName)) {
                localizedText("$packageName 未安装或没有可启动入口", "$packageName is not installed or has no launchable entry.")
            }
            val component = launchIntent.component ?: launchIntent.resolveActivity(packageManager)
            checkNotNull(component) { localizedText("无法解析 $packageName 的启动入口", "Could not resolve a launch entry for $packageName.") }
            @Suppress("DEPRECATION")
            val label = runCatching {
                val info = packageManager.getApplicationInfo(packageName, 0)
                packageManager.getApplicationLabel(info).toString()
            }.getOrDefault(packageName)
            launchOnDisplay(displayId, label, packageName, component.flattenToShortString())
        }

        override fun gesture(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) = call {
            requireDisplay(displayId)
            requireCoordinates(displayId, x1 to y1, x2 to y2)
            require(durationMs in 0..2000) { localizedText("手势时长超出限制", "Gesture duration exceeds the limit.") }
            if (durationMs == 0) {
                input(displayId, "tap", x1.toString(), y1.toString())
            } else {
                input(displayId, "swipe",
                    x1.toString(), y1.toString(), x2.toString(), y2.toString(), durationMs.toString())
            }
            Unit
        }

        override fun pressKey(displayId: Int, keyCode: Int) = call {
            requireDisplay(displayId)
            require(keyCode in SUPPORTED_KEYS) { localizedText("不支持的系统按键", "Unsupported system key.") }
            input(displayId, "keyevent", keyCode.toString())
            Unit
        }

        override fun captureMain(): ParcelFileDescriptor = call {
            val pipe = ParcelFileDescriptor.createPipe()
            Thread({
                // 调用方可能中途取消并关闭读端；线程里未捕获的异常会结束整个 Root 进程，连带虚拟屏一起消失。
                // 截图不完整时读端会解码失败，由调用方报告错误。
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                        // PNG 压缩一整屏通常要几百毫秒，优先传原始像素；HDR 等格式再交给 screencap 自己转换。
                        if (!screencap(output, raw = true)) screencap(output, raw = false)
                    }
                } catch (error: Exception) {
                    AgentLog.w("Root", error) { "main_capture_failed" }
                }
            }, "main-display-capture").apply { isDaemon = true; start() }
            pipe[0]
        }

        override fun clearPackageCache(packageName: String): Long = call {
            require(PACKAGE_PATTERN.matches(packageName)) { localizedText("应用包名格式无效", "Invalid app package name.") }
            var freed = 0L
            for (path in cacheDirs(packageName)) {
                File(path).listFiles()?.forEach { child ->
                    freed += deepSize(child)
                    // 只清目录内容、保留目录本身，运行中的应用无需重建目录结构。
                    if (!child.deleteRecursively()) {
                        AgentLog.w("Root") { "cache_delete_failed path=${child.absolutePath}" }
                    }
                }
            }
            AgentLog.i("Root") { "cache_cleared package=$packageName freed=$freed" }
            freed
        }
    }

    /** 返回 false 表示像素格式不能直接使用，此时还没有向 output 写入任何内容。 */
    private fun screencap(output: OutputStream, raw: Boolean): Boolean {
        val command = if (raw) arrayOf("/system/bin/screencap") else arrayOf("/system/bin/screencap", "-p")
        val process = ProcessBuilder(*command).start()
        try {
            process.inputStream.use { input ->
                if (raw) {
                    val header = RawScreencap.readHeader(input)
                    if (header == null || !RawScreencap.isSupported(header)) return false
                    output.write(header)
                }
                input.copyTo(output, 64 * 1024)
            }
            check(process.waitFor() == 0) { localizedText("主屏截图失败", "Main-screen screenshot failed.") }
            return true
        } finally {
            process.destroy()
        }
    }

    private fun input(displayId: Int, vararg action: String) {
        DeviceCommands.run(*DeviceCommands.inputCommand(Build.VERSION.SDK_INT, displayId, *action))
    }

    private fun cacheDirs(packageName: String) = listOf(
        "/data/data/$packageName/cache",
        "/data/data/$packageName/code_cache",
        "/data/user_de/0/$packageName/cache",
        "/data/user_de/0/$packageName/code_cache",
        "/sdcard/Android/data/$packageName/cache",
    )

    private fun deepSize(file: File): Long =
        if (file.isFile) file.length() else file.listFiles()?.sumOf(::deepSize) ?: 0L

    private fun launchOnDisplay(displayId: Int, label: String, packageName: String, component: String): String {
        requireDisplay(displayId)
        val before = DeviceCommands.packageDisplays(
            DeviceCommands.run("/system/bin/dumpsys", "activity", "activities", checkOutput = false), packageName
        )
        check(before.all { it == displayId }) { localizedText("${label}在其他显示中有任务，请先手动关闭该任务", "${label} has a task on another display. Close that task manually first.") }
        val result = DeviceCommands.run(*DeviceCommands.startCommand(Build.VERSION.SDK_INT, displayId, component))
        val windows = DeviceCommands.run("/system/bin/dumpsys", "window", "displays", checkOutput = false)
        val after = DeviceCommands.packageWindowDisplays(windows, packageName)
        check(after == setOf(displayId)) { localizedText("${label}未留在目标会话显示，停止后续操作", "${label} did not remain on the target session display; stopping further actions.") }
        return result.take(600)
    }

    private fun release() {
        try { display?.release() } finally {
            display = null
            ownedSurface?.release()
            ownedSurface = null
        }
    }

    private companion object {
        val PACKAGE_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        val SUPPORTED_KEYS = setOf(
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_APP_SWITCH,
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
        )
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        synchronized(lock) { closed = true; release() }
        AgentLog.i("Root") { "stopped display_released=true" }
    }
}
