package xyz.chouxuewei.mobile_agent.substitution

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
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
import kotlinx.coroutines.launch
import xyz.chouxuewei.mobile_agent.core.substitution.SideTimer
import xyz.chouxuewei.mobile_agent.core.substitution.TimerSide
import xyz.chouxuewei.mobile_agent.data.SubstitutionTimerRepository
import kotlin.math.abs

/**
 * 替身计时悬浮窗：小胶囊、FLAG_NOT_FOCUSABLE 不抢游戏触控，
 * 拖动可重新定位并持久化。倒计时只显示"推测恢复"——不保证游戏内真实状态。
 */
class SubstitutionOverlay(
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
    private var shown = false
    private var savedX: Int? = null
    private var savedY: Int? = null
    /** 悬浮窗当前屏幕矩形（投影帧自遮挡判定用）；隐藏时为 null。 */
    @Volatile var screenRect: Rect? = null
        private set
    /** 发布 screenRect 时的屏幕尺寸（宽、高像素）。 */
    @Volatile var displaySize = IntArray(2)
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
            // 默认位置避开左上豆排区：x=16dp、y=屏高 30%
            // （MediaProjection 会截到自家悬浮窗，压豆排会污染读数）
            x = savedX ?: dp(16)
            y = savedY ?: (context.resources.displayMetrics.heightPixels * 0.3f).toInt()
        }
        view = container
        params = p
        shown = true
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
                shown = false
                view = null; params = null
                enemyText = null; selfText = null; statusText = null
                sideLeftBtn = null; sideRightBtn = null; pauseBtn = null
                markMissedBtn = null; markWrongBtn = null
                xyz.chouxuewei.mobile_agent.core.AgentLog.e("SubTimer", t) {
                    "overlay attach failed"
                }
            }
    }

    fun hide() {
        if (!shown) return
        shown = false
        screenRect = null
        view?.let { runCatching { windows.removeView(it) } }
        view = null; params = null
        enemyText = null; selfText = null; statusText = null
        sideLeftBtn = null; sideRightBtn = null; pauseBtn = null
        markMissedBtn = null; markWrongBtn = null
    }

    fun updateTimers(
        self: SideTimer, enemy: SideTimer, showSelf: Boolean,
        paused: Boolean, monitoring: Boolean, selfDots: Int, enemyDots: Int,
        captureAlive: Boolean = true, hudOk: Boolean = true,
        overlayOverlap: Boolean = false,
    ) {
        val now = SystemClock.elapsedRealtime()
        this.paused = paused
        enemyText?.text = timerText("敌方", enemy, now)
        selfText?.apply {
            visibility = if (showSelf) View.VISIBLE else View.GONE
            text = timerText("我方", self, now)
        }
        // 状态行带实时读数：豆|两侧各是多少一眼可见——数字跟着画面动
        // 就是"正在识别"的证据，比任何状态文案都直观。
        // "没有帧"与"有帧但识别无效"是两个独立状态，不混成一个条件。
        fun dots(c: Int) = if (c < 0) "-" else "$c"
        statusText?.text = when {
            overlayOverlap -> "悬浮窗遮挡豆排——请拖动移开"
            paused -> "已暂停 · 点「开启」恢复"
            !monitoring -> "等待进入游戏"
            !captureAlive -> "画面中断，等待恢复"
            !hudOk -> "识别不稳定/等待战斗画面"
            enemy.altEndAtMs != null || self.altEndAtMs != null -> "⚠ 候选冲突"
            else -> "监视中 · 豆${dots(selfDots)}|${dots(enemyDots)}"
        }
        pauseBtn?.apply {
            text = if (paused) "开启" else "暂停"
            setTextColor(if (paused) 0xFF81C784.toInt() else 0xFF90CAF9.toInt())
        }
    }

    private fun timerText(label: String, timer: SideTimer, nowMs: Long): String = when {
        !timer.active -> "$label 未知"
        timer.remaining(nowMs) <= 0 -> "$label 推测已恢复"
        else -> "$label " + buildString {
            if (timer.uncertain) append('≈')
            append("%.1f".format(timer.remaining(nowMs) / 1000f)).append('s')
            if (timer.suspected) append('?')
            timer.altEndAtMs?.let { alt ->
                append(" (备选 %.1fs)".format((alt - nowMs).coerceAtLeast(0) / 1000f))
            }
        }
    }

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
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (!dragging && abs(dx) + abs(dy) > dp(6)) dragging = true
                    if (dragging) {
                        p.x = startX + dx.toInt()
                        p.y = startY + dy.toInt()
                        windows.updateViewLayout(root, p)
                    }
                    dragging
                }
                MotionEvent.ACTION_UP -> {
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
        screenRect = Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
        v.context.resources.displayMetrics.let { displaySize = intArrayOf(it.widthPixels, it.heightPixels) }
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    fun destroy() = hide()
}
