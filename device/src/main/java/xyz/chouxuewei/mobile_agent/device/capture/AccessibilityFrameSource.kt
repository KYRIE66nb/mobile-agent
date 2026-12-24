package xyz.chouxuewei.mobile_agent.device.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import xyz.chouxuewei.mobile_agent.device.accessibility.AccessibilityWindowTarget
import xyz.chouxuewei.mobile_agent.device.accessibility.AgentAccessibilityService
import xyz.chouxuewei.mobile_agent.device.accessibility.AccessibilityScreenshotException

/** 系统对同一窗口的截图限速为 333ms（按上次受理时刻算），多留的余量吸收 binder 往返抖动。 */
private const val WINDOW_SCREENSHOT_INTERVAL_MS = 345L

/**
 * 截图成功后距下次请求的等待：贴着系统限速走。请求早了会被拒并多等一轮重试，
 * 实际间隔拖到 400ms 以上，超过格级记忆时长后单帧遮挡就会让整行不可读。
 */
internal fun screenshotDelayMs(sinceRequestMs: Long): Long =
    (WINDOW_SCREENSHOT_INTERVAL_MS - sinceRequestMs).coerceIn(0, WINDOW_SCREENSHOT_INTERVAL_MS)

/**
 * 无障碍截屏帧源：与 MediaProjection 完全独立的两条通路，系统录屏抢占
 * 投影令牌时不受影响。用 takeScreenshotOfWindow 只截游戏窗口——悬浮层
 * （计时胶囊、录屏控制条）不会进入像素，反而比投影更干净。
 *
 * 帧率受系统截屏限速（约 3fps），足够豆槽检测但远低于投影——
 * 只做降级通道，不做主通道。
 *
 * @param wanted 当前是否需要帧；false 时只低频空转，不查窗口也不截图
 */
class AccessibilityFrameSource(
    private val svc: AgentAccessibilityService,
    private val displayId: Int,
    private val gamePackage: String,
    private val wanted: () -> Boolean,
    private val onFrame: (FrameAccess) -> Unit,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val displays = svc.getSystemService(DisplayManager::class.java)

    fun start() {
        scope.launch {
            var failures = 0
            while (isActive) {
                if (!wanted()) { delay(400); continue }
                try {
                    val target = findGameWindow()
                    val screen = screenSize()
                    if (target == null || screen == null) { delay(400); continue }
                    val requestedAt = SystemClock.elapsedRealtime()
                    val capture = svc.captureWindow(target)
                    val access = BitmapFrameAccess(capture.bitmap, capture.target.bounds, screen.x, screen.y)
                    try {
                        onFrame(access)
                    } catch (t: Throwable) {
                        android.util.Log.e(TAG, "frame callback threw, frame dropped", t)
                    } finally {
                        capture.bitmap.recycle()
                    }
                    failures = 0
                    delay(screenshotDelayMs(SystemClock.elapsedRealtime() - requestedAt))
                } catch (e: CancellationException) {
                    throw e // stop() 引起的正常结束，不是截图失败
                } catch (e: AccessibilityScreenshotException) {
                    // 截屏失败（窗口不可见/限速/后台）是常态，重试即可——
                    // 帧流饥饿的升级裁决归服务侧看门狗，这里绝不自裁会话
                    failures++
                    delay(if (e.isRateLimited) 320 else 600)
                } catch (t: Throwable) {
                    failures++
                    if (failures % 30 == 1) {
                        android.util.Log.e(TAG, "screenshot failed x$failures", t)
                    }
                    delay(600)
                }
            }
        }
    }

    fun stop() = scope.cancel()

    /**
     * 每帧现取当前方向的真实屏幕尺寸：帧源可能在竖屏（锁屏、桌面）时就建好，进游戏才转横屏；
     * 沿用创建时的宽高会把豆槽算到窗口外，帧照常到达却永远读不出，看门狗也发现不了。
     * Resources 的 displayMetrics 可能扣掉导航栏/刘海，与校准用的整屏帧对不上，不能用。
     */
    private fun screenSize(): Point? {
        val display = displays.getDisplay(displayId) ?: return null
        @Suppress("DEPRECATION")
        return Point().also(display::getRealSize)
    }

    private fun findGameWindow(): AccessibilityWindowTarget? {
        if (Build.VERSION.SDK_INT < 30) return null
        val windows = svc.windowsOnAllDisplays.get(displayId).orEmpty()
        return try {
            windows.firstNotNullOfOrNull { window ->
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@firstNotNullOfOrNull null
                val root = window.root ?: return@firstNotNullOfOrNull null
                val pkg = try { root.packageName?.toString() } finally { root.recycle() }
                if (pkg != gamePackage) return@firstNotNullOfOrNull null
                val bounds = Rect().also(window::getBoundsInScreen)
                if (bounds.isEmpty) null else AccessibilityWindowTarget(window.id, bounds, pkg)
            }
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    private class BitmapFrameAccess(
        private val bitmap: Bitmap,
        private val bounds: Rect,
        private val screenW: Int,
        private val screenH: Int,
    ) : FrameAccess {
        override val width = screenW
        override val height = screenH

        override fun contains(l: Int, t: Int, r: Int, b: Int): Boolean =
            l >= bounds.left && t >= bounds.top && r <= bounds.right && b <= bounds.bottom &&
                r > l && b > t

        override fun sample(l: Int, t: Int, r: Int, b: Int, grid: Int): IntArray {
            // 越界 ROI 不得夹边当有效豆槽——返回空数组，分类器判 UNKNOWN 丢帧
            if (!contains(l, t, r, b)) return IntArray(0)
            val left = l - bounds.left
            val top = t - bounds.top
            val w = r - l
            val h = b - t
            val gx = maxOf(1, minOf(grid, w))
            val gy = maxOf(1, minOf(grid, h))
            val out = IntArray(gx * gy)
            var i = 0
            for (y in 0 until gy) {
                val row = top + y * h / gy
                for (x in 0 until gx) {
                    out[i++] = bitmap.getPixel(left + x * w / gx, row)
                }
            }
            return out
        }

        override fun crop(l: Int, t: Int, r: Int, b: Int): Bitmap? {
            if (!contains(l, t, r, b)) return null
            return Bitmap.createBitmap(bitmap, l - bounds.left, t - bounds.top, r - l, b - t)
        }

        /** 校准框按整屏归一化；窗口避开刘海或分屏时必须留出边距，否则框选位置与识别位置对不上。 */
        override fun snapshot(targetWidth: Int): Bitmap {
            val outW = targetWidth.coerceAtMost(screenW)
            val scale = outW.toFloat() / screenW
            val area = RectF(bounds.left * scale, bounds.top * scale, bounds.right * scale, bounds.bottom * scale)
            return Bitmap.createBitmap(outW, (screenH * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                .also { Canvas(it).drawBitmap(bitmap, null, area, Paint(Paint.FILTER_BITMAP_FLAG)) }
        }
    }

    private companion object { const val TAG = "A11yFrameSource" }
}
