package xyz.chouxuewei.mobile_agent.device

import java.util.concurrent.atomic.AtomicReference
import xyz.chouxuewei.mobile_agent.core.localizedText
import android.app.KeyguardManager
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.WindowManager
import com.topjohnwu.superuser.Shell
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import xyz.chouxuewei.mobile_agent.core.Action
import xyz.chouxuewei.mobile_agent.core.ActionResult
import xyz.chouxuewei.mobile_agent.core.AgentLog
import xyz.chouxuewei.mobile_agent.core.DeviceCapability
import xyz.chouxuewei.mobile_agent.core.DeviceGateway
import xyz.chouxuewei.mobile_agent.core.DeviceKey
import xyz.chouxuewei.mobile_agent.core.DeviceResult
import xyz.chouxuewei.mobile_agent.core.ExecutionMode
import xyz.chouxuewei.mobile_agent.core.ExecutionSession
import xyz.chouxuewei.mobile_agent.core.GesturePoint
import xyz.chouxuewei.mobile_agent.core.GestureStroke
import xyz.chouxuewei.mobile_agent.core.LaunchableApp
import xyz.chouxuewei.mobile_agent.core.NodeSnapshot
import xyz.chouxuewei.mobile_agent.core.Observation
import xyz.chouxuewei.mobile_agent.core.Screenshot
import xyz.chouxuewei.mobile_agent.core.ShellResult
import xyz.chouxuewei.mobile_agent.core.Viewport
import xyz.chouxuewei.mobile_agent.device.accessibility.AgentAccessibilityService
import xyz.chouxuewei.mobile_agent.device.accessibility.AccessibilityWindowCapture
import xyz.chouxuewei.mobile_agent.device.accessibility.retryRateLimitedScreenshot
import xyz.chouxuewei.mobile_agent.device.capture.FrameSource
import xyz.chouxuewei.mobile_agent.device.root.BoundedLines
import xyz.chouxuewei.mobile_agent.device.root.DisplayAdapter
import xyz.chouxuewei.mobile_agent.device.root.RawScreencap
import xyz.chouxuewei.mobile_agent.device.root.RootBridge
import xyz.chouxuewei.mobile_agent.device.root.ShizukuShell

data class RootAccessState(
    val available: Boolean,
    val enabled: Boolean,
    val granted: Boolean,
    val detail: String,
)

/**
 * 只供本机悬浮助手展示的低分辨率帧。它不写入会话、数据库或日志，也不会替代发给模型的完整识别截图。
 */
data class VirtualDisplayPreviewFrame(
    val revision: Long,
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
)

/** App 层实现这个轻量接口，使设备模块无需反向依赖具体悬浮窗服务。 */
fun interface MainDisplayOverlayController {
    suspend fun setHiddenForDeviceInteraction(hidden: Boolean): Boolean
}

class AndroidDeviceGateway(
    context: Context,
    private val overlayController: MainDisplayOverlayController? = null,
) : DeviceGateway {
    companion object {
        private const val ROOT_PREFERENCES = "root_access"
        private const val ROOT_ENABLED = "enabled"
        private const val SCREENSHOT_JPEG_QUALITY = 82
        private const val PREVIEW_JPEG_QUALITY = 72
        private const val PREVIEW_MAX_WIDTH = 480
        /** 只是兜底上限；system_shell 按 timeout_ms 提前取消。 */
        private const val SHELL_MAX_TIMEOUT_MS = 60_000L
        @Volatile private var shellConfigured = false

        @Synchronized
        fun configureRootShell() {
            if (shellConfigured) return
            Shell.setDefaultBuilder(rootShellBuilder())
            shellConfigured = true
        }

        private fun rootShellBuilder(): Shell.Builder = Shell.Builder.create().setTimeout(30)
    }

    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(ROOT_PREFERENCES, Context.MODE_PRIVATE)
    private val bridge = RootBridge(appContext)
    private val mutex = Mutex()
    private val commandShellGate = Mutex()
    /** 只在持有 [commandShellGate] 时读写。 */
    private var commandShell: Shell? = null
    private var active: ActiveSession? = null
    private val mutableActiveMode = MutableStateFlow<ExecutionMode?>(null)
    val activeMode: StateFlow<ExecutionMode?> = mutableActiveMode

    /**
     * 悬浮窗按需拉取新帧；先比较 revision，画面没有变化时不会重复缩放和编码。
     * FrameSource 自身负责同步，因此设备会话在读取期间结束也只会得到 null，不会泄漏已回收 Bitmap。
     */
    suspend fun latestVirtualDisplayPreview(afterRevision: Long): VirtualDisplayPreviewFrame? {
        val frames = mutex.withLock {
            active?.takeIf { it.session.mode == ExecutionMode.VIRTUAL_DISPLAY }?.frames
        } ?: return null
        if (frames.latestRevision() <= afterRevision) return null
        val encoded = withContext(Dispatchers.Default) {
            frames.latestJpeg(PREVIEW_JPEG_QUALITY, PREVIEW_MAX_WIDTH)
        } ?: return null
        if (encoded.revision <= afterRevision) return null
        return VirtualDisplayPreviewFrame(
            revision = encoded.revision,
            jpegBytes = encoded.bytes,
            width = encoded.width,
            height = encoded.height,
        )
    }

    private class ActiveSession(
        val session: ExecutionSession,
        val displayId: Int,
        var viewport: Viewport,
        val frames: FrameSource?,
        var latestObservation: Observation? = null,
        /** 取得 latestObservation 时的显示几何，坐标动作执行前用来确认屏幕没有旋转。 */
        var observedGeometry: DisplayGeometry? = null,
    )

    private data class CapturedObservation(
        val screenshot: Screenshot?,
        val nodes: List<NodeSnapshot>,
        val foregroundPackage: String?,
        val source: String,
    )

    /** 这里只检查 su、当前进程状态与用户保存的开关，不会弹出 Root 管理器。 */
    fun rootAccessState(): RootAccessState {
        val cachedRoot = Shell.getCachedShell()?.isRoot == true
        // libsu 在冷启动尚未创建 Shell 时会返回 null，它表示“尚未确认”，不能当作授权已丢失。
        val grantState = if (cachedRoot) true else Shell.isAppGrantedRoot()
        val granted = grantState == true
        val available = cachedRoot || hasSuExecutable()
        val requested = if (preferences.contains(ROOT_ENABLED)) {
            preferences.getBoolean(ROOT_ENABLED, false)
        } else {
            // 兼容升级前已授予 Root 的安装，首次进入设置时继续保持可用。
            granted
        }
        val enabled = available && requested && grantState != false
        val detail = when {
            !available -> localizedText("当前设备未检测到可用的 Root 环境", "No usable Root environment was detected on this device.")
            !requested -> localizedText("Root 权限已关闭", "Root access disabled")
            granted -> localizedText("Root 权限已开启", "Root access enabled")
            enabled -> localizedText("Root 权限已开启，首次使用时将请求系统确认", "Root access enabled; the system will request confirmation on first use")
            else -> localizedText("请先授予 Root 权限", "Grant Root access first.")
        }
        return RootAccessState(available, enabled, granted, detail)
    }

    /** 只有用户主动打开开关时才请求系统 Root 授权。 */
    suspend fun setRootEnabled(enabled: Boolean): RootAccessState {
        if (!enabled) {
            preferences.edit().putBoolean(ROOT_ENABLED, false).apply()
            closeActiveSession()
            withContext(Dispatchers.IO) { runCatching { Shell.getCachedShell()?.close() } }
            return rootAccessState()
        }
        if (!hasSuExecutable()) return rootAccessState()
        val granted = withContext(Dispatchers.IO) {
            runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        }
        preferences.edit().putBoolean(ROOT_ENABLED, granted).apply()
        return rootAccessState().let { state ->
            if (!granted && state.available) state.copy(detail = localizedText("未获得 Root 权限", "Root access was not granted.")) else state
        }
    }

    override suspend fun availability(): DeviceResult<Unit> {
        val root = rootAccessState()
        return if (root.enabled) {
            DeviceResult.Success(Unit)
        } else {
            // 此处只读授权状态，避免用户只是打开工具列表就收到 Root 请求。
            DeviceResult.Unsupported(localizedText("请先授予 Root 权限", "Grant Root access first."))
        }
    }

    override suspend fun clearPackageCache(packageName: String): DeviceResult<Long> {
        if (!rootAccessState().enabled) {
            return DeviceResult.Unsupported(localizedText("请先授予 Root 权限", "Grant Root access first."))
        }
        // 与设备会话共用同一个 Root 连接，必须排队，否则会话打开过程中会被这里关掉连接。
        return mutex.withLock {
            try {
                withContext(Dispatchers.IO) { bridge.connect() }
                DeviceResult.Success(withContext(Dispatchers.IO) { bridge.clearPackageCache(packageName) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DeviceResult.Failure(error.message ?: localizedText("清理应用缓存失败", "Failed to clear the app cache."))
            } finally {
                // 没有设备会话时，这个连接只为本次清理建立；不关闭会让 Root 进程一直驻留。
                if (active == null) runCatching { bridge.close() }
            }
        }
    }

    override suspend fun shell(command: String): DeviceResult<ShellResult> {
        // 白名单在调用方（system_shell 工具）强制执行；这里只决定走哪条特权通道。
        if (rootAccessState().enabled) {
            return try {
                rootShell(command)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DeviceResult.Failure(error.message ?: localizedText("Root 命令执行失败", "Root command failed."))
            }
        }
        return ShizukuShell.exec(command, SHELL_MAX_TIMEOUT_MS)
    }

    /**
     * system_shell 使用独立于 libsu 全局 Shell 的实例：logcat、top 这类不会结束的命令只能靠关闭 Shell 终止，
     * 关掉全局实例会连带杀死其他会话的命令，还会让排队中的 RootService 启动请求永久丢失。
     * 排队由 [commandShellGate] 负责，等待中被取消的命令不会提交给 Shell，也就不会事后执行。
     */
    private suspend fun rootShell(command: String): DeviceResult<ShellResult> = commandShellGate.withLock {
        val stdout = BoundedLines(ShizukuShell.MAX_OUTPUT_CHARS)
        val stderr = BoundedLines(ShizukuShell.MAX_OUTPUT_CHARS)
        val used = AtomicReference(commandShell?.takeIf { it.isAlive })
        // 建立 Shell 和 exec 都会阻塞线程且不响应取消，放进独立作用域，停止任务时不必等它返回。
        val running = CoroutineScope(Dispatchers.IO).async {
            val shell = used.get() ?: openRootShell().also(used::set)
            if (!isActive) shell.close() // 等待 Root 授权期间已超时或取消，没有别人会再关闭它
            ensureActive()
            shell.newJob().add(command).to(stdout, stderr).exec().code
        }
        try {
            when (val code = withTimeoutOrNull(SHELL_MAX_TIMEOUT_MS) { running.await() }) {
                null -> DeviceResult.Failure(
                    localizedText("命令超时（${SHELL_MAX_TIMEOUT_MS}ms），已终止", "Command timed out (${SHELL_MAX_TIMEOUT_MS}ms) and was killed."),
                )
                Shell.Result.JOB_NOT_EXECUTED -> DeviceResult.Failure(
                    localizedText("Root Shell 已断开，命令没有完整执行", "The root shell disconnected before the command completed."),
                )
                else -> DeviceResult.Success(ShellResult(code, stdout.text(), stderr.text()))
            }
        } finally {
            val finished = running.isCompleted
            running.cancel()
            commandShell = used.get().takeIf { finished }
            if (!finished) used.get()?.let { runCatching { it.close() } }
        }
    }

    private fun openRootShell(): Shell {
        val shell = rootShellBuilder().build()
        if (!shell.isRoot) {
            shell.close()
            error(localizedText("Root 权限不可用", "Root access is unavailable."))
        }
        return shell
    }

    override suspend fun listApps(): DeviceResult<List<LaunchableApp>> {
        if (!rootAccessState().enabled) return DeviceResult.Unsupported(localizedText("请先授予 Root 权限", "Grant Root access first."))
        return try {
            val apps = withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                appContext.packageManager.getInstalledApplications(android.content.pm.PackageManager.MATCH_ALL)
                    .mapNotNull { info ->
                        val packageName = info.packageName
                        if (appContext.packageManager.getLaunchIntentForPackage(packageName) == null) return@mapNotNull null
                        LaunchableApp(
                            label = appContext.packageManager.getApplicationLabel(info).toString().ifBlank { packageName },
                            packageName = packageName,
                        )
                    }
                    .distinctBy(LaunchableApp::packageName)
                    .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, LaunchableApp::label)
                        .thenBy(LaunchableApp::packageName))
            }
            DeviceResult.Success(apps)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DeviceResult.Failure(error.message ?: localizedText("读取本机应用列表失败", "Failed to read the installed app list."))
        }
    }

    override suspend fun openSession(mode: ExecutionMode): DeviceResult<ExecutionSession> = mutex.withLock {
        val startedAt = System.currentTimeMillis()
        AgentLog.i("Device") { "session_open_start mode=${mode.name.lowercase()}" }
        if (!rootAccessState().enabled) {
            return@withLock DeviceResult.Unsupported(localizedText("请先授予 Root 权限", "Grant Root access first."))
        }
        if (active != null) return@withLock DeviceResult.Failure(localizedText("已有手机操作正在进行，请先结束", "Another phone operation is active. End it first."))
        if (mode == ExecutionMode.VIRTUAL_DISPLAY && Build.VERSION.SDK_INT < 34) {
            return@withLock DeviceResult.Unsupported(localizedText("后台操作需要 Android 14 或更高版本", "Background operation requires Android 14 or later."))
        }
        var frames: FrameSource? = null
        var opened = false
        try {
            withContext(Dispatchers.IO) { bridge.connect() }
            // Android 11 起才能按 displayId 读取节点和分发复杂手势；旧系统仍保留截图与坐标输入。
            if (Build.VERSION.SDK_INT >= 30) ensureNodeService()
            val displayId: Int
            val viewport: Viewport
            if (mode == ExecutionMode.VIRTUAL_DISPLAY) {
                frames = FrameSource()
                displayId = withContext(Dispatchers.IO) { bridge.createDisplay(frames.surface) }
                viewport = Viewport(DisplayAdapter.WIDTH, DisplayAdapter.HEIGHT)
            } else {
                displayId = 0
                viewport = mainDisplayViewport()
            }
            val session = ExecutionSession(
                id = UUID.randomUUID().toString(),
                mode = mode,
                capabilities = buildSet {
                    add(DeviceCapability.SCREENSHOT)
                    add(DeviceCapability.POINTER_INPUT)
                    add(DeviceCapability.APP_LAUNCH)
                    add(DeviceCapability.SYSTEM_NAVIGATION)
                    if (Build.VERSION.SDK_INT >= 30) {
                        add(DeviceCapability.NODES)
                        add(DeviceCapability.TEXT_INPUT)
                        add(DeviceCapability.SEMANTIC_ACTIONS)
                        add(DeviceCapability.COMPLEX_GESTURES)
                    }
                },
            )
            active = ActiveSession(session, displayId, viewport, frames)
            mutableActiveMode.value = mode
            opened = true
            AgentLog.i("Device") {
                "session_open_finish session=${session.id} mode=${mode.name.lowercase()} display=$displayId duration_ms=${System.currentTimeMillis() - startedAt}"
            }
            DeviceResult.Success(session)
        } catch (cancelled: CancellationException) {
            AgentLog.i("Device") { "session_open_cancelled mode=${mode.name.lowercase()}" }
            throw cancelled
        } catch (error: Exception) {
            AgentLog.e("Device", error) { "session_open_failed mode=${mode.name.lowercase()}" }
            DeviceResult.Failure(error.message ?: error.javaClass.simpleName)
        } finally {
            if (!opened) {
                // 失败或被停止时虚拟屏可能已经建好却还没交出编号；断开 Root 连接会让服务端把它一起释放。
                frames?.close()
                runCatching { bridge.close() }
            }
        }
    }

    override suspend fun observe(sessionId: String): DeviceResult<Observation> =
        captureObservation(sessionId, includeScreenshot = true)

    override suspend fun inspect(sessionId: String): DeviceResult<Observation> =
        captureObservation(sessionId, includeScreenshot = false)

    private suspend fun captureObservation(
        sessionId: String,
        includeScreenshot: Boolean,
    ): DeviceResult<Observation> = mutex.withLock {
        val startedAt = System.currentTimeMillis()
        val current = active
            ?: return@withLock DeviceResult.SessionExpired(localizedText("会话已关闭", "Session closed."))
        if (current.session.id != sessionId) {
            return@withLock DeviceResult.SessionExpired(localizedText("会话标识不匹配", "Session ID mismatch."))
        }
        try {
            // 先记下几何再截图：识别途中旋转时，随后的坐标动作会被拒绝并要求重新识别。
            val geometry = appContext.displayGeometry(current.displayId)
            var contentRevision = 0L
            val focusedWindow = if (current.session.mode == ExecutionMode.MAIN_DISPLAY) {
                try {
                    captureFocusedWindowObservation(current, includeScreenshot)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AgentLog.w("Device", error) {
                        "focused_window_observation_failed display=${current.displayId}"
                    }
                    null
                }
            } else null
            val capturedObservation = focusedWindow ?: withoutMainDisplayOverlay(current) {
                val captured = when {
                    includeScreenshot && current.session.mode == ExecutionMode.VIRTUAL_DISPLAY ->
                        withContext(Dispatchers.Default) { current.frames?.latestJpeg(SCREENSHOT_JPEG_QUALITY) }?.let {
                            contentRevision = it.revision
                            Screenshot(it.bytes, "image/jpeg", current.viewport.width, current.viewport.height)
                        }
                    includeScreenshot -> captureMain().also {
                        current.viewport = Viewport(it.width, it.height)
                        contentRevision = System.nanoTime()
                    }
                    current.session.mode == ExecutionMode.VIRTUAL_DISPLAY -> {
                        contentRevision = current.frames?.latestRevision() ?: 0L
                        null
                    }
                    else -> {
                        // 视口必须与本次几何同步更新，否则旋转后的节点坐标会按旧方向再缩放一次。
                        current.viewport = geometry?.viewport ?: mainDisplayViewport()
                        contentRevision = System.nanoTime()
                        null
                    }
                }
                // 节点树由大量跨进程调用拼成，放在主线程会让悬浮窗和聊天界面掉帧。
                val (capturedNodes, focusedPackage) = withContext(Dispatchers.Default) {
                    val service = AgentAccessibilityService.connected.takeIf { Build.VERSION.SDK_INT >= 30 }
                    service?.snapshot(current.displayId).orEmpty() to
                        service?.focusedApplicationWindow(current.displayId)?.packageName
                }
                CapturedObservation(
                    screenshot = captured,
                    nodes = capturedNodes,
                    // 最前面的窗口可能是输入法或状态栏，不能直接拿第一个节点当前台应用。
                    foregroundPackage = focusedPackage ?: capturedNodes.firstNotNullOfOrNull { it.packageName },
                    source = if (current.session.mode == ExecutionMode.VIRTUAL_DISPLAY) {
                        "virtual_display"
                    } else "main_display_fallback",
                )
            }
            if (focusedWindow != null) contentRevision = System.nanoTime()
            val screenshot = capturedObservation.screenshot
            val letterbox = letterbox(current, geometry)
            val nodes = if (letterbox == null) capturedObservation.nodes else {
                capturedObservation.nodes.map { it.copy(bounds = letterbox.toFrame(it.bounds)) }
            }
            val observation = Observation(
                id = UUID.randomUUID().toString(),
                sessionId = sessionId,
                capturedAtEpochMillis = System.currentTimeMillis(),
                contentRevision = contentRevision,
                viewport = current.viewport,
                rotationDegrees = 0,
                foregroundPackage = capturedObservation.foregroundPackage,
                screenshot = screenshot,
                nodes = nodes,
            )
            current.latestObservation = observation
            current.observedGeometry = geometry
            AgentLog.d("Device") {
                "observe session=$sessionId screenshot=$includeScreenshot source=${capturedObservation.source} bytes=${screenshot?.bytes?.size ?: 0} viewport=${current.viewport.width}x${current.viewport.height} nodes=${nodes.size} duration_ms=${System.currentTimeMillis() - startedAt}"
            }
            DeviceResult.Success(observation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AgentLog.e("Device", error) { "observe_failed session=$sessionId screenshot=$includeScreenshot" }
            DeviceResult.Failure(error.message ?: error.javaClass.simpleName)
        }
    }

    override suspend fun execute(
        sessionId: String,
        observationId: String?,
        action: Action,
    ): ActionResult = mutex.withLock {
        val startedAt = System.currentTimeMillis()
        val actionName = action.javaClass.simpleName
        AgentLog.d("Device") { "action_start session=$sessionId action=$actionName" }
        val current = active ?: return@withLock ActionResult.SessionExpired(localizedText("会话已关闭", "Session closed."))
        if (current.session.id != sessionId) return@withLock ActionResult.SessionExpired(localizedText("会话标识不匹配", "Session ID mismatch."))
        // open_app 只依赖已校验的包名和活动会话，不需要为了取得识别 ID 额外读取一次屏幕。
        val observation = if (
            action is Action.OpenApp ||
            (action is Action.PressKey && action.key == DeviceKey.SCREENSHOT)
        ) null else {
            val latest = current.latestObservation
                ?: return@withLock ActionResult.ObservationMismatch(localizedText("执行前必须重新识别界面", "Inspect the screen again before acting."))
            if (latest.id != observationId) {
                return@withLock ActionResult.ObservationMismatch(localizedText("识别结果已过期，请重新识别界面后执行", "The observation expired. Inspect the screen again before acting."))
            }
            latest
        }
        if (action is Action.InputText && action.node != null &&
            observation?.nodes?.none { it.ref == action.node } == true
        ) {
            return@withLock ActionResult.TargetMismatch(localizedText("节点不属于当前识别结果", "The node does not belong to the current observation."))
        }
        if (action is Action.PerformNodeAction &&
            observation?.nodes?.none { it.ref == action.node } == true
        ) {
            return@withLock ActionResult.TargetMismatch(localizedText("节点不属于当前识别结果", "The node does not belong to the current observation."))
        }
        staleCoordinates(action, current.observedGeometry) { appContext.displayGeometry(current.displayId) }?.let {
            current.latestObservation = null
            return@withLock it
        }
        try {
            when (action) {
                is Action.Tap -> gesture(current, requireNotNull(observation), action.x, action.y, action.x, action.y, 0)
                is Action.LongPress -> gesture(
                    current, requireNotNull(observation), action.x, action.y, action.x, action.y, action.durationMs,
                )
                is Action.Swipe -> gesture(
                    current, requireNotNull(observation), action.startX, action.startY, action.endX, action.endY,
                    action.durationMs,
                )
                is Action.InputText -> {
                    if (DeviceCapability.TEXT_INPUT !in current.session.capabilities) {
                        return@withLock ActionResult.Unsupported(localizedText("当前 Android 版本不支持按节点输入文字", "This Android version does not support node-based text input."))
                    }
                    val service = AgentAccessibilityService.connected
                        ?: return@withLock ActionResult.Unsupported(localizedText("节点服务尚未连接", "The accessibility node service is not connected."))
                    withContext(Dispatchers.Default) {
                        service.writeText(current.displayId, action.text, action.node, action.mode)
                    }
                }
                is Action.PerformNodeAction -> {
                    if (DeviceCapability.SEMANTIC_ACTIONS !in current.session.capabilities) {
                        return@withLock ActionResult.Unsupported(localizedText("当前 Android 版本不支持节点语义动作", "This Android version does not support semantic node actions."))
                    }
                    val service = AgentAccessibilityService.connected
                        ?: return@withLock ActionResult.Unsupported(localizedText("节点服务尚未连接", "The accessibility node service is not connected."))
                    val snapshot = requireNotNull(observation).nodes.singleOrNull { it.ref == action.node }
                        ?: return@withLock ActionResult.TargetMismatch(localizedText("节点不属于当前识别结果", "The node does not belong to the current observation."))
                    if (action.action !in snapshot.supportedActions) {
                        return@withLock ActionResult.TargetMismatch(
                            localizedText("当前识别结果中的目标节点不支持 ${action.action.name.lowercase()}", "The target node in the current observation does not support ${action.action.name.lowercase()}."),
                        )
                    }
                    withContext(Dispatchers.Default) {
                        service.performNodeAction(current.displayId, action.node, action.action)
                    }
                }
                is Action.MultiStrokeGesture -> {
                    if (DeviceCapability.COMPLEX_GESTURES !in current.session.capabilities) {
                        return@withLock ActionResult.Unsupported(localizedText("复杂触控需要 Android 11 或更高版本", "Complex touch gestures require Android 11 or later."))
                    }
                    complexGesture(current, requireNotNull(observation), action.strokes)
                }
                is Action.PressKey -> if (action.key == DeviceKey.SCREENSHOT) {
                    if (current.session.mode == ExecutionMode.VIRTUAL_DISPLAY) {
                        return@withLock ActionResult.Unsupported(
                            localizedText(
                                "虚拟屏不支持系统截图，以免截取主屏",
                                "System screenshots are unsupported for virtual displays to avoid capturing the main display.",
                            )
                        )
                    }
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                        return@withLock ActionResult.Unsupported(
                            localizedText(
                                "系统截图需要 Android 9 或更高版本",
                                "System screenshots require Android 9 or later.",
                            )
                        )
                    }
                    val service = AgentAccessibilityService.connected
                        ?: return@withLock ActionResult.Unsupported(
                            localizedText(
                                "系统截图需要已连接无障碍服务",
                                "System screenshots require a connected accessibility service.",
                            )
                        )
                    withContext(Dispatchers.Main.immediate) {
                        takeSystemScreenshot(service)
                    }
                } else withContext(Dispatchers.IO) {
                    bridge.pressKey(current.displayId, action.key.keyCode())
                }
                is Action.OpenApp -> withContext(Dispatchers.IO) {
                    bridge.launch(current.displayId, action.target)
                }
                is Action.Wait -> {
                    require(action.durationMs in 0..5_000) { localizedText("等待时长超出限制", "Wait duration exceeds the limit.") }
                    delay(action.durationMs)
                }
                Action.EnableNodeAccess -> {
                    if (Build.VERSION.SDK_INT < 30) {
                        return@withLock ActionResult.Unsupported(localizedText("节点识别需要 Android 11 或更高版本", "Node inspection requires Android 11 or later."))
                    }
                    ensureNodeService()
                }
            }
            current.latestObservation = null
            AgentLog.d("Device") {
                "action_finish session=$sessionId action=$actionName duration_ms=${System.currentTimeMillis() - startedAt}"
            }
            ActionResult.Performed()
        } catch (error: IllegalArgumentException) {
            AgentLog.w("Device", error) { "action_rejected session=$sessionId action=$actionName" }
            ActionResult.TargetMismatch(error.message ?: localizedText("动作参数无效", "Invalid action arguments."))
        } catch (cancelled: CancellationException) {
            current.latestObservation = null
            throw cancelled
        } catch (error: Exception) {
            // 失败的动作可能已经部分生效（手势中途被取消、启动超时），旧识别结果不能继续使用。
            current.latestObservation = null
            AgentLog.e("Device", error) { "action_failed session=$sessionId action=$actionName" }
            ActionResult.Failure(error.message ?: error.javaClass.simpleName)
        }
    }

    private suspend fun ensureNodeService() {
        if (AgentAccessibilityService.connected != null) return
        withContext(Dispatchers.IO) { bridge.enableNodeService() }
        for (attempt in 0 until 30) {
            if (AgentAccessibilityService.connected != null) return
            delay(200)
        }
        error(localizedText("系统尚未连接节点服务", "The system has not connected the accessibility node service."))
    }

    /** 停止任务时调用方往往已被取消，但虚拟屏和 Root 进程仍必须释放，否则会一直占用到应用退出。 */
    override suspend fun closeSession(sessionId: String): DeviceResult<Unit> = withContext(NonCancellable) {
        mutex.withLock {
            val current = active ?: return@withLock DeviceResult.SessionExpired(localizedText("会话已关闭", "Session closed."))
            if (current.session.id != sessionId) {
                return@withLock DeviceResult.SessionExpired(localizedText("会话标识不匹配", "Session ID mismatch."))
            }
            try {
                release(current)
                AgentLog.i("Device") { "session_closed session=$sessionId" }
                DeviceResult.Success(Unit)
            } catch (error: Exception) {
                DeviceResult.Failure(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    private suspend fun closeActiveSession() = withContext(NonCancellable) { mutex.withLock { release(active) } }

    private suspend fun release(current: ActiveSession?) {
        active = null
        mutableActiveMode.value = null
        try {
            if (current?.session?.mode == ExecutionMode.VIRTUAL_DISPLAY) {
                withContext(Dispatchers.IO) { bridge.releaseDisplay(current.displayId) }
            }
        } finally {
            current?.frames?.close()
            runCatching { bridge.close() }
        }
    }

    private fun hasSuExecutable(): Boolean =
        System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
            .any { directory -> directory.isNotBlank() && File(directory, "su").canExecute() }

    private suspend fun gesture(
        current: ActiveSession,
        observation: Observation,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
    ) {
        require(durationMs in 0..2_000) { localizedText("手势时长超出限制", "Gesture duration exceeds the limit.") }
        val start = displayPoint(current, observation, x1, y1)
        val end = displayPoint(current, observation, x2, y2)
        withoutMainDisplayOverlay(current) {
            withContext(Dispatchers.IO) {
                bridge.gesture(current.displayId, start.x, start.y, end.x, end.y, durationMs)
            }
        }
    }

    private suspend fun complexGesture(
        current: ActiveSession,
        observation: Observation,
        strokes: List<GestureStroke>,
    ) {
        require(strokes.isNotEmpty() && strokes.size <= 10) { localizedText("一次手势需要 1 到 10 条轨迹", "A gesture requires 1 to 10 paths.") }
        require(strokes.sumOf { it.points.size } <= 500) { localizedText("一次手势最多允许 500 个轨迹点", "A gesture may contain at most 500 points.") }
        val mapped = strokes.map { stroke ->
            stroke.copy(points = stroke.points.map { point ->
                val value = displayPoint(current, observation, point.x, point.y)
                GesturePoint(value.x, value.y)
            })
        }
        val service = AgentAccessibilityService.connected
            ?: throw IllegalStateException(localizedText("节点服务尚未连接", "The accessibility node service is not connected."))
        withoutMainDisplayOverlay(current) {
            withContext(Dispatchers.Main.immediate) {
                service.performGesture(current.displayId, mapped)
            }
        }
    }

    /** 识别坐标 → 目标显示坐标；识别与执行之间的几何变化已经在 execute 里拒绝。 */
    private fun displayPoint(current: ActiveSession, observation: Observation, x: Int, y: Int): MappedPoint {
        val geometry = current.observedGeometry
        // 旧系统的 screencap 按物理分辨率输出，用户降低显示分辨率后会比触摸坐标系大。
        val target = geometry?.viewport?.takeIf { current.session.mode == ExecutionMode.MAIN_DISPLAY } ?: current.viewport
        val point = CoordinateMapper.map(x, y, observation.viewport, target, observation.rotationDegrees)
        return letterbox(current, geometry)?.toDisplay(point) ?: point
    }

    /** 只有虚拟屏里的应用把显示转成横屏时才需要换算，其余情况返回 null。 */
    private fun letterbox(current: ActiveSession, geometry: DisplayGeometry?): LetterboxMapper? {
        if (current.session.mode != ExecutionMode.VIRTUAL_DISPLAY || geometry == null) return null
        return if (geometry.viewport == current.viewport) null else LetterboxMapper(current.viewport, geometry.viewport)
    }

    private fun DeviceKey.keyCode(): Int = when (this) {
        DeviceKey.BACK -> KeyEvent.KEYCODE_BACK
        DeviceKey.ENTER -> KeyEvent.KEYCODE_ENTER
        DeviceKey.HOME -> KeyEvent.KEYCODE_HOME
        DeviceKey.RECENTS -> KeyEvent.KEYCODE_APP_SWITCH
        DeviceKey.ESCAPE -> KeyEvent.KEYCODE_ESCAPE
        DeviceKey.DELETE -> KeyEvent.KEYCODE_DEL
        DeviceKey.TAB -> KeyEvent.KEYCODE_TAB
        DeviceKey.DPAD_UP -> KeyEvent.KEYCODE_DPAD_UP
        DeviceKey.DPAD_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
        DeviceKey.DPAD_LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
        DeviceKey.DPAD_RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
        DeviceKey.VOLUME_UP -> KeyEvent.KEYCODE_VOLUME_UP
        DeviceKey.VOLUME_DOWN -> KeyEvent.KEYCODE_VOLUME_DOWN
        DeviceKey.SCREENSHOT -> throw IllegalArgumentException(
            localizedText("系统截图不能通过 Root 按键注入", "System screenshots cannot be injected as Root key events.")
        )
    }

    @SuppressLint("InlinedApi")
    private fun takeSystemScreenshot(service: AgentAccessibilityService) {
        val keyguard = checkNotNull(appContext.getSystemService(KeyguardManager::class.java)) {
            localizedText("无法读取锁屏状态", "Could not read the lock-screen state.")
        }
        check(!keyguard.isKeyguardLocked &&
            !keyguard.isDeviceLocked
        ) {
            localizedText("锁屏时拒绝系统截图", "System screenshots are rejected while the device is locked.")
        }
        check(service.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)) {
            localizedText("系统截图动作被系统拒绝", "The system rejected the screenshot action.")
        }
    }

    private suspend fun <T> withoutMainDisplayOverlay(
        current: ActiveSession,
        block: suspend () -> T,
    ): T {
        val controller = overlayController
        if (current.session.mode != ExecutionMode.MAIN_DISPLAY || controller == null) return block()
        return try {
            // WindowManager 的移除需要经过一次合成，随后截图和坐标动作才不会命中控制层。
            if (controller.setHiddenForDeviceInteraction(true)) delay(20)
            block()
        } finally {
            // 悬浮层上有停止按钮；任务取消后若不恢复，用户就看不到也点不到它。
            withContext(NonCancellable) { controller.setHiddenForDeviceInteraction(false) }
        }
    }

    private suspend fun captureFocusedWindowObservation(
        current: ActiveSession,
        includeScreenshot: Boolean,
    ): CapturedObservation? {
        // 窗口级节点需要 Android 11，窗口级截图需要 Android 14；不满足时直接走整屏路径，不做多余的窗口查询。
        if (Build.VERSION.SDK_INT < if (includeScreenshot) 34 else 30) return null
        val service = AgentAccessibilityService.connected ?: return null
        val target = withContext(Dispatchers.Default) {
            service.focusedApplicationWindow(current.displayId)
        } ?: return null
        current.viewport = mainDisplayViewport()
        val screenshot = if (includeScreenshot) {
            val capture = retryRateLimitedScreenshot {
                withContext(Dispatchers.Main.immediate) { service.captureWindow(target) }
            }
            encodeWindowCapture(capture, current.viewport)
        } else null
        val nodes = withContext(Dispatchers.Default) {
            service.snapshot(current.displayId, target.id)
        }
        return CapturedObservation(
            screenshot = screenshot,
            nodes = nodes,
            foregroundPackage = target.packageName ?: nodes.firstNotNullOfOrNull { it.packageName },
            source = "focused_window",
        )
    }

    /**
     * 无障碍窗口截图只包含目标窗口。把它按窗口边界放回整屏画布，
     * 让图片坐标继续与节点的屏幕坐标、Root 手势坐标保持一致。
     */
    private suspend fun encodeWindowCapture(
        capture: AccessibilityWindowCapture,
        viewport: Viewport,
    ): Screenshot = withContext(Dispatchers.Default) {
        val source = capture.bitmap
        var composed: Bitmap? = null
        try {
            val outputBitmap = if (source.width == viewport.width && source.height == viewport.height) {
                source
            } else {
                Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888).also { frame ->
                    composed = frame
                    val bounds = capture.target.bounds
                    val destination = Rect(
                        bounds.left.coerceIn(0, viewport.width),
                        bounds.top.coerceIn(0, viewport.height),
                        bounds.right.coerceIn(0, viewport.width),
                        bounds.bottom.coerceIn(0, viewport.height),
                    )
                    check(!destination.isEmpty) { localizedText("目标窗口不在当前屏幕范围内", "The target window is outside the current screen.") }
                    Canvas(frame).apply {
                        drawColor(Color.BLACK)
                        drawBitmap(source, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
                    }
                }
            }
            val encoded = ByteArrayOutputStream().use { output ->
                check(outputBitmap.compress(Bitmap.CompressFormat.JPEG, SCREENSHOT_JPEG_QUALITY, output)) {
                    localizedText("窗口截图压缩失败", "Window screenshot compression failed.")
                }
                output.toByteArray()
            }
            Screenshot(encoded, "image/jpeg", viewport.width, viewport.height)
        } finally {
            composed?.recycle()
            source.recycle()
        }
    }

    private fun mainDisplayViewport(): Viewport {
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = appContext.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) return Viewport(bounds.width(), bounds.height())
        }
        @Suppress("DEPRECATION")
        val metrics = appContext.resources.displayMetrics
        return Viewport(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
    }

    private suspend fun captureMain(): Screenshot = withContext(Dispatchers.IO) {
        val bitmap = checkNotNull(ParcelFileDescriptor.AutoCloseInputStream(bridge.captureMain()).use(::decodeScreencap)) {
            localizedText("主屏截图数据无效", "Invalid main-screen screenshot data.")
        }
        try {
            val encoded = ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, SCREENSHOT_JPEG_QUALITY, output)) {
                    localizedText("主屏截图压缩失败", "Main-screen screenshot compression failed.")
                }
                output.toByteArray()
            }
            Screenshot(encoded, "image/jpeg", bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    /** Root 端优先返回原始像素，像素格式特殊时返回 PNG，用开头几个字节区分。 */
    private fun decodeScreencap(input: InputStream): Bitmap? {
        val header = RawScreencap.readHeader(input) ?: return null
        if (!RawScreencap.isSupported(header)) {
            return BitmapFactory.decodeStream(SequenceInputStream(ByteArrayInputStream(header), input))
        }
        val frame = RawScreencap.read(header, input) ?: return null
        return Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(false)
            copyPixelsFromBuffer(frame.pixels)
        }
    }
}
