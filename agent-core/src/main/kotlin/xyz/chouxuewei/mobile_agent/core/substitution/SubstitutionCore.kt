package xyz.chouxuewei.mobile_agent.core.substitution

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 单个豆槽的视觉状态。UNKNOWN 用于爆闪/遮挡/无 HUD 等不可信帧，不参与计数。 */
enum class DotState { LIT, EMPTY, UNKNOWN }

enum class TimerSide { SELF, ENEMY }

/** 一次网格采样的颜色统计；由平台采样层产出一组 ARGB 后统计得到。 */
data class DotSample(
    val meanR: Float,
    val meanG: Float,
    val meanB: Float,
    val meanHue: Float,
    val meanSaturation: Float,
    val meanValue: Float,
    val colorVariance: Float,
) {
    companion object {
        val EMPTY = DotSample(0f, 0f, 0f, 0f, 0f, 0f, Float.MAX_VALUE)

        /** 从一组 ARGB 像素统计（调用方保证非空且已按 ROI 网格取样）。 */
        fun of(argb: IntArray): DotSample {
            if (argb.isEmpty()) return EMPTY
            var r = 0f; var g = 0f; var b = 0f
            var hue = 0f; var sat = 0f; var value = 0f
            var sq = 0.0
            for (c in argb) {
                val cr = ((c ushr 16) and 0xFF) / 255f
                val cg = ((c ushr 8) and 0xFF) / 255f
                val cb = (c and 0xFF) / 255f
                r += cr; g += cg; b += cb
                val hsv = rgbToHsv(cr, cg, cb)
                hue += hsv[0]; sat += hsv[1]; value += hsv[2]
                sq += cr * cr + cg * cg + cb * cb
            }
            val n = argb.size.toFloat()
            r /= n; g /= n; b /= n; hue /= n; sat /= n; value /= n
            val variance = (sq / argb.size - (r * r + g * g + b * b)).toFloat().coerceAtLeast(0f)
            return DotSample(r, g, b, hue, sat, value, variance)
        }

        /** r/g/b ∈ 0..1 → [h 0..360, s 0..1, v 0..1] */
        fun rgbToHsv(r: Float, g: Float, b: Float): FloatArray {
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            val d = mx - mn
            val h = when {
                d <= 0f -> 0f
                mx == r -> 60f * (((g - b) / d) % 6f).let { if (it < 0) it + 6f else it }
                mx == g -> 60f * ((b - r) / d + 2f)
                else -> 60f * ((r - g) / d + 4f)
            }
            return floatArrayOf(h, if (mx <= 0f) 0f else d / mx, mx)
        }
    }
}

/** RGB 颜色盒：通道落进区间即命中。参考成熟开源实现的思路——逐像素盒判定而非均值统计。 */
data class RgbBox(
    val minR: Int, val minG: Int, val minB: Int,
    val maxR: Int, val maxG: Int, val maxB: Int,
) {
    fun contains(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return r in minR..maxR && g in minG..maxG && b in minB..maxB
    }
}

/**
 * 替身检测调参。颜色盒与比例阈值决定"每格亮/灭"；其余时间窗决定"何时起算/是否证伪"。
 * 标注"待真机复核"的参数须按 §7.3 与任务 11 验收结果回调。
 */
data class DetectionTuning(
    /** 点亮豆·青蓝盒（未满状态）。 */
    val litCyanBox: RgbBox = RgbBox(0, 120, 170, 225, 255, 255),
    /**
     * 点亮豆·金色盒（四颗全亮时整排变金）。G 下限与 B 上限刻意收紧：
     * 红橙血条、受击火花（G 低）和肤色（B 高）不得算亮豆。
     */
    val litGoldBox: RgbBox = RgbBox(180, 140, 0, 255, 255, 110),
    /** 金豆偏黄：G−B 至少该值（排除偏灰/偏白的高光）。 */
    val goldMinGMinusB: Int = 80,
    /**
     * 金豆偏黄：R−G 至多该值（爆炸/血条偏红，R 远大于 G）。
     * 实录里金豆下半截是橙色 (250,146,5)、R−G 多在 90–110，原值 85 会丢掉约 15% 的豆体像素。
     */
    val goldMaxRMinusG: Int = 110,
    /** 熄灭豆槽颜色盒（深藏青）。 */
    val dimBox: RgbBox = RgbBox(0, 0, 0, 90, 100, 150),
    /**
     * 熄灭豆槽偏蓝：B−R 至少该值。实录豆槽 99.9% 的像素 B−R ≥ 46；只看颜色盒时，
     * 任何暗景（黑灰转场、大招暗幕）都会被读成"整排全灭"，剩 1 豆时即误起算。
     */
    val dimMinBMinusR: Int = 20,
    /** 近黑下限：max(r,g,b) 不超过该值的像素既不算亮也不算灭（黑屏转场防"假全灭"）。 */
    val blackFloor: Int = 10,
    /** 菱形核心内命中点亮盒的像素占比 ≥ 该值且领先暗占比 [classifyMargin] → LIT。 */
    val litPixelMinRatio: Float = 0.25f,
    /** 菱形核心内命中熄灭盒的像素占比 ≥ 该值且领先亮占比 [classifyMargin] → EMPTY。 */
    val dimPixelMinRatio: Float = 0.40f,
    /** 亮/暗占比的最小领先差：胶着帧归 UNKNOWN 丢帧，防止边界豆反复横跳。 */
    val classifyMargin: Float = 0.15f,
    /** 每格采样网格（grid×grid 像素）。 */
    val sampleGrid: Int = 7,
    /** 格子内缩比例：只采样中心区域，避开豆间分隔与 HUD 边缘。 */
    val cellInnerFraction: Float = 0.6f,
    /** 新计数需被"可读帧"连续看到该次数才确认；不可读帧不推进也不重置。 */
    val confirmFrames: Int = 2,
    /** 单格 UNKNOWN 沿用记忆值的最长时长；超过则整行不可读。 */
    val cellHoldMs: Long = 400,
    /** 掉豆后在该窗口内弹回原值 → 闪光假掉落，回滚计时。 */
    val reboundRetractMs: Long = 500,
    /** 涨豆后在该窗口内掉豆 → 奥义清豆/涨豆残影，不计时。 */
    val gainFlickerMs: Long = 350,
    /** 距上一次掉豆 ≤ 该窗口的再次掉豆（−1 或多豆）→ 连扣（奥义逐帧扣豆），回滚链内计时。 */
    val cascadeWindowMs: Long = 400,
    /** 证据空白 > 该值 → 锚点取中点且标记 uncertain。 */
    val uncertainGapMs: Long = 700,
    /** 证据空白 > 该值 → 触发时刻不可知，报歧义不计时。 */
    val maxAnchorGapMs: Long = 2500,
    /** 双侧在该窗口内相继归零 → 转场整排消失，回滚窗内计时。 */
    val collapseWindowMs: Long = 300,
    /** 双侧不可读/非战斗持续 > 该值 → 基线重建（hud_lost 保留计时）/比赛结束（match_end 清计时）。 */
    val hudLostResetMs: Long = 8000,
    /** 物理先验：冷却剩余 > 该值的掉豆不可能是替身。 */
    val cooldownGraceMs: Long = 1000,
)

/**
 * 逐像素颜色盒分类器：格内每个采样像素独立判定（点亮盒/熄灭盒/其他），
 * 再按占比表决格子状态——不做均值池化，亮豆不会被背景稀释信号。
 */
class DotClassifier(private val tuning: DetectionTuning = DetectionTuning()) {
    data class Result(val state: DotState, val confidence: Float, val litRatio: Float, val dimRatio: Float)

    /**
     * argb 为 n×n 网格（行优先）时只统计内接菱形核心的采样点：豆本体是菱形，
     * 四角属于豆间隙/背景，混进来会稀释亮豆信号或把背景色当票。非方阵输入全量统计。
     */
    fun classify(argb: IntArray, side: TimerSide): Result {
        if (argb.isEmpty()) return Result(DotState.UNKNOWN, 0f, 0f, 0f)
        val n = gridSide(argb.size)
        var lit = 0
        var dim = 0
        var total = 0
        for (i in argb.indices) {
            if (n > 0 && !inDiamond(i % n, i / n, n)) continue
            total++
            val px = argb[i]
            // 点亮豆双色：未满=青蓝、满四=金色——任一盒命中都算点亮
            if (tuning.litCyanBox.contains(px) || isGold(px)) lit++
            else if (nearBlack(px, tuning.blackFloor)) continue      // 黑屏转场像素不投票
            else if (isDimSlot(px)) dim++
        }
        val litRatio = lit / total.toFloat()
        val dimRatio = dim / total.toFloat()
        // 亮/暗必须占比过线且领先对方 classifyMargin：谁先过线听谁会让边界豆反复横跳
        // （实测 lit0.12/dim0.47 被判 LIT → 豆数 3↔2 狂抖），胶着归 UNKNOWN 丢帧。
        return when {
            litRatio >= tuning.litPixelMinRatio && litRatio - dimRatio >= tuning.classifyMargin ->
                Result(DotState.LIT, litRatio.coerceIn(0.05f, 1f), litRatio, dimRatio)
            dimRatio >= tuning.dimPixelMinRatio && dimRatio - litRatio >= tuning.classifyMargin ->
                Result(DotState.EMPTY, dimRatio.coerceIn(0.05f, 1f), litRatio, dimRatio)
            else -> Result(DotState.UNKNOWN, 0f, litRatio, dimRatio)
        }
    }

    private fun isGold(argb: Int): Boolean {
        if (!tuning.litGoldBox.contains(argb)) return false
        val r = argb shr 16 and 0xFF; val g = argb shr 8 and 0xFF; val b = argb and 0xFF
        return g - b >= tuning.goldMinGMinusB && r - g <= tuning.goldMaxRMinusG
    }

    private fun isDimSlot(argb: Int): Boolean =
        tuning.dimBox.contains(argb) && (argb and 0xFF) - (argb shr 16 and 0xFF) >= tuning.dimMinBMinusR

    private fun nearBlack(argb: Int, floor: Int): Boolean {
        val r = argb shr 16 and 0xFF; val g = argb shr 8 and 0xFF; val b = argb and 0xFF
        return maxOf(r, g, b) <= floor
    }

    /** size 是 ≥3 的完全平方数 → 边长；否则 0（不做菱形裁剪）。 */
    private fun gridSide(size: Int): Int {
        val n = Math.round(sqrt(size.toDouble())).toInt()
        return if (n >= 3 && n * n == size) n else 0
    }

    private fun inDiamond(x: Int, y: Int, n: Int): Boolean {
        val c = (n - 1) / 2f
        return abs(x - c) + abs(y - c) <= n / 2f
    }
}

/** 归一化矩形（相对"游戏内容区域"而非物理屏）。 */
data class NormalizedRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f) {
            "归一化坐标必须在 0..1：$this"
        }
        require(right > left && bottom > top) { "矩形必须非空：$this" }
    }

    fun toPixel(contentLeft: Int, contentTop: Int, contentWidth: Int, contentHeight: Int): IntArray =
        intArrayOf(
            (contentLeft + left * contentWidth).toInt(),
            (contentTop + top * contentHeight).toInt(),
            (contentLeft + right * contentWidth).toInt(),
            (contentTop + bottom * contentHeight).toInt(),
        )

    /** 校准滑杆用：任何取值都得到合法矩形。移动保持大小；尺寸有下限，框再小就采不到像素了。 */
    fun adjusted(
        left: Float = this.left, top: Float = this.top,
        width: Float = right - this.left, height: Float = bottom - this.top,
    ): NormalizedRect {
        val w = width.coerceIn(MIN_ADJUSTED_SIZE, 1f); val h = height.coerceIn(MIN_ADJUSTED_SIZE, 1f)
        val l = left.coerceIn(0f, 1f - w); val t = top.coerceIn(0f, 1f - h)
        return of(l, t, l + w, t + h)
    }

    companion object {
        private const val MIN_ADJUSTED_SIZE = 0.01f

        fun of(l: Float, t: Float, r: Float, b: Float) =
            NormalizedRect(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), b.coerceIn(0f, 1f))
    }
}

/**
 * HUD 锚点：与豆色独立的战斗画面证据（血条边框、头像框、对局计时区域等）。
 * rect 为帧归一化矩形；rect 内命中 box 的像素占比 ≥ minRatio 记一次命中。
 * 默认空——真实 HUD/非 HUD 样本标定后才可配置，未配置时场景判定降级为弱启发式。
 */
data class HudAnchor(
    val rect: NormalizedRect,
    val box: RgbBox,
    val minRatio: Float,
)

/** 战斗场景判定：BATTLE 参与推断；NOT_BATTLE 全部按无效观察；UNVERIFIED 表示证据未配置。 */
enum class SceneVerdict { BATTLE, NOT_BATTLE, UNVERIFIED }

/**
 * HUD 门控：只用豆色之外的锚点证据判定"当前是不是战斗画面"——
 * 不能用"豆数算得出来"反推 HUD 有效（加载页也可能在豆槽位置读出暗色块）。
 */
class HudGate(
    private val anchors: List<HudAnchor>,
    minHits: Int? = null,
) {
    private val needed = (minHits ?: anchors.size).coerceAtLeast(1)

    /** 逐锚点采样：返回各锚点命中占比。anchorSamples[i] 对应 anchors[i] 的 ROI 像素。 */
    fun hitRatios(anchorSamples: List<IntArray>): List<Float> =
        anchors.mapIndexed { i, a ->
            val px = anchorSamples.getOrNull(i) ?: intArrayOf()
            if (px.isEmpty()) 0f else px.count { a.box.contains(it) }.toFloat() / px.size
        }

    fun verdict(anchorSamples: List<IntArray>): SceneVerdict {
        if (anchors.isEmpty()) return SceneVerdict.UNVERIFIED
        val hits = hitRatios(anchorSamples).zip(anchors).count { (ratio, a) -> ratio >= a.minRatio }
        return if (hits >= needed) SceneVerdict.BATTLE else SceneVerdict.NOT_BATTLE
    }
}

/**
 * 战斗场景判定：只信豆色之外的 HUD 锚点证据。
 * 锚点未标定 → 恒 UNVERIFIED（不做任何否决；转场整排消失由引擎 collapse 规则兜底）；
 * 已标定 → HudGate 命中数裁决 BATTLE/NOT_BATTLE。
 */
fun evaluateScene(anchors: List<HudAnchor>, anchorSamples: List<IntArray>): SceneVerdict {
    if (anchors.isEmpty()) return SceneVerdict.UNVERIFIED
    return HudGate(anchors).verdict(anchorSamples)
}

/**
 * 从锚点区域采样像素推导颜色盒：各通道取 P10/P90 分位再外扩 tolerance，
 * 抑制零星噪点。供校准页"框一下常驻 HUD 元素"生成锚点用。
 */
fun deriveAnchorBox(pixels: IntArray, tolerance: Int = 30): RgbBox {
    require(pixels.isNotEmpty()) { "锚点区域无像素" }
    fun channel(shift: Int): IntArray = IntArray(pixels.size) { (pixels[it] shr shift) and 0xFF }
    fun pct(sorted: List<Int>, p: Double): Int = sorted[(sorted.size * p).toInt().coerceIn(0, sorted.size - 1)]
    val r = channel(16).sorted(); val g = channel(8).sorted(); val b = channel(0).sorted()
    return RgbBox(
        (pct(r, 0.10) - tolerance).coerceIn(0, 255),
        (pct(g, 0.10) - tolerance).coerceIn(0, 255),
        (pct(b, 0.10) - tolerance).coerceIn(0, 255),
        (pct(r, 0.90) + tolerance).coerceIn(0, 255),
        (pct(g, 0.90) + tolerance).coerceIn(0, 255),
        (pct(b, 0.90) + tolerance).coerceIn(0, 255),
    )
}

/**
 * 布局配置：contentRect 是帧中"游戏有效内容"区域（处理黑边/刘海/单应用共享偏移），
 * selfDots/enemyDots 是该区域内的归一化豆槽矩形，内部等分 dotsPerSide 个采样点。
 */
data class TimerLayout(
    val contentRect: NormalizedRect = NormalizedRect(0f, 0f, 1f, 1f),
    val selfDots: NormalizedRect = NormalizedRect(0.03f, 0.13f, 0.22f, 0.20f),
    val enemyDots: NormalizedRect = NormalizedRect(0.78f, 0.13f, 0.97f, 0.20f),
    val dotsPerSide: Int = 4,
    /** 战斗场景锚点（独立于豆色）：空 = 未标定，场景判定走降级路径。 */
    val hudAnchors: List<HudAnchor> = emptyList(),
) {
    init { require(dotsPerSide in 1..8) { "dotsPerSide 必须在 1..8" } }

    /** 每侧豆槽矩形均分为 dotsPerSide 个水平等宽采样格，返回像素坐标格列表。 */
    fun dotCells(side: TimerSide, frameW: Int, frameH: Int): List<IntArray> {
        val c = contentRect.toPixel(0, 0, frameW, frameH)
        val rect = (if (side == TimerSide.SELF) selfDots else enemyDots)
            .toPixel(c[0], c[1], c[2] - c[0], c[3] - c[1])
        val w = (rect[2] - rect[0]).coerceAtLeast(1)
        return List(dotsPerSide) { i ->
            intArrayOf(
                rect[0] + w * i / dotsPerSide,
                rect[1],
                rect[0] + w * (i + 1) / dotsPerSide,
                rect[3],
            )
        }
    }
}

/**
 * 豆格 [l,t,r,b] 内的居中采样矩形（像素坐标，同序）。
 * FrameAccess.sample 取每个子格的左上像素，直接内缩再取整会让采样重心偏左上 5–7% 豆距，
 * 校准误差的容忍度随之左右不对称；这里按"采样点重心=格心"反推起点。
 * 识别与校准预览都应使用本函数，否则预览判绿的框实际采的是另一处。
 */
fun cellSampleRect(cell: IntArray, innerFraction: Float, grid: Int): IntArray {
    fun size(lo: Int, hi: Int) = ((hi - lo) * innerFraction).roundToInt().coerceAtLeast(1)
    fun start(lo: Int, hi: Int, size: Int): Int {
        val n = min(grid, size)
        val meanOffset = (0 until n).sumOf { it * size / n } / n.toFloat()
        // 缩略预览上的格子可能不足 1 像素（hi == lo），上界不能小于下界
        return ((lo + hi - 1) / 2f - meanOffset).roundToInt().coerceIn(lo, maxOf(lo, hi - size))
    }
    val w = size(cell[0], cell[2]); val h = size(cell[1], cell[3])
    val l = start(cell[0], cell[2], w); val t = start(cell[1], cell[3], h)
    return intArrayOf(l, t, l + w, t + h)
}

data class TimerConfig(
    val enabled: Boolean = true,
    val autoStartOnAppOpen: Boolean = true,
    val gamePackage: String = "",
    val showSelfTimer: Boolean = true,
    /** 决斗场替身术冷却。开源实现常用经验值 13.5s；如有偏差可在设置页调整。 */
    val cooldownMs: Long = 15_000,
    val frameIntervalMs: Long = 66,
    val layout: TimerLayout = TimerLayout(),
    val tuning: DetectionTuning = DetectionTuning(),
    /** 校准完成后才允许进入识别；默认布局只是校准起点。 */
    val calibrated: Boolean = false,
    /** 本地诊断模式：用户主动开启后按限额保存事件上下文观察，默认不保存整屏、不上传。 */
    val diagnosticsEnabled: Boolean = false,
    /** 实战我方可能分到右侧：true 时我方读右槽位（右满豆方向）、敌方读左槽。 */
    val swapSides: Boolean = false,
    val overlayX: Int? = null,
    val overlayY: Int? = null,
)

/** 单侧计时状态（UI 消费快照；altEndAtMs 由引擎在冷却冲突时写入）。 */
data class SideTimer(
    val side: TimerSide,
    val active: Boolean = false,
    val endAtMs: Long = 0,
    /** 由豆数间接推断 → 一律带"疑似"标记。 */
    val suspected: Boolean = true,
    /** 起算锚点（= eventAtMs，保留后者兼容旧字段名）。 */
    val anchorAtMs: Long = 0,
    val eventAtMs: Long = 0,
    /** 证据空白过大 → 锚点为中点估计，UI 显示 "≈"。 */
    val uncertain: Boolean = false,
    /** 冷却期内又出现 −1：按那次掉豆起算的备选截止；null 表示没有冲突。 */
    val altEndAtMs: Long? = null,
    /** 被本计时替换的直接前任——回滚时恢复；只留一任，不随对局累积。 */
    val prevTimer: SideTimer? = null,
) {
    fun remaining(nowMs: Long) = max(0L, endAtMs - nowMs)

    /** 备选截止的剩余时间；它总是晚于主截止，主计时归零后仍可能有效。 */
    fun altRemaining(nowMs: Long) = max(0L, (altEndAtMs ?: 0L) - nowMs)
}
