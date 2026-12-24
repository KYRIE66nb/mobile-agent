package xyz.chouxuewei.mobile_agent.substitution

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import xyz.chouxuewei.mobile_agent.core.substitution.SideTimer
import xyz.chouxuewei.mobile_agent.core.substitution.TimerSide
import xyz.chouxuewei.mobile_agent.data.SubstitutionTimerRepository
import kotlin.math.abs

/** 当前方向的真实屏幕宽高（含状态栏/导航栏/刘海）——与投影帧、窗口屏幕坐标同口径。 */
@Suppress("DEPRECATION")
internal fun WindowManager.realScreenSize(): Point = Point().also(defaultDisplay::getRealSize)

/** 悬浮窗左上角的一个坐标收进屏幕：整块可见；窗口比屏幕还大时贴左/上边。 */
internal fun clampToScreen(pos: Int, windowSize: Int, screenSize: Int): Int =
    pos.coerceIn(0, (screenSize - windowSize).coerceAtLeast(0))

/**
 * 悬浮窗屏幕矩形与同一时刻的屏幕尺寸。必须作为一个整体发布：采集线程会并发读，
 * 旋转瞬间矩形和尺寸各取一半会把遮挡区映射到错误的豆格上。
 */
internal data class OverlayBounds(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val screenW: Int, val screenH: Int,
) {
    /** 映射到投影帧坐标；屏幕与帧方向不一致时不臆测，返回 null。 */
    fun inFrame(frameW: Int, frameH: Int): IntArray? {
        if (screenW <= 0 || screenH <= 0 || (screenW > screenH) != (frameW > frameH)) return null
        val sx = frameW.toFloat() / screenW; val sy = frameH.toFloat() / screenH
        return intArrayOf(
            (left * sx).toInt(), (top * sy).toInt(), (right * sx).toInt(), (bottom * sy).toInt(),
        )
    }
}

internal fun timerText(label: String, timer: SideTimer, nowMs: Long): String {
    val alt = timer.altRemaining(nowMs)
    return when {
        !timer.active -> "$label 未知"
        timer.remaining(nowMs) > 0 -> "$label " + buildString {
            if (timer.uncertain) append('≈')
            append("%.1f".format(timer.remaining(nowMs) / 1000f)).append('s')
            if (timer.suspected) append('?')
            if (alt > 0) append(" (备选 %.1fs)".format(alt / 1000f))
        }
        // 冷却中又掉过一豆：主计时到期不代表替身可用，备选还没到就不能说"已恢复"
        alt > 0 -> "$label 备选 %.1fs?".format(alt / 1000f)
        else -> "$label 推测已恢复"
    }
}

/**
 * 替身计时悬浮窗：小胶囊、FLAG_NOT_FOCUSABLE 不抢游戏触控，
 * 拖动可重新定位并持久化。倒计时只显示"推测恢复"——不保证游戏内真实状态。
 * 除 [bounds] 外只在主线程访问。
 */
internal class SubstitutionOverlay(
    private val context: Context,
    private val repo: SubstitutionTimerRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val windows = context.getSystemService(WindowManager::class.java)
    private var view: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var enemyText: TextView? = null
    private var selfText: TextView? = null
    private var statusText: TextView? = null
    private var sideLeftBtn: TextView? = null
    private var sideRightBtn: TextView? = null
    private var pauseBtn: TextView? = null
    private var markMissedBtn: TextView? = null
    private var markWrongBtn: TextView? = null
    private var swapSides = false
    private var diagEnabled = false
    private var paused = false
    private var savedX: Int? = null
    private var savedY: Int? = null
    /** 当前屏幕尺寸；显示、旋转、开始拖动时刷新，避免逐次刷新都去查系统。 */
    private var screen = Point()
    val shown: Boolean get() = view != null
    /** 悬浮窗当前位置（投影帧自遮挡判定用）；隐藏时为 null。 */
    @Volatile var bounds: OverlayBounds? = null
        private set

    init {
        scope.launch { repo.config.collect {
            savedX = it.overlayX; savedY = it.overlayY
            swapSides = it.swapSides
            diagEnabled = it.diagnosticsEnabled
            updateSideButtons()
            updateDiagButtons()
        } }
    }

    fun show() {
        if (shown) return
        if (!android.provider.Settings.canDrawOverlays(context)) {
            xyz.chouxuewei.mobile_agent.core.AgentLog.w("SubTimer") {
                "overlay skipped: SYSTEM_ALERT_WINDOW not granted"
            }
            return
        }
        val container = buildView()
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        container.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        place(p, container.measuredWidth, container.measuredHeight)
        view = container
        params = p
        runCatching { windows.addView(container, p) }
            .onSuccess {
                container.post { publishRect() }
                container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    container.post { publishRect() }
                }
                xyz.chouxuewei.mobile_agent.core.AgentLog.i("SubTimer") {
                    "overlay attached at ${p.x},${p.y}"
                }
            }
            .onFailure { t ->
                dropViews()
                xyz.chouxuewei.mobile_agent.core.AgentLog.e("SubTimer", t) {
                    "overlay attach failed"
                }
            }
    }

    fun hide() {
        val v = view ?: return
        runCatching { windows.removeView(v) }
        dropViews()
    }

    private fun dropViews() {
        view = null; params = null; bounds = null
        enemyText = null; selfText = null; statusText = null
        sideLeftBtn = null; sideRightBtn = null; pauseBtn = null
        markMissedBtn = null; markWrongBtn = null
    }

    /**
     * 把保存的（或默认）位置落到当前屏幕内。旧版允许拖出屏幕并照存，横屏存的坐标在竖屏
     * 也可能越界——不收回来用户就再也看不到悬浮窗，也没有重置入口。
     */
    private fun place(p: WindowManager.LayoutParams, width: Int, height: Int) {
        screen = windows.realScreenSize()
        // 默认位置避开左上豆排区：x=16dp、y=屏高 30%
        // （MediaProjection 会截到自家悬浮窗，压豆排会污染读数）
        p.x = clampToScreen(savedX ?: dp(16), width, screen.x)
        p.y = clampToScreen(savedY ?: (screen.y * 0.3f).toInt(), height, screen.y)
    }

    /** 屏幕旋转/尺寸变化：按新屏幕重新落位。 */
    fun onDisplayChanged() {
        val v = view ?: return
        val p = params ?: return
        place(p, v.width, v.height)
        runCatching { windows.updateViewLayout(v, p) }
    }

    /**
     * 强制重绘一次。虚拟屏只在画面有变化时才出帧，静止画面（加载页卡住）会让帧流静默；
     * 悬浮窗自身重绘能逼出一帧，用来区分"画面没动"和"采集断了"。
     */
    fun nudge() { view?.invalidate() }

    fun updateTimers(
        self: SideTimer, enemy: SideTimer, now: Long, showSelf: Boolean,
        paused: Boolean, monitoring: Boolean, selfDots: Int, enemyDots: Int,
        captureAlive: Boolean, hudOk: Boolean, overlayOverlap: Boolean,
    ) {
        this.paused = paused
        enemyText?.show(timerText("敌方", enemy, now))
        selfText?.apply {
            visibility = if (showSelf) View.VISIBLE else View.GONE
            show(timerText("我方", self, now))
        }
        // 状态行带实时读数：豆|两侧各是多少一眼可见——数字跟着画面动
        // 就是"正在识别"的证据，比任何状态文案都直观。
        // "没有帧"与"有帧但识别无效"是两个独立状态，不混成一个条件。
        fun dots(c: Int) = if (c < 0) "-" else "$c"
        val status = when {
            overlayOverlap -> "悬浮窗遮挡豆排——请拖动移开"
            paused -> "已暂停 · 点「开启」恢复"
            !monitoring -> "等待进入游戏"
            !captureAlive -> "画面中断，等待恢复"
            !hudOk -> "识别不稳定/等待战斗画面"
            enemy.altRemaining(now) > 0 || self.altRemaining(now) > 0 -> "⚠ 候选冲突"
            else -> "监视中 · 豆${dots(selfDots)}|${dots(enemyDots)}"
        }
        statusText?.show(status)
        pauseBtn?.apply {
            show(if (paused) "开启" else "暂停")
            setTextColor(if (paused) 0xFF81C784.toInt() else 0xFF90CAF9.toInt())
        }
        // 拖动/旋转只移动窗口、不触发布局回调，借刷新节拍校正遮挡矩形
        publishRect()
    }

    /** WRAP_CONTENT 的 TextView 每次 setText 都触发整窗 relayout + 重绘，内容没变就不碰。 */
    private fun TextView.show(value: String) { if (text.toString() != value) text = value }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildView(): View {
        val pad = dp(8)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad * 2, pad, pad * 2, pad)
            background = GradientDrawable().apply {
                setColor(0xCC101318.toInt())
                cornerRadius = dp(12).toFloat()
            }
        }
        enemyText = TextView(context).apply {
            setTextColor(0xFFFF7043.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            text = "敌方 未知"
        }
        selfText = TextView(context).apply {
            setTextColor(0xFF81C784.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            text = "我方 未知"
        }
        statusText = TextView(context).apply {
            setTextColor(0xFFB0BEC5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            text = "监视中"
        }
        // 选边：我方在屏幕哪边点哪边——当前边高亮，换边即重选
        val sideRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
            addView(TextView(context).apply {
                text = "我方位置"
                setTextColor(0xFFB0BEC5.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setPadding(0, 0, dp(6), 0)
            })
            sideLeftBtn = sideSegment("左") { SubstitutionTimerCoordinator.setPlayerSide(true) }
            sideRightBtn = sideSegment("右") { SubstitutionTimerCoordinator.setPlayerSide(false) }
            addView(sideLeftBtn)
            addView(sideRightBtn)
        }
        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            // 暂停/开启单键切换：文案跟状态走，一眼看出现在在不在跑
            pauseBtn = smallButton("暂停") {
                if (paused) SubstitutionTimerCoordinator.resume()
                else SubstitutionTimerCoordinator.pause()
            } as TextView
            addView(pauseBtn)
            addView(smallButton("重置") {
                SubstitutionTimerCoordinator.resetTimers()
            })
            // 诊断标记（仅开启诊断模式时显示）："刚才漏了"/"刚才错了"——
            // 保存最近观察上下文供离线回放，本地留存不上传
            markMissedBtn = smallButton("漏了") {
                SubstitutionTimerCoordinator.markDiag("missed")
            } as TextView
            markWrongBtn = smallButton("错了") {
                SubstitutionTimerCoordinator.markDiag("wrong")
            } as TextView
            addView(markMissedBtn)
            addView(markWrongBtn)
            updateDiagButtons()
        }
        updateSideButtons()
        root.addView(enemyText)
        root.addView(selfText)
        root.addView(statusText)
        root.addView(sideRow)
        root.addView(controls)

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var dragging = false
        root.setOnTouchListener { _, ev ->
            val p = params ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = p.x; startY = p.y; dragging = false
                    screen = windows.realScreenSize()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (!dragging && abs(dx) + abs(dy) > dp(6)) dragging = true
                    if (dragging) {
                        p.x = clampToScreen(startX + dx.toInt(), root.width, screen.x)
                        p.y = clampToScreen(startY + dy.toInt(), root.height, screen.y)
                        windows.updateViewLayout(root, p)
                    }
                    dragging
                }
                // CANCEL（系统手势打断拖动）时窗口已经挪过去了，同样要保存
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        scope.launch { repo.saveOverlayPosition(p.x, p.y) }
                    }
                    publishRect()
                    dragging
                }
                else -> false
            }
        }
        return root
    }

    private fun smallButton(label: String, onClick: () -> Unit): View =
        TextView(context).apply {
            text = label
            setTextColor(0xFF90CAF9.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener { onClick() }
        }

    private fun sideSegment(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(12), dp(3), dp(12), dp(3))
            setOnClickListener { onClick() }
        }

    private fun updateSideButtons() {
        fun TextView?.style(active: Boolean) = this?.apply {
            setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFF8A97A5.toInt())
            background = GradientDrawable().apply {
                setColor(if (active) 0xFF1976D2.toInt() else 0x33FFFFFF)
                cornerRadius = dp(6).toFloat()
            }
        }
        // swapSides=true 表示我方读右槽——高亮跟随配置
        sideLeftBtn.style(!swapSides)
        sideRightBtn.style(swapSides)
    }

    private fun updateDiagButtons() {
        val vis = if (diagEnabled) View.VISIBLE else View.GONE
        markMissedBtn?.visibility = vis
        markWrongBtn?.visibility = vis
    }

    /** 发布悬浮窗屏幕矩形与屏尺寸——服务侧用它判断投影帧是否被自家悬浮窗遮挡。 */
    private fun publishRect() {
        val v = view ?: return
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        bounds = OverlayBounds(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height, screen.x, screen.y)
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    fun destroy() {
        hide()
        scope.cancel()
    }
}
