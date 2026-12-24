package xyz.chouxuewei.mobile_agent.device.accessibility

import xyz.chouxuewei.mobile_agent.core.localizedText
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import xyz.chouxuewei.mobile_agent.core.GestureStroke
import xyz.chouxuewei.mobile_agent.core.NodeRef
import xyz.chouxuewei.mobile_agent.core.NodeBounds
import xyz.chouxuewei.mobile_agent.core.NodeActionKind
import xyz.chouxuewei.mobile_agent.core.NodeSnapshot
import xyz.chouxuewei.mobile_agent.core.TextInputMode
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AccessibilityWindowTarget(
    val id: Int,
    val bounds: Rect,
    val packageName: String?,
)

data class AccessibilityWindowCapture(
    val bitmap: Bitmap,
    val target: AccessibilityWindowTarget,
)

class AccessibilityScreenshotException(
    val errorCode: Int,
) : IllegalStateException(localizedText("窗口截图失败，系统错误码：$errorCode", "Window screenshot failed; system error code: $errorCode")) {
    val isRateLimited: Boolean
        get() = errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
}

/**
 * 系统限制截图频率（Android 11 每秒一次，之后约 333 毫秒一次），桌面桥预览与识别共用这个配额。
 * 被拒绝的请求不会重置计时，因此短间隔轮询可以在配额恢复后立刻拿到画面。
 */
internal suspend fun <T> retryRateLimitedScreenshot(capture: suspend () -> T): T {
    repeat(SCREENSHOT_RETRIES) {
        try {
            return capture()
        } catch (error: AccessibilityScreenshotException) {
            if (!error.isRateLimited) throw error
            delay(SCREENSHOT_RETRY_DELAY_MS)
        }
    }
    return capture()
}

private const val SCREENSHOT_RETRIES = 11
private const val SCREENSHOT_RETRY_DELAY_MS = 100L
private const val CALLBACK_TIMEOUT_MS = 5_000L

/** 追加文字时的完整内容。占位提示不是用户输入；密码框只能读到掩码，拼上去会改坏原密码。 */
internal fun resultingInputText(
    current: String?,
    showingHint: Boolean,
    password: Boolean,
    text: String,
    mode: TextInputMode,
): String {
    val existing = if (mode == TextInputMode.REPLACE || showingHint) "" else current.orEmpty()
    require(!password || existing.isEmpty()) {
        localizedText("密码框的原内容不可读取，无法追加；请改用覆盖输入", "The existing password cannot be read, so text cannot be appended. Replace the whole value instead.")
    }
    return existing + text
}

class AgentAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var connected: AgentAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() { connected = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) xyz.chouxuewei.mobile_agent.device.adguard.AdGuardEngine.onAccessibilityEvent(this, event)
    }
    override fun onInterrupt() = Unit
    override fun onDestroy() { if (connected === this) connected = null; super.onDestroy() }

    /** 每次重新取目标显示的节点，不缓存 Android 节点或退回主屏窗口。 */
    private fun nodes(displayId: Int, windowId: Int? = null): List<AccessibilityNodeInfo> {
        if (Build.VERSION.SDK_INT < 30 || displayId < 0) throw IllegalStateException(localizedText("无有效的显示目标", "No valid display target."))
        // 浏览器节点可能来自系统缓存；每次识别必须重新读取，不能把上次的占位文字当成当前输入。
        if (Build.VERSION.SDK_INT >= 33) clearCache()
        val result = mutableListOf<AccessibilityNodeInfo>()
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        val windows = windowsOnAllDisplays.get(displayId).orEmpty()
        for (window in windows) {
            if (windowId == null || window.id == windowId) window.root?.let(pending::addLast)
            window.recycle()
        }
        while (pending.isNotEmpty() && result.size < 2000) {
            val node = pending.removeFirst()
            result += node
            for (index in 0 until node.childCount) node.getChild(index)?.let(pending::addLast)
        }
        pending.forEach { it.recycle() }
        return result
    }

    fun snapshot(displayId: Int, windowId: Int? = null): List<NodeSnapshot> {
        val nodes = nodes(displayId, windowId)
        try {
            return nodes.mapNotNull { node ->
                if (!node.isVisibleToUser || (node.text.isNullOrBlank() &&
                        node.contentDescription.isNullOrBlank() && !node.isEditable &&
                        !node.isClickable && !node.isLongClickable && !node.isScrollable)) return@mapNotNull null
                val bounds = Rect().also(node::getBoundsInScreen)
                // 少数 WebView 与列表项会上报左右颠倒的矩形；一个坏节点不能让整次识别失败。
                if (bounds.right < bounds.left || bounds.bottom < bounds.top) return@mapNotNull null
                NodeSnapshot(
                    ref = node.reference(bounds),
                    bounds = NodeBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
                    text = node.text?.toString(),
                    contentDescription = node.contentDescription?.toString(),
                    className = node.className?.toString(),
                    packageName = node.packageName?.toString(),
                    editable = node.isEditable,
                    focused = node.isFocused,
                    enabled = node.isEnabled,
                    visible = node.isVisibleToUser,
                    viewId = node.viewIdResourceName,
                    hintText = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString() else null,
                    clickable = node.isClickable,
                    longClickable = node.isLongClickable,
                    scrollable = node.isScrollable,
                    selected = node.isSelected,
                    checkable = node.isCheckable,
                    checked = node.isChecked,
                    supportedActions = node.actionList.mapNotNull { actionKind(it.id) }.toSet(),
                )
                }
        } finally { nodes.forEach { it.recycle() } }
    }

    /**
     * 悬浮助手可能暂时取得系统焦点，因此不能只依赖 isFocused。
     * 默认排除自身窗口，再按“焦点、活动、层级”选择应用窗口；桌面桥可显式包含本 App。
     */
    fun focusedApplicationWindow(displayId: Int, excludeOwnPackage: Boolean = true): AccessibilityWindowTarget? {
        if (Build.VERSION.SDK_INT < 30 || displayId < 0) throw IllegalStateException(localizedText("无有效的显示目标", "No valid display target."))
        val windows = windowsOnAllDisplays.get(displayId).orEmpty()
        return try {
            windows.mapIndexedNotNull { index, window ->
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapIndexedNotNull null
                val root = window.root ?: return@mapIndexedNotNull null
                val targetPackage = try {
                    root.packageName?.toString()
                } finally {
                    root.recycle()
                }
                if (excludeOwnPackage && targetPackage == packageName) return@mapIndexedNotNull null
                val bounds = Rect().also(window::getBoundsInScreen)
                if (bounds.isEmpty) return@mapIndexedNotNull null
                val priority = (if (window.isFocused) 4 else 0) + (if (window.isActive) 2 else 0)
                Triple(
                    priority,
                    -index,
                    AccessibilityWindowTarget(window.id, bounds, targetPackage),
                )
            }.maxWithOrNull(compareBy<Triple<Int, Int, AccessibilityWindowTarget>> { it.first }
                .thenBy { it.second })?.third
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    /** Android 14 起可直接截取目标窗口；其它悬浮层不会进入返回的像素。 */
    suspend fun captureWindow(target: AccessibilityWindowTarget): AccessibilityWindowCapture {
        if (Build.VERSION.SDK_INT < 34) throw IllegalStateException(localizedText("窗口截图需要 Android 14 或更高版本", "Window screenshots require Android 14 or later."))
        val result = awaitScreenshot { callback -> takeScreenshotOfWindow(target.id, mainExecutor, callback) }
        val buffer = result.hardwareBuffer
        return try {
            AccessibilityWindowCapture(decodeHardwareBuffer(result), target)
        } finally {
            buffer.close()
        }
    }

    /** Android 11 起可截取整块显示，包含状态栏与悬浮层；系统对同一窗口/显示有最短间隔限制。 */
    suspend fun captureDisplay(displayId: Int): Bitmap {
        if (Build.VERSION.SDK_INT < 30) throw IllegalStateException(localizedText("屏幕截图需要 Android 11 或更高版本", "Display screenshots require Android 11 or later."))
        val result = awaitScreenshot { callback -> takeScreenshot(displayId, mainExecutor, callback) }
        val buffer = result.hardwareBuffer
        return try {
            decodeHardwareBuffer(result)
        } finally {
            buffer.close()
        }
    }

    /** 系统偶尔不回调（例如服务正在重连）；没有上限会让设备会话的锁一直被占用。 */
    @RequiresApi(30)
    private suspend fun awaitScreenshot(request: (TakeScreenshotCallback) -> Unit): ScreenshotResult =
        withTimeoutOrNull(CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                request(object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        continuation.resume(screenshot) { _, abandoned, _ -> abandoned.hardwareBuffer.close() }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(AccessibilityScreenshotException(errorCode))
                        }
                    }
                })
            }
        } ?: throw IllegalStateException(localizedText("系统没有返回截图", "The system did not return a screenshot."))

    @RequiresApi(30)
    private suspend fun decodeHardwareBuffer(result: ScreenshotResult): Bitmap =
        withContext(Dispatchers.Default) {
            val hardwareBitmap = checkNotNull(Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)) {
                localizedText("系统返回的截图格式不受支持", "The screenshot format returned by the system is unsupported.")
            }
            try {
                checkNotNull(hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)) {
                    localizedText("截图无法转换为可编码图片", "The screenshot could not be converted to an encodable image.")
                }
            } finally {
                hardwareBitmap.recycle()
            }
        }

    /** 全局导航动作（Home/Back/Recents），不依赖坐标和节点。 */
    fun globalAction(actionId: Int): Boolean = performGlobalAction(actionId)

    /** 退化为单点的轨迹在系统层就是一次按下；durationMs≈60 为点击，更长为长按。 */
    suspend fun tapAt(displayId: Int, x: Int, y: Int, durationMs: Long) {
        require(durationMs in 1..10_000) { localizedText("点击时长参数无效", "Invalid tap duration.") }
        val builder = GestureDescription.Builder()
        if (Build.VERSION.SDK_INT >= 30) builder.setDisplayId(displayId)
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            lineTo(x.toFloat(), y.toFloat())
        }
        builder.addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
        dispatchAndAwait(
            builder.build(), durationMs,
            cancelled = localizedText("目标应用取消了点击手势", "The target app cancelled the tap gesture."),
            rejected = localizedText("系统未接受点击手势", "The system did not accept the tap gesture."),
        )
    }

    /** 只有系统确认手势完整执行才返回；被拒绝、被取消或迟迟没有回调都按失败处理。 */
    private suspend fun dispatchAndAwait(gesture: GestureDescription, durationMs: Long, cancelled: String, rejected: String) {
        withTimeoutOrNull(durationMs + CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val accepted = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resumeWithException(IllegalStateException(cancelled))
                    }
                }, null)
                if (!accepted && continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException(rejected))
                }
            }
        } ?: throw IllegalStateException(localizedText("系统没有确认手势是否完成", "The system did not confirm whether the gesture completed."))
    }

    fun writeText(displayId: Int, text: String, nodeRef: NodeRef?, mode: TextInputMode) {
        require(text.length <= 500) { localizedText("输入限制为 500 字符", "Input is limited to 500 characters.") }
        val nodes = nodes(displayId)
        try {
            val editable = nodes.filter { it.isEditable && it.isEnabled && it.isVisibleToUser }
            val requested = nodeRef?.let { expected ->
                val matches = editable.filter { it.reference() == expected }
                require(matches.size == 1) {
                    localizedText("目标节点已失效、不是唯一匹配或不可编辑", "The target node expired, is not unique, or is not editable.")
                }
                matches.single()
            }
            val target = requested ?: editable.singleOrNull { it.isFocused } ?: editable.singleOrNull()
            checkNotNull(target) { localizedText("目标显示没有唯一可编辑节点，请先点选输入框", "The target display has no unique editable node. Tap a text field first.") }
            val value = resultingInputText(
                current = target.text?.toString(),
                showingHint = Build.VERSION.SDK_INT >= 26 && target.isShowingHintText,
                password = target.isPassword,
                text = text,
                mode = mode,
            )
            require(value.length <= 2_000) { localizedText("输入后的总文本不能超过 2000 字符", "The resulting text cannot exceed 2000 characters.") }
            check(target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            })) { localizedText("目标应用不支持节点文本输入", "The target app does not support node-based text input.") }
        } finally { nodes.forEach { it.recycle() } }
    }

    fun performNodeAction(displayId: Int, nodeRef: NodeRef, action: NodeActionKind) {
        require(action != NodeActionKind.SET_TEXT) { localizedText("文本输入必须使用 input_text", "Text input must use input_text.") }
        val nodes = nodes(displayId)
        try {
            val matches = nodes.filter { it.isEnabled && it.isVisibleToUser && it.reference() == nodeRef }
            require(matches.size == 1) { localizedText("目标节点已失效或不是唯一匹配", "The target node expired or is not a unique match.") }
            val actionId = actionId(action)
            check(matches.single().performAction(actionId)) { localizedText("目标节点不支持 ${action.name.lowercase()}", "The target node does not support ${action.name.lowercase()}.") }
        } finally { nodes.forEach { it.recycle() } }
    }

    suspend fun performGesture(displayId: Int, strokes: List<GestureStroke>) {
        if (Build.VERSION.SDK_INT < 30) throw IllegalArgumentException(localizedText("复杂手势需要 Android 11 或更高版本", "Complex gestures require Android 11 or later."))
        require(strokes.isNotEmpty() && strokes.size <= 10) { localizedText("一次手势需要 1 到 10 条轨迹", "A gesture requires 1 to 10 paths.") }
        require(strokes.sumOf { it.points.size } <= 500) { localizedText("一次手势最多允许 500 个轨迹点", "A gesture may contain at most 500 points.") }
        require(strokes.maxOf { it.startTimeMs + it.durationMs } <= 10_000) { localizedText("一次手势最长为 10 秒", "A gesture can last at most 10 seconds.") }
        val builder = GestureDescription.Builder().setDisplayId(displayId)
        strokes.forEach { stroke ->
            val path = Path().apply {
                moveTo(stroke.points.first().x.toFloat(), stroke.points.first().y.toFloat())
                stroke.points.drop(1).forEach { point -> lineTo(point.x.toFloat(), point.y.toFloat()) }
            }
            builder.addStroke(GestureDescription.StrokeDescription(
                path,
                stroke.startTimeMs,
                stroke.durationMs,
            ))
        }
        dispatchAndAwait(
            builder.build(), strokes.maxOf { it.startTimeMs + it.durationMs },
            cancelled = localizedText("目标应用取消了复杂手势", "The target app cancelled the complex gesture."),
            rejected = localizedText("系统未接受复杂手势", "The system did not accept the complex gesture."),
        )
    }

    private fun actionKind(actionId: Int): NodeActionKind? = when (actionId) {
        AccessibilityNodeInfo.ACTION_CLICK -> NodeActionKind.CLICK
        AccessibilityNodeInfo.ACTION_LONG_CLICK -> NodeActionKind.LONG_CLICK
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> NodeActionKind.SCROLL_FORWARD
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> NodeActionKind.SCROLL_BACKWARD
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id -> NodeActionKind.SCROLL_UP
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id -> NodeActionKind.SCROLL_DOWN
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id -> NodeActionKind.SCROLL_LEFT
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id -> NodeActionKind.SCROLL_RIGHT
        AccessibilityNodeInfo.ACTION_SET_TEXT -> NodeActionKind.SET_TEXT
        else -> null
    }

    private fun actionId(action: NodeActionKind): Int = when (action) {
        NodeActionKind.CLICK -> AccessibilityNodeInfo.ACTION_CLICK
        NodeActionKind.LONG_CLICK -> AccessibilityNodeInfo.ACTION_LONG_CLICK
        NodeActionKind.SCROLL_FORWARD -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        NodeActionKind.SCROLL_BACKWARD -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        NodeActionKind.SCROLL_UP -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
        NodeActionKind.SCROLL_DOWN -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        NodeActionKind.SCROLL_LEFT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
        NodeActionKind.SCROLL_RIGHT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
        NodeActionKind.SET_TEXT -> AccessibilityNodeInfo.ACTION_SET_TEXT
    }

    private fun AccessibilityNodeInfo.reference(bounds: Rect = Rect().also(::getBoundsInScreen)): NodeRef {
        val inputIdentity = if (isEditable) {
            val platformId = if (Build.VERSION.SDK_INT >= 33) uniqueId?.takeIf { it.isNotBlank() } else null
            platformId?.let { "platform:$it" } ?: inputPathIdentity()
        } else null
        return NodeReference.create(
            windowId = windowId,
            viewId = viewIdResourceName,
            packageName = packageName?.toString(),
            className = className?.toString(),
            left = bounds.left,
            top = bounds.top,
            right = bounds.right,
            bottom = bounds.bottom,
            uniqueId = inputIdentity,
        )
    }

    /** Bind editable nodes to their window's hierarchy when layout growth changes their bounds. */
    private fun AccessibilityNodeInfo.inputPathIdentity(): String? {
        val path = ArrayDeque<Int>()
        var current = this
        var ownsCurrent = false
        try {
            repeat(50) {
                val parent = current.parent ?: return "path:${path.joinToString("/")}"
                var index = -1
                var retainParent = false
                try {
                    if (parent.childCount > 2000) return null
                    for (candidateIndex in 0 until parent.childCount) {
                        val child = parent.getChild(candidateIndex) ?: continue
                        try {
                            if (child == current) {
                                if (index != -1) return null
                                index = candidateIndex
                            }
                        } finally { child.recycle() }
                    }
                    if (index == -1) return null
                    retainParent = true
                } finally {
                    if (!retainParent) parent.recycle()
                }
                path.addFirst(index)
                if (ownsCurrent) current.recycle()
                current = parent
                ownsCurrent = true
            }
            return null
        } finally {
            if (ownsCurrent) current.recycle()
        }
    }
}
