package xyz.chouxuewei.mobile_agent.device.capture.projection

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.atomic.AtomicBoolean
import xyz.chouxuewei.mobile_agent.device.capture.FrameAccess

/**
 * 主屏 MediaProjection 采集会话：ImageReader 单线程、只留最新帧。
 *
 * 契约：onFrame 回调在采集线程同步执行，回调内通过 [FrameAccess.sample] 读取
 * ROI 像素；回调返回后 Image 立即关闭——帧所有权不跨线程。
 * 调用方负责：先注册 MediaProjection stop 回调、持有 FGS 存活。
 * start/restart/resize/stop 由同一线程调用；start 返回后 reader/display 只归采集线程读写。
 */
class ProjectionCapture {

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var reader: ImageReader? = null
    private var display: android.hardware.display.VirtualDisplay? = null
    private var projection: MediaProjection? = null
    private var width = 0
    private var height = 0
    private var dpi = 0
    private val running = AtomicBoolean(false)

    private var onFrame: ((FrameAccess) -> Unit)? = null
    private var onClosed: ((String) -> Unit)? = null

    private companion object { const val TAG = "ProjectionCapture" }

    fun start(
        projection: MediaProjection,
        width: Int,
        height: Int,
        dpi: Int,
        onFrame: (FrameAccess) -> Unit,
        onClosed: (String) -> Unit,
    ) {
        check(!running.getAndSet(true)) { "capture already running" }
        this.projection = projection
        this.onFrame = onFrame
        this.onClosed = onClosed
        this.width = width; this.height = height; this.dpi = dpi
        val t = HandlerThread("substitution-capture").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        try {
            createDisplay(projection, h)
        } catch (failure: Throwable) {
            // 建不起来时调用方拿不到实例，线程/reader/投影只能在这里收掉
            stop()
            throw failure
        }
    }

    private fun createDisplay(projection: MediaProjection, h: Handler) {
        val r = newReader(width, height, h)
        reader = r
        display = checkNotNull(
            projection.createVirtualDisplay(
                "substitution-timer", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface, null, h,
            ),
        ) { "VirtualDisplay 创建失败" }
    }

    /** acquireLatestImage 自带"只留最新帧"：慢消费时旧帧由 reader 丢弃，不排队。 */
    private fun newReader(width: Int, height: Int, h: Handler): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).also { r ->
            r.setOnImageAvailableListener({ ir -> ir.acquireLatestImage()?.let(::deliver) }, h)
        }

    private fun deliver(image: Image) {
        // stop() 之后仍可能有已排队的帧：会话已结束，不再交给调用方
        val callback = onFrame.takeIf { running.get() } ?: run { image.close(); return }
        val access = object : FrameAccess {
            override val width = image.width
            override val height = image.height

            override fun contains(l: Int, t: Int, r: Int, b: Int): Boolean =
                l >= 0 && t >= 0 && r <= image.width && b <= image.height && r > l && b > t

            override fun sample(l: Int, t: Int, r: Int, b: Int, grid: Int): IntArray {
                // 越界 ROI 不得夹边当有效豆槽——返回空数组，分类器判 UNKNOWN 丢帧
                if (!contains(l, t, r, b)) return IntArray(0)
                val plane = image.planes[0]
                val buffer = plane.buffer
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val w = r - l
                val hgt = b - t
                val gx = maxOf(1, minOf(grid, w))
                val gy = maxOf(1, minOf(grid, hgt))
                val out = IntArray(gx * gy)
                var i = 0
                for (y in 0 until gy) {
                    val rowOffset = (t + y * hgt / gy) * rowStride
                    for (x in 0 until gx) {
                        val o = rowOffset + (l + x * w / gx) * pixelStride
                        out[i++] = (0xFF shl 24) or
                            ((buffer.get(o).toInt() and 0xFF) shl 16) or
                            ((buffer.get(o + 1).toInt() and 0xFF) shl 8) or
                            (buffer.get(o + 2).toInt() and 0xFF)
                    }
                }
                return out
            }

            override fun crop(l: Int, t: Int, r: Int, b: Int): android.graphics.Bitmap? {
                if (!contains(l, t, r, b)) return null
                val w = r - l
                val hgt = b - t
                val pixels = IntArray(w * hgt)
                val plane = image.planes[0]
                val buffer = plane.buffer
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                for (y in 0 until hgt) {
                    val rowOffset = (t + y) * rowStride
                    for (x in 0 until w) {
                        val o = rowOffset + (l + x) * pixelStride
                        pixels[y * w + x] = (0xFF shl 24) or
                            ((buffer.get(o).toInt() and 0xFF) shl 16) or
                            ((buffer.get(o + 1).toInt() and 0xFF) shl 8) or
                            (buffer.get(o + 2).toInt() and 0xFF)
                    }
                }
                return android.graphics.Bitmap.createBitmap(
                    pixels, w, hgt, android.graphics.Bitmap.Config.ARGB_8888,
                )
            }

            override fun snapshot(targetWidth: Int): android.graphics.Bitmap {
                val scale = targetWidth.toFloat() / image.width
                val outW = targetWidth.coerceAtMost(image.width)
                val outH = (image.height * scale).toInt().coerceAtLeast(1)
                val pixels = IntArray(outW * outH)
                val plane = image.planes[0]
                val buffer = plane.buffer
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                for (y in 0 until outH) {
                    val rowOffset = (y * image.height / outH) * rowStride
                    for (x in 0 until outW) {
                        val o = rowOffset + (x * image.width / outW) * pixelStride
                        pixels[y * outW + x] = (0xFF shl 24) or
                            ((buffer.get(o).toInt() and 0xFF) shl 16) or
                            ((buffer.get(o + 1).toInt() and 0xFF) shl 8) or
                            (buffer.get(o + 2).toInt() and 0xFF)
                    }
                }
                return android.graphics.Bitmap.createBitmap(pixels, outW, outH, android.graphics.Bitmap.Config.ARGB_8888)
            }
        }
        try {
            callback(access)
        } catch (t: Throwable) {
            // 帧回调异常不能杀采集线程——否则 ImageReader 缓冲区塞满后 VirtualDisplay
            // 停产且无任何报错，表现为"监视中但永不计数"。吞掉记日志，下一帧照常。
            android.util.Log.e(TAG, "frame callback threw, frame dropped", t)
        } finally {
            image.close()
        }
    }

    /**
     * 帧流静默时的恢复：
     * - API < 34：复用同一 MediaProjection 令牌重建 reader+VD（VD 被第三方录屏夺走时有效）；
     * - API ≥ 34：同一 MediaProjection 只允许一次 createVirtualDisplay，改为给现有 VD 换
     *   新 Surface。VD 还活着时换 Surface 会立刻合成一帧——画面静止（加载页卡住、单应用
     *   共享的静态界面）与通道真死由此区分开，不必直接判会话丢失。
     */
    fun restart() = onCaptureThread("restart") { h ->
        if (Build.VERSION.SDK_INT >= 34) {
            rebindSurface(h)
        } else {
            display?.release(); display = null
            reader?.close(); reader = null
            projection?.let { createDisplay(it, h) }
        }
    }

    /** 旋转/共享尺寸变化：换 reader+surface 并 resize VirtualDisplay，不重复 createVirtualDisplay。 */
    fun resize(width: Int, height: Int, dpi: Int) = onCaptureThread("resize") { h ->
        // 系统在捕获开始时必回调一次当前尺寸，没变就不必重建
        if (width == this.width && height == this.height && dpi == this.dpi) return@onCaptureThread
        this.width = width; this.height = height; this.dpi = dpi
        rebindSurface(h)
    }

    private fun rebindSurface(h: Handler) {
        val vd = display ?: return
        val old = reader
        val next = newReader(width, height, h)
        reader = next
        try {
            vd.surface = next.surface
            vd.resize(width, height, dpi)
        } finally {
            old?.close() // 新 Surface 接上后才关旧的，VD 不会对着已废弃的 Surface 输出
        }
    }

    /** 重建操作统一在采集线程执行；stop() 先到则整个跳过，不会再建出没人释放的 reader。 */
    private fun onCaptureThread(action: String, block: (Handler) -> Unit) {
        val h = handler ?: return
        h.post {
            if (!running.get()) return@post
            try {
                block(h)
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "capture $action failed", t)
                onClosed?.invoke("${action}_failed:${t.message}")
            }
        }
    }

    /** 主动停止：释放 VD/reader 并终止投影令牌，不触发 onClosed。 */
    fun stop() {
        if (!running.getAndSet(false)) return
        handler?.post {
            display?.release(); display = null
            reader?.close(); reader = null
            projection?.stop(); projection = null
            onFrame = null; onClosed = null
            thread?.quitSafely()
        }
    }
}
