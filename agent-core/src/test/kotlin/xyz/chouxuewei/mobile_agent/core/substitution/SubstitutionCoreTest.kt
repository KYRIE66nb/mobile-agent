package xyz.chouxuewei.mobile_agent.core.substitution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private fun solid(r: Int, g: Int, b: Int): IntArray =
    IntArray(16) { (0xFF shl 24) or (r shl 16) or (g shl 8) or b }

/** 实录熄灭豆槽的中位色 (25,47,90)；此前用的 (20,20,26) 是凭空的近黑色，真实豆槽 max 通道 ≥ 60。 */
private const val EMPTY_SLOT = 0xFF192F5A.toInt()

// 爆闪/遮挡夹具：全部颜色都落在点亮盒与熄灭盒之外（棕/绿杂色）
private fun noisy(): IntArray = IntArray(16) { i ->
    if (i % 2 == 0) (0xFF shl 24) or 0x963C50 else (0xFF shl 24) or 0x3C963C
}

// n×n 网格（行优先）中与分类器一致的内接菱形核心下标：|dx|+|dy| ≤ n/2。
private fun diamondIndices(n: Int): List<Int> {
    val c = (n - 1) / 2f
    return (0 until n * n).filter { kotlin.math.abs(it % n - c) + kotlin.math.abs(it / n - c) <= n / 2f }
}

class SubstitutionCoreTest {

    // ---- 逐像素颜色盒分类器 ----

    @Test
    fun `lit gold bead pixel classified LIT for self`() {
        // 亮橙金豆心纯色——满四颗时整排变金
        val r = DotClassifier().classify(solid(245, 170, 50), TimerSide.SELF)
        assertEquals(DotState.LIT, r.state)
        assertTrue(r.litRatio > 0.9f)
    }

    @Test
    fun `gold and cyan lit pixels both count as lit on either side`() {
        // 点亮色不分侧：非满=青蓝、满四=金色
        assertEquals(DotState.LIT, DotClassifier().classify(solid(245, 170, 50), TimerSide.ENEMY).state)
        assertEquals(DotState.LIT, DotClassifier().classify(solid(80, 180, 230), TimerSide.SELF).state)
    }

    @Test
    fun `lit cyan bead pixel classified LIT for enemy`() {
        // 实测：双方点亮豆同为亮青白
        val r = DotClassifier().classify(solid(120, 220, 245), TimerSide.ENEMY)
        assertEquals(DotState.LIT, r.state)
    }

    @Test
    fun `empty slot classified EMPTY`() {
        val r = DotClassifier().classify(solid(25, 47, 90), TimerSide.SELF)
        assertEquals(DotState.EMPTY, r.state)
    }

    @Test
    fun `dark scenery without navy tint is not an empty slot`() {
        // 转场/大招暗幕的黑灰、暗褐：深但不偏蓝，不得读成"整排全灭"
        for ((r, g, b) in listOf(Triple(20, 20, 26), Triple(30, 28, 25), Triple(45, 45, 50), Triple(70, 50, 40))) {
            assertEquals("($r,$g,$b)", DotState.UNKNOWN, DotClassifier().classify(solid(r, g, b), TimerSide.SELF).state)
        }
    }

    @Test
    fun `fade to a dark scene with one bead left starts no timer`() {
        // 局末常态：我方 0 豆、敌方剩 1 豆。暗场若读成全灭即敌方 1→0，且对侧早已是 0、
        // 双侧同塌规则救不了——必须在分类层就判不可读
        val classifier = DotClassifier()
        fun row(vararg px: IntArray) = px.map { classifier.classify(it, TimerSide.ENEMY).state }
        val slot = solid(25, 47, 90); val lit = solid(120, 220, 245); val dark = solid(20, 20, 26)
        val eng = SubstitutionEngine(TimerConfig(), clock = { 0L })
        val events = (0L..2_000L step 100).flatMap { t ->
            if (t < 1_000) eng.onCells(row(slot, slot, slot, slot), row(slot, slot, slot, lit), t).events
            else eng.onCells(row(dark, dark, dark, dark), row(dark, dark, dark, dark), t).events
        }
        assertTrue(events.none { it is TimerEvent.SubstitutionStarted })
    }

    @Test
    fun `orange lower half of a full gold bead counts as lit`() {
        // 实录金豆自上而下由黄 (255,240,20) 渐变到橙 (250,146,5)
        assertEquals(DotState.LIT, DotClassifier().classify(solid(255, 240, 20), TimerSide.SELF).state)
        assertEquals(DotState.LIT, DotClassifier().classify(solid(250, 146, 5), TimerSide.SELF).state)
    }

    @Test
    fun `near black pixels are skipped instead of voting EMPTY`() {
        // 黑屏转场像素（max 通道 ≤ blackFloor=10）不投熄灭票——整格判 UNKNOWN 而非"全灭豆槽"
        val r = DotClassifier().classify(solid(5, 5, 5), TimerSide.SELF)
        assertEquals(DotState.UNKNOWN, r.state)
        assertEquals(0f, r.dimRatio, 0.0001f)
    }

    @Test
    fun `lit bead mixed with dark surround still LIT by pixel ratio`() {
        // 30/49 亮豆像素（金）+ 19 暗背景：亮占比占优仍判 LIT——均值池化会稀释失败
        val pixels = IntArray(49) { i -> if (i < 30) 0xFFF0AA32.toInt() else EMPTY_SLOT }
        val r = DotClassifier().classify(pixels, TimerSide.SELF)
        assertEquals(DotState.LIT, r.state)
    }

    @Test
    fun `dim-dominant borderline cell classified EMPTY not LIT`() {
        // 真机回归：lit 0.12/dim 0.47 的边界豆曾先撞亮阈值被误判 LIT，
        // 导致豆数 3↔2 狂抖——必须 dim 占优才 EMPTY，亮暗须分胜负
        val pixels = IntArray(49) { i -> if (i < 6) 0xFFF0AA32.toInt() else EMPTY_SLOT }
        val r = DotClassifier().classify(pixels, TimerSide.SELF)
        assertEquals(DotState.EMPTY, r.state)
    }

    @Test
    fun `red orange effects and skin tones never count as lit`() {
        // 受击火花/红橙血条（G 低）与肤色（B 高）曾落进过宽的金色盒被当亮豆
        for ((r, g, b) in listOf(Triple(255, 30, 10), Triple(255, 85, 20), Triple(255, 120, 30), Triple(230, 180, 150), Triple(255, 200, 190))) {
            val res = DotClassifier().classify(solid(r, g, b), TimerSide.SELF)
            assertEquals("($r,$g,$b)", DotState.UNKNOWN, res.state)
            assertEquals("($r,$g,$b)", 0f, res.litRatio, 0.0001f)
        }
    }

    @Test
    fun `lit and dim ratios without enough margin classified UNKNOWN`() {
        // 49 点网格中菱形核心 25 点：10 亮 / 9 暗 → 亮 0.40、暗 0.36，差 0.04 < 0.15 → 胶着丢帧
        val core = diamondIndices(7)
        val pixels = IntArray(49) { 0xFF963C50.toInt() } // 填充色落在亮/暗盒之外
        core.take(10).forEach { pixels[it] = 0xFFF0AA32.toInt() }
        core.drop(10).take(9).forEach { pixels[it] = EMPTY_SLOT }
        assertEquals(DotState.UNKNOWN, DotClassifier().classify(pixels, TimerSide.SELF).state)
    }

    @Test
    fun `grid corners outside the diamond core do not vote`() {
        // 亮色只在四角（豆间隙/背景）、核心全暗 → EMPTY，不能被角上的亮色拉成 LIT
        val core = diamondIndices(7).toSet()
        val cornerLit = IntArray(49) { if (it in core) EMPTY_SLOT else 0xFFF0AA32.toInt() }
        assertEquals(DotState.EMPTY, DotClassifier().classify(cornerLit, TimerSide.SELF).state)
        // 反过来：核心亮、四角暗 → LIT
        val coreLit = IntArray(49) { if (it in core) 0xFFF0AA32.toInt() else EMPTY_SLOT }
        assertEquals(DotState.LIT, DotClassifier().classify(coreLit, TimerSide.SELF).state)
    }

    @Test
    fun `flashy or occluded sample classified UNKNOWN`() {
        val r = DotClassifier().classify(noisy(), TimerSide.SELF)
        assertEquals(DotState.UNKNOWN, r.state)
    }

    @Test
    fun `color conversion matches known values`() {
        val (h, s, v) = DotSample.rgbToHsv(1f, 0f, 0f)
        assertEquals(0f, h); assertEquals(1f, s); assertEquals(1f, v)
        val grey = DotSample.rgbToHsv(0.5f, 0.5f, 0.5f)
        assertEquals(0f, grey[1], 0.001f)
    }

    // ---- 布局映射 ----

    @Test
    fun `layout maps normalized rects into content region with letterbox`() {
        val layout = TimerLayout(
            contentRect = NormalizedRect(0.1f, 0f, 0.9f, 1f),
            selfDots = NormalizedRect(0f, 0f, 0.5f, 0.25f),
            dotsPerSide = 4,
        )
        // 帧 2000x1000，内容区去掉左右黑边 → 1800x1000 偏移 x=200
        // 帧 2000x1000，内容区去左右黑边 → 1600x1000 偏移 x=200；豆槽宽 0.5*1600=800，每格 200
        val cells = layout.dotCells(TimerSide.SELF, 2000, 1000)
        assertEquals(4, cells.size)
        assertEquals(200, cells[0][0])
        assertEquals(400, cells[1][0])
        assertEquals(250, cells[0][3])
    }

    @Test
    fun `each side maps its own rect`() {
        val layout = TimerLayout(
            selfDots = NormalizedRect(0f, 0f, 0.2f, 0.1f),
            enemyDots = NormalizedRect(0.8f, 0f, 1f, 0.1f),
            dotsPerSide = 4,
        )
        val self = layout.dotCells(TimerSide.SELF, 1000, 1000)
        val enemy = layout.dotCells(TimerSide.ENEMY, 1000, 1000)
        assertTrue(self[0][0] < enemy[0][0])
    }

    @Test
    fun `cell sampling is centred on the cell`() {
        // 复刻 FrameAccess.sample 的取点公式：采样像素的重心须落在格心 ±0.5px 内（原实现恒偏左上，30px 宽的格偏 1.2–1.8px）
        fun centroid(from: Int, size: Int): Double {
            val n = minOf(7, size)
            return (0 until n).sumOf { from + it * size / n } / n.toDouble() + 0.5
        }
        for (w in 8..64) for (inner in listOf(0.4f, 0.6f)) {
            val (l, t, r, b) = cellSampleRect(intArrayOf(100, 40, 100 + w, 40 + 2 * w), inner, 7)
            assertEquals("w=$w inner=$inner", 100 + w / 2.0, centroid(l, r - l), 0.501)
            assertEquals("h=${2 * w} inner=$inner", 40.0 + w, centroid(t, b - t), 0.501)
        }
    }

    @Test
    fun `cell sampling never leaves the cell`() {
        for (w in 1..12) {
            val (l, t, r, b) = cellSampleRect(intArrayOf(100, 40, 100 + w, 40 + w), 1f, 7)
            assertEquals(listOf(100, 40, 100 + w, 40 + w), listOf(l, t, r, b))
        }
    }

    @Test
    fun `calibration sliders always produce a usable rectangle`() {
        val rect = NormalizedRect(0.03f, 0.13f, 0.22f, 0.20f)
        for (v in listOf(0f, 0.2f, 0.5f, 0.99f, 1f)) {
            for (r in listOf(rect.adjusted(left = v), rect.adjusted(top = v))) {
                assertEquals(rect.right - rect.left, r.right - r.left, 1e-5f)   // 移动不改大小
                assertEquals(rect.bottom - rect.top, r.bottom - r.top, 1e-5f)
            }
            for (r in listOf(rect.adjusted(width = v), rect.adjusted(height = v))) {
                TimerLayout(selfDots = r).dotCells(TimerSide.SELF, 480, 216).forEach { cell ->
                    val (l, t, rr, b) = cellSampleRect(cell, 0.6f, 7)
                    assertTrue(l < rr && t < b && l < 480 && t < 216)
                }
            }
        }
    }

    // ---- HUD 门控 ----

    @Test
    fun `hud gate unverified when no anchors configured`() {
        assertEquals(SceneVerdict.UNVERIFIED, HudGate(emptyList()).verdict(emptyList()))
    }

    @Test
    fun `scene evaluation requires anchors and defers to hud gate`() {
        // 锚点未标定 → 恒 UNVERIFIED（双零弱启发式已删，不做任何否决；
        // 转场整排消失由引擎 collapse 规则兜底）
        assertEquals(SceneVerdict.UNVERIFIED, evaluateScene(emptyList(), emptyList()))
        // 锚点已标定：命中 → BATTLE；未命中 → NOT_BATTLE
        val blood = RgbBox(0, 120, 0, 80, 255, 80)
        val anchors = listOf(HudAnchor(NormalizedRect(0f, 0f, 0.4f, 0.05f), blood, 0.5f))
        val green = IntArray(16) { 0xFF28C84B.toInt() }
        assertEquals(SceneVerdict.BATTLE, evaluateScene(anchors, listOf(green)))
        val dark = IntArray(16) { 0xFF101014.toInt() }
        assertEquals(SceneVerdict.NOT_BATTLE, evaluateScene(anchors, listOf(dark)))
    }

    @Test
    fun `hud gate requires anchor hits independent of dot color`() {
        // 血条绿色盒——与豆点亮色完全不同的证据源
        val blood = RgbBox(0, 120, 0, 80, 255, 80)
        val anchors = listOf(
            HudAnchor(NormalizedRect(0f, 0f, 0.4f, 0.05f), blood, 0.5f),
            HudAnchor(NormalizedRect(0.6f, 0f, 1f, 0.05f), blood, 0.5f),
        )
        val gate = HudGate(anchors)
        val green = IntArray(16) { 0xFF28C84B.toInt() }
        val dark = IntArray(16) { 0xFF101014.toInt() }
        assertEquals(SceneVerdict.BATTLE, gate.verdict(listOf(green, green)))
        assertEquals(SceneVerdict.NOT_BATTLE, gate.verdict(listOf(green, dark)))
        assertEquals(SceneVerdict.NOT_BATTLE, gate.verdict(listOf(dark, dark)))
    }

    @Test
    fun `deriveAnchorBox covers uniform color with tolerance`() {
        // 均匀色块：P10=P90=原色 → 盒 = 原色 ± tolerance 外扩且仍包含原色
        val px = IntArray(64) { 0xFF28C84B.toInt() }
        val box = deriveAnchorBox(px)
        assertTrue(box.contains(0xFF28C84B.toInt()))
        assertEquals(0x28 - 30, box.minR); assertEquals(0x28 + 30, box.maxR)
        assertEquals(0xC8 - 30, box.minG); assertEquals(0xC8 + 30, box.maxG)
        assertEquals(0x4B - 30, box.minB); assertEquals(0x4B + 30, box.maxB)
    }
}

class TimerStateMachineTest {

    @Test
    fun `happy path app open to monitoring`() {
        val sm = TimerStateMachine()
        assertEquals(TimerServiceState.DISABLED, sm.current)
        assertEquals(TimerServiceState.NEEDS_PERMISSION, sm.transition(LaunchEvent.AppOpened))
        assertEquals(TimerServiceState.NEEDS_CALIBRATION, sm.transition(LaunchEvent.PermissionGranted))
        assertEquals(TimerServiceState.WAITING_FOR_GAME, sm.transition(LaunchEvent.Calibrated))
        assertEquals(TimerServiceState.MONITORING, sm.transition(LaunchEvent.GameForeground))
        assertEquals(TimerServiceState.WAITING_FOR_GAME, sm.transition(LaunchEvent.GameLeft))
    }

    @Test
    fun `denied permission waits without looping`() {
        val sm = TimerStateMachine()
        sm.transition(LaunchEvent.AppOpened)
        assertEquals(TimerServiceState.NEEDS_PERMISSION, sm.transition(LaunchEvent.PermissionDenied))
        assertEquals(TimerServiceState.NEEDS_PERMISSION, sm.current)
    }

    @Test
    fun `stop stays disabled until explicit reopen`() {
        val sm = TimerStateMachine()
        listOf(LaunchEvent.AppOpened, LaunchEvent.PermissionGranted,
            LaunchEvent.Calibrated, LaunchEvent.GameForeground).forEach { sm.transition(it) }
        assertEquals(TimerServiceState.DISABLED, sm.transition(LaunchEvent.Stop))
        // 停止后 GameForeground 不会复活
        assertEquals(TimerServiceState.DISABLED, sm.current)
        assertEquals(TimerServiceState.NEEDS_PERMISSION, sm.transition(LaunchEvent.AppOpened))
    }

    @Test
    fun `session lost during monitoring requires new consent`() {
        val sm = TimerStateMachine()
        listOf(LaunchEvent.AppOpened, LaunchEvent.PermissionGranted,
            LaunchEvent.Calibrated, LaunchEvent.GameForeground).forEach { sm.transition(it) }
        assertEquals(TimerServiceState.NEEDS_PERMISSION, sm.transition(LaunchEvent.SessionLost))
    }
}
