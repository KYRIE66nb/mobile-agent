package xyz.chouxuewei.mobile_agent.substitution

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import java.io.File
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import xyz.chouxuewei.mobile_agent.MainActivity
import xyz.chouxuewei.mobile_agent.core.AgentLog
import xyz.chouxuewei.mobile_agent.core.substitution.DotState
import xyz.chouxuewei.mobile_agent.core.substitution.LaunchEvent
import xyz.chouxuewei.mobile_agent.core.substitution.SceneVerdict
import xyz.chouxuewei.mobile_agent.core.substitution.TimerConfig
import xyz.chouxuewei.mobile_agent.core.substitution.TimerEvent
import xyz.chouxuewei.mobile_agent.core.substitution.TimerServiceState
import xyz.chouxuewei.mobile_agent.core.substitution.TimerSide
import xyz.chouxuewei.mobile_agent.device.accessibility.AgentAccessibilityService
import xyz.chouxuewei.mobile_agent.device.capture.AccessibilityFrameSource
import xyz.chouxuewei.mobile_agent.device.capture.FrameAccess
import xyz.chouxuewei.mobile_agent.device.capture.projection.ProjectionCapture
import xyz.chouxuewei.mobile_agent.prototype.PrototypeApplication

/**
 * 前台事件的查询起点。首次取两分钟；之后只查上次查询以来的增量（重叠 10s 容忍事件迟到），
 * 休眠多久就补查多久，不会漏掉期间的切换。墙钟被调回时起点会落在未来而永远查空，退回首查窗口。
 */
internal fun usageQueryStart(nowMs: Long, lastQueryMs: Long?): Long =
    if (lastQueryMs == null || lastQueryMs > nowMs) nowMs - 120_000 else lastQueryMs - 10_000

/**
 * 替身计时前台服务：持有 MediaProjection 采集会话 + 检测引擎 + 悬浮窗。
 * 只做本地观察/推断/计时——不注入输入、不联网、不读内存。
 *
 * 线程约定：会话状态只在主线程改写；采集线程只跑 [onFrame]，读到的字段一律 @Volatile，
 * 识别状态由 [SubstitutionDetector] 自己加锁。
 */
class SubstitutionTimerService : Service() {

    data class UiState(
        val detail: String = "",
        val selfDots: Int = -1,
        val enemyDots: Int = -1,
        /** HUD 有效与帧流存活是两个独立状态，不能混成一个看门狗条件。 */
        val hudValid: Boolean = false,
        val gameInForeground: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** 会话级协程（状态/配置监听、看门狗、前台轮询、刷新）：随会话结束整体取消，重开不会叠加。 */
    private var session: CoroutineScope? = null
    /** 从受理 START 到收尾完成；启动过程中的重复 START/STOP 也据此裁决。 */
    private var started = false
    private var lastStartId = 0

    /** 当前投影与采集。停止/切通道时先置空再 stop：回调据此识别"已不是当前会话"并忽略。 */
    private var projection: MediaProjection? = null
    private var capture: ProjectionCapture? = null
    /** 无障碍截屏兜底通道：录屏抢投影时启用，与 MediaProjection 完全独立。 */
    private var a11ySource: AccessibilityFrameSource? = null
    /** 后台期捕获死亡的挂起标记：回前台时优先切无障碍兜底再丢会话。 */
    private var captureDead = false
    private var starvation = CaptureStarvation(rebindOnly = false)
    /** 当前帧源通道标识（诊断记录用）：projection | a11y。 */
    @Volatile private var captureChannel = CHANNEL_PROJECTION
    /** 采集线程最近一帧到达时刻——VirtualDisplay 被系统夺走时帧流静默，靠它兜底。 */
    @Volatile private var lastFrameAt = 0L

    @Volatile private var config: TimerConfig? = null
    @Volatile private var detector: SubstitutionDetector? = null
    /** 本地诊断记录器：仅在用户开启 diagnosticsEnabled 时创建。 */
    @Volatile private var diag: DiagnosticRecorder? = null
    @Volatile private var overlay: SubstitutionOverlay? = null
    /** 待确认的校准底图：下一次前台轮询确认当时仍在游戏里才发布。 */
    @Volatile private var previewCandidate: Bitmap? = null
    /** 刷新请求：采集线程出结果即唤醒刷新循环，不必等下一个节拍。 */
    private val renderRequests = Channel<Unit>(Channel.CONFLATED)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopSession()
            else -> if (started) handleSessionAction(intent) else stopSelf(startId)
        }
        // 投影令牌随进程失效，系统重建出来的空服务无事可做
        return START_NOT_STICKY
    }

    private fun handleSessionAction(intent: Intent?) {
        when (intent?.action) {
            ACTION_PAUSE -> pauseSession()
            ACTION_RESUME -> resumeSession()
            ACTION_RESET -> {
                AgentLog.i(TAG) { "manual reset" }
                detector?.reset()
                leavePausedState()
                pushState(detail = "已重置计时，重新建立基线")
                requestRender()
            }
            ACTION_DIAG_MARK -> {
                val kind = intent.getStringExtra(EXTRA_DIAG_MARK) ?: "mark"
                AgentLog.i(TAG) { "diag mark=$kind diag=${diag != null}" }
                val (geoW, geoH) = detector?.frameSize() ?: (0 to 0)
                diag?.record(
                    atMs = SystemClock.elapsedRealtime(), clock = "elapsedRealtime",
                    channel = captureChannel, geoW = geoW, geoH = geoH,
                    scene = "", battle = false,
                    selfCount = null, enemyCount = null, mark = kind,
                )
                pushState(detail = if (kind == "missed") "已标记：刚才漏了" else "已标记：刚才错了")
            }
            ACTION_SWAP -> {
                val cfg = config ?: return
                // 显式选边：EXTRA_SELF_LEFT=true → 我方在左（swapSides=false）
                val selfOnLeft = intent.getBooleanExtra(EXTRA_SELF_LEFT, !cfg.swapSides)
                val targetSwap = !selfOnLeft
                if (targetSwap != cfg.swapSides) {
                    val app = application as PrototypeApplication
                    scope.launch { app.substitutionSettings.setSwapSides(targetSwap) }
                }
                AgentLog.i(TAG) { "side select selfOnLeft=$selfOnLeft swapSides=$targetSwap" }
                pushState(detail = if (selfOnLeft) "我方在左 · 敌方在右" else "我方在右 · 敌方在左")
            }
        }
    }

    private fun handleStart(intent: Intent) {
        if (started) return // 幂等：多次 START 复用同一会话
        // 令牌一次性：送达即视为已消费。启动失败还留着，下次打开 App 会反复拿死令牌重试而不再弹授权
        SubstitutionTimerCoordinator.dropPendingConsent()
        // FGS 契约：无论授权结果如何都必须先 startForeground，否则系统按超时杀进程
        try {
            startForegroundWithNotification()
        } catch (t: Throwable) {
            // API 34+ 授权已失效（锁屏/被抢占）时这里直接抛 SecurityException，不接住就是闪退
            AgentLog.e(TAG, t) { "startForeground rejected" }
            endSession("录屏授权已失效，请重新授权") {
                SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.PermissionDenied)
            }
            return
        }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            AgentLog.w(TAG) { "consent invalid: code=$resultCode data=${data != null}" }
            endSession("录屏授权被拒绝") {
                SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.PermissionDenied)
            }
            return
        }
        started = true
        _uiState.value = UiState()
        getSystemService(NotificationManager::class.java)?.cancel(NOTICE_ID)
        val session = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { this.session = it }
        session.launch {
            try {
                openSession(session, resultCode, data)
            } catch (e: CancellationException) {
                throw e // 启动途中被停止，收尾已由停止方完成
            } catch (t: Throwable) {
                AgentLog.e(TAG, t) { "session start failed" }
                endSession("采集启动失败：${t.message}", notice = true) {
                    SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.Failed(t.message ?: "start failed"))
                }
            }
        }
    }

    private suspend fun openSession(session: CoroutineScope, resultCode: Int, data: Intent) {
        val settings = (application as PrototypeApplication).substitutionSettings
        val cfg = settings.current().also { config = it }
        val proj = getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
            ?: error("MediaProjection 创建失败")
        projection = proj
        // 官方要求：创建捕获前先注册停止回调（handler=null → 回调在主线程）
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // 统一走裁决链：先无障碍兜底、后台则挂起回前台再判——
                // 系统收回投影≠会话终结（录屏抢占/息屏都会触发）
                if (projection === proj) onCaptureLost("系统已停止屏幕共享")
            }
            override fun onCapturedContentResize(width: Int, height: Int) {
                // 内容尺寸变化（旋转/分辨率切换）：resize 存活 VD，不重复消费一次性授权
                AgentLog.i(TAG) { "captured content resized ${width}x$height" }
                capture?.resize(width, height, resources.displayMetrics.densityDpi)
            }
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                // 内容不可见（息屏/受保护页面）：帧流会静默——记录供帧流看门狗裁决
                AgentLog.i(TAG) { "captured content visible=$isVisible" }
            }
        }, null)
        detector = SubstitutionDetector(cfg, clock = SystemClock::elapsedRealtime)
        diag = newRecorder(cfg)
        SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.PermissionGranted)
        if (cfg.calibrated) SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.Calibrated)
        pushState(detail = standbyDetail(cfg))
        overlay = SubstitutionOverlay(this, settings)
        startCapture(proj)
        startForegroundWatch(session)
        startRenderLoop(session)
        startCaptureWatchdog(session)
        // 协调器状态机是唯一事实源：服务只跟随它刷新通知与悬浮窗，不另存一份状态
        session.launch {
            SubstitutionTimerCoordinator.state.collect {
                updateNotification()
                requestRender()
            }
        }
        session.launch { settings.config.collect(::onConfigChanged) }
    }

    private fun standbyDetail(cfg: TimerConfig): String = when {
        cfg.gamePackage.isBlank() -> "尚未选择目标游戏，请在设置页选择"
        cfg.calibrated -> "等待进入目标游戏"
        else -> "请在设置页完成豆槽校准后开始识别"
    }

    /** 设置热更新：识别相关的取舍在 [SubstitutionDetector.applyConfig]，悬浮窗位置等变化不影响识别。 */
    private fun onConfigChanged(new: TimerConfig) {
        val old = config ?: return
        config = new
        detector?.applyConfig(new)
        if (old.diagnosticsEnabled != new.diagnosticsEnabled) diag = newRecorder(new)
        if (old.gamePackage.isBlank() != new.gamePackage.isBlank()) pushState(detail = standbyDetail(new))
        if (!old.calibrated && new.calibrated && _uiState.value.gameInForeground) {
            // 游戏中完成校准：立即重评估前台状态，不必等离开再回来
            SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.GameForeground)
            overlay?.show()
        }
        requestRender()
    }

    private fun newRecorder(cfg: TimerConfig): DiagnosticRecorder? {
        if (!cfg.diagnosticsEnabled) return null
        AgentLog.i(TAG) { "diagnostics enabled: local records only" }
        val app = application as PrototypeApplication
        // 用进程级作用域：会话结束时已排队的记录仍要写完
        return DiagnosticRecorder(
            File(filesDir, "subtimer_diag"),
            io = { block -> app.applicationScope.launch(diagnosticsIo) { block() } },
        )
    }

    private fun startCapture(proj: MediaProjection) {
        val screen = getSystemService(WindowManager::class.java).realScreenSize()
        val source = ProjectionCapture()
        captureChannel = CHANNEL_PROJECTION
        starvation = CaptureStarvation(rebindOnly = Build.VERSION.SDK_INT >= 34)
        source.start(
            proj, screen.x, screen.y, resources.displayMetrics.densityDpi,
            onFrame = ::onFrame,
            onClosed = { reason -> scope.launch { if (capture === source) onCaptureLost(reason) } },
        )
        capture = source
    }

    /** 捕获会话关闭：令牌真死前先看无障碍兜底能不能接住（录屏共存），不行才丢会话。 */
    private fun onCaptureLost(reason: String) {
        if (canUseA11yCapture()) {
            AgentLog.w(TAG) { "projection lost ($reason), switching to a11y capture" }
            switchToA11yCapture()
        } else if (!watchingGame()) {
            // 后台/息屏时捕获死亡（投影被系统收走、屏幕不渲染）是常态，
            // 无障碍此刻多半还没重连——先挂起，回前台由前台监听裁决
            captureDead = true
            AgentLog.w(TAG) { "capture lost in background ($reason), deferred" }
            pushState(detail = "捕获已断开，回到游戏时自动恢复")
        } else {
            onSessionLost(reason)
        }
    }

    /** 游戏在前台且屏幕亮着。息屏不产生前台切换事件，只看前台包名会把息屏期间的断流误判成会话已死。 */
    private fun watchingGame(): Boolean = _uiState.value.gameInForeground &&
        getSystemService(PowerManager::class.java)?.isInteractive != false

    /** 采集线程回调：监视中按 frameIntervalMs 采样判定；缩略预览帧节流产出供校准页。 */
    private fun onFrame(access: FrameAccess) {
        val now = SystemClock.elapsedRealtime()
        lastFrameAt = now
        val detector = detector ?: return
        // 只处理"游戏在前台"的帧：离开游戏预览即冻结，保住最后一帧游戏画面供校准
        if (!_uiState.value.gameInForeground) return
        // 校准页依赖这最后一帧，没人看也得产出；已校准后只为重新标定备用，放慢以省整帧拷贝
        val previewInterval = when {
            previewEnabled -> 500
            config?.calibrated == true -> 3000
            else -> 1000
        }
        if (now - lastPreviewAt > previewInterval) {
            lastPreviewAt = now
            previewCandidate = access.snapshot(PREVIEW_WIDTH) // 旧帧交给 GC：Compose 可能仍持有引用，不能 recycle
        }
        if (SubstitutionTimerCoordinator.state.value != TimerServiceState.MONITORING) return
        val frame = detector.observe(access, now, overlayInFrame(access.width, access.height)) ?: return

        val events = frame.result.events
        val selfCount = frame.result.counts[TimerSide.SELF]
        val enemyCount = frame.result.counts[TimerSide.ENEMY]
        val before = _uiState.value
        _uiState.update {
            it.copy(
                selfDots = selfCount ?: -1,
                enemyDots = enemyCount ?: -1,
                // 锚点配置后 hudValid 只反映真实 HUD 证据；
                // 未标定时沿用"至少一侧计数有效"的弱信号并在状态文案明示未验证
                hudValid = when (frame.scene) {
                    SceneVerdict.BATTLE -> true
                    SceneVerdict.NOT_BATTLE -> false
                    SceneVerdict.UNVERIFIED -> selfCount != null || enemyCount != null
                },
                detail = events.fold(it.detail) { detail, e -> eventDetail(e) ?: detail },
            )
        }
        // 先上屏再做取证：计时起算后不能等诊断的像素拷贝
        if (events.isNotEmpty() || _uiState.value != before) requestRender()
        for (e in events) AgentLog.i(TAG) { "event $e" }
        diag?.let { recordDiagnostics(it, access, frame, now) }
    }

    private fun eventDetail(e: TimerEvent): String? = when (e) {
        is TimerEvent.AmbiguousDrop ->
            if (e.reason == "collapse") "豆行整排消失（疑似转场），未计时"
            else "疑似豆数变化（触发时刻不可知），未自动计时"
        is TimerEvent.MultiDrop -> "一次掉多豆/连续扣豆，未计时"
        is TimerEvent.GainFlickerIgnored -> "涨豆后瞬间掉豆（疑似奥义清豆），未计时"
        is TimerEvent.CooldownDrop -> "冷却期内出现其他扣豆（已记备选结束点）"
        is TimerEvent.TimerRetracted -> "计时被新证据推翻（${e.reason}），已恢复上一计时"
        else -> null
    }

    /**
     * 诊断取证（仅开启诊断时）：每帧记观察序列；事件时刻另存豆槽 1:1 小块与整屏缩略图，
     * "替身没算"纠纷时能直接回看分类器当时的输入。像素拷贝必须在回调线程内同步完成：
     * 底层 Image/Bitmap 在 onFrame 返回后立即释放。
     */
    private fun recordDiagnostics(
        diag: DiagnosticRecorder, access: FrameAccess, frame: SubstitutionDetector.Observation, now: Long,
    ) {
        val events = frame.result.events
        diag.record(
            atMs = now, clock = "elapsedRealtime", channel = captureChannel,
            geoW = access.width, geoH = access.height,
            scene = frame.scene.name, battle = frame.scene != SceneVerdict.NOT_BATTLE,
            selfCount = frame.result.counts[TimerSide.SELF],
            enemyCount = frame.result.counts[TimerSide.ENEMY],
            selfCells = frame.selfCells?.map(::cellCode),
            enemyCells = frame.enemyCells?.map(::cellCode),
            events = events.map { it.toString() },
        )
        // 基线类事件在大厅等非对局画面会反复出现，存图会把对局证据挤出限额
        val evidence = events.firstOrNull { it !is TimerEvent.BaselineReset && it !is TimerEvent.CountConfirmed } ?: return
        diag.dumpCrops("ev", now, frame.cellRects.flatMap { (side, row) ->
            row.mapIndexedNotNull { i, c ->
                access.crop(c[0], c[1], c[2], c[3])?.let { "${side.name.lowercase()}$i" to it }
            }
        })
        annotatedSnapshot(access, frame)?.let { diag.dumpEventFrame(evidence::class.simpleName ?: "event", now, it) }
    }

    /** 采样格叠画到缩略图上：直接看出格子有没有对准豆。 */
    private fun annotatedSnapshot(access: FrameAccess, frame: SubstitutionDetector.Observation): Bitmap? =
        runCatching {
            val raw = access.snapshot(640)
            // createBitmap(IntArray,..) 产不可变位图，Canvas 需要可变副本
            val bmp = if (raw.isMutable) raw else raw.copy(Bitmap.Config.ARGB_8888, true).also { raw.recycle() }
            val scale = bmp.width.toFloat() / access.width
            val canvas = android.graphics.Canvas(bmp)
            val paint = android.graphics.Paint().apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 2f
            }
            for ((side, row) in frame.cellRects) {
                paint.color = if (side == TimerSide.SELF) 0xFF81C784.toInt() else 0xFFFF7043.toInt()
                for (c in row) canvas.drawRect(c[0] * scale, c[1] * scale, c[2] * scale, c[3] * scale, paint)
            }
            bmp
        }.onFailure { AgentLog.e(TAG, it) { "event frame snapshot failed" } }.getOrNull()

    /** 与 DiagJson 回放约定的单格编码：L=亮 E=灭 U=未知。 */
    private fun cellCode(state: DotState): String = when (state) {
        DotState.LIT -> "L"; DotState.EMPTY -> "E"; DotState.UNKNOWN -> "U"
    }

    /** 自家悬浮窗在投影帧里的矩形；无障碍通道只截游戏窗口，不会截进来。 */
    private fun overlayInFrame(frameW: Int, frameH: Int): IntArray? =
        if (captureChannel != CHANNEL_PROJECTION) null else overlay?.bounds?.inFrame(frameW, frameH)

    private fun requestRender() { renderRequests.trySend(Unit) }

    /**
     * 悬浮窗刷新循环：唯一的写入方，刷新频率与检测频率解耦。有计时在跑按 100ms 走字，
     * 空闲降到 500ms；引擎产出事件或读数变化时由 [requestRender] 立即唤醒，不受节拍影响。
     */
    private fun startRenderLoop(session: CoroutineScope) {
        session.launch {
            while (true) {
                val nextMs = renderOverlay()
                withTimeoutOrNull(nextMs) { renderRequests.receive() }
            }
        }
    }

    /** 刷新一次悬浮窗，返回距下次例行刷新的间隔。 */
    private fun renderOverlay(): Long {
        val overlay = overlay?.takeIf { it.shown } ?: return RENDER_HIDDEN_MS
        val detector = detector ?: return RENDER_HIDDEN_MS
        val now = SystemClock.elapsedRealtime()
        val state = SubstitutionTimerCoordinator.state.value
        val ui = _uiState.value
        val (selfTimer, enemyTimer) = detector.timers(now)
        val (frameW, frameH) = detector.frameSize()
        val silentMs = now - lastFrameAt
        if (silentMs > FRAME_SILENT_MS && captureChannel == CHANNEL_PROJECTION) overlay.nudge()
        overlay.updateTimers(
            selfTimer, enemyTimer, now, config?.showSelfTimer ?: true,
            paused = state == TimerServiceState.PAUSED,
            monitoring = state == TimerServiceState.MONITORING,
            selfDots = ui.selfDots, enemyDots = ui.enemyDots,
            captureAlive = silentMs < 1500, hudOk = ui.hudValid,
            // 悬浮窗正压着豆排：投影帧会截进自家悬浮窗，被压格的读数不可用
            overlayOverlap = overlayInFrame(frameW, frameH)?.let(detector::coversBeads) == true,
        )
        val counting = listOf(selfTimer, enemyTimer).any { it.remaining(now) > 0 || it.altRemaining(now) > 0 }
        return if (counting) RENDER_COUNTING_MS else RENDER_IDLE_MS
    }

    /** 帧流看门狗：监视中却持续无帧 = VirtualDisplay 被夺走（系统录屏抢投影，MIUI 单投影互斥）
     *  或采集线程死亡。先原地重建；仍饿则切无障碍截屏通道（与投影完全独立、与录屏共存）。 */
    private fun startCaptureWatchdog(session: CoroutineScope) {
        session.launch {
            while (true) {
                delay(1000)
                if (SubstitutionTimerCoordinator.state.value != TimerServiceState.MONITORING || !watchingGame()) {
                    starvation.disarm()
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                val verdict = starvation.check(now, lastFrameAt)
                if (verdict == CaptureStarvation.Verdict.ALIVE) continue
                AgentLog.w(TAG) { "$captureChannel starved ${now - lastFrameAt}ms -> $verdict captureDead=$captureDead" }
                val a11y = a11ySource
                when {
                    a11y != null -> {
                        // 无障碍通道已激活却饿：服务断连→丢会话，否则重建帧源
                        if (AgentAccessibilityService.connected == null) {
                            onSessionLost("无障碍服务被系统关闭")
                        } else {
                            a11y.stop()
                            startA11yCapture()
                        }
                    }
                    captureDead || verdict == CaptureStarvation.Verdict.DEAD ->
                        onCaptureLost("画面捕获被系统中断且无法恢复")
                    else -> capture?.restart()
                }
            }
        }
    }

    private fun canUseA11yCapture(): Boolean =
        Build.VERSION.SDK_INT >= 34 && AgentAccessibilityService.connected != null

    /** 放弃投影通道，切换到无障碍截屏（系统录屏共存模式）。调用前须确认 [canUseA11yCapture]。 */
    private fun switchToA11yCapture() {
        captureDead = false
        releaseProjection()
        startA11yCapture()
        pushState(detail = "已切换无障碍捕获（可与录屏共存）")
    }

    private fun startA11yCapture() {
        val svc = AgentAccessibilityService.connected ?: return
        val cfg = config ?: return
        captureChannel = CHANNEL_A11Y
        starvation = CaptureStarvation(rebindOnly = true)
        a11ySource = AccessibilityFrameSource(
            svc, android.view.Display.DEFAULT_DISPLAY, cfg.gamePackage,
            wanted = { _uiState.value.gameInForeground },
            onFrame = ::onFrame,
        ).also { it.start() }
        AgentLog.i(TAG) { "a11y capture started pkg=${cfg.gamePackage}" }
    }

    /** 前台包名轮询：只在会话存活期间进行。判定与状态转移都在主线程，只有查询本身切 IO。 */
    private fun startForegroundWatch(session: CoroutineScope) {
        val usm = getSystemService(UsageStatsManager::class.java)
        session.launch {
            var lastKnown: String? = null
            var lastQueryAt: Long? = null
            var lastInGame: Boolean? = null
            var nonGamePolls = 0
            var blind = false
            while (true) {
                // 必须在查询之前取：离开游戏到被发现之间还会来帧，那时的画面已经是桌面或本 App
                val candidate = previewCandidate
                val queryAt = System.currentTimeMillis()
                // 增量窗口无事件时保持上次判定——切换事件只发生在跳转瞬间，
                // 查空不等于"离开了游戏"
                val pkg = withContext(Dispatchers.IO) {
                    foregroundPackageSince(usm, usageQueryStart(queryAt, lastQueryAt), queryAt)
                } ?: lastKnown
                lastQueryAt = queryAt
                lastKnown = pkg
                val cfg = config ?: return@launch
                if (blind != (pkg == null)) {
                    // 刚从本 App 出来却一条前台事件都查不到：没有使用情况访问权限，会一直等下去
                    blind = pkg == null
                    pushState(
                        detail = if (blind) "检测不到前台应用，请授予使用情况访问权限" else standbyDetail(cfg),
                    )
                }
                val inGame = cfg.gamePackage.isNotBlank() && pkg == cfg.gamePackage
                // 自愈：已在游戏内但状态停在 WAITING（如 PAUSED→Resume 后前台包未变化，
                // 不会再发 GameForeground）→ 每轮轮询补发，转移本身是幂等的
                if (inGame && SubstitutionTimerCoordinator.state.value == TimerServiceState.WAITING_FOR_GAME) {
                    SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.GameForeground)
                }
                // 后台期捕获死亡的延迟裁决：回游戏时无障碍已连上就切兜底，
                // 还没连上就继续挂着等下一轮（投影令牌已死，不急着判死）
                if (inGame && captureDead && canUseA11yCapture()) {
                    AgentLog.i(TAG) { "dead capture + game foreground → a11y fallback" }
                    switchToA11yCapture()
                }
                if (inGame != lastInGame) {
                    if (inGame) {
                        nonGamePolls = 0
                        lastInGame = true
                        AgentLog.i(TAG) { "foreground pkg=$pkg inGame=$inGame" }
                        onGameEntered(cfg)
                    } else if (++nonGamePolls >= 2) {
                        // 连续两次不在前台才算离开：吞掉手势侧栏的瞬时前台抖动
                        lastInGame = false
                        AgentLog.i(TAG) { "foreground pkg=$pkg inGame=$inGame" }
                        onGameLeft()
                    }
                } else {
                    nonGamePolls = if (inGame) 0 else nonGamePolls + 1
                }
                _uiState.update { it.copy(gameInForeground = inGame) }
                if (!inGame) previewCandidate = null else if (candidate != null) _preview.value = candidate
                delay(900)
            }
        }
    }

    private fun onGameEntered(cfg: TimerConfig) {
        SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.GameForeground)
        // 进游戏：重建基线，首组稳定帧只建基线不计时
        detector?.resetBaseline("foreground_enter")
        // 校准完成才挂计时悬浮窗，未校准期间不显示"监视中"误导
        if (cfg.calibrated) overlay?.show()
        // 未校准不进 MONITORING——不能伪装成"识别中"；预览帧照产供校准用
        when (SubstitutionTimerCoordinator.state.value) {
            TimerServiceState.MONITORING -> if (!captureDead) pushState(detail = "")
            TimerServiceState.NEEDS_CALIBRATION -> pushState(detail = "已进入游戏——回设置页完成校准后开始识别")
            else -> Unit
        }
        requestRender()
    }

    private fun onGameLeft() {
        // 首次判定"不在游戏"也会走到这里：没进过游戏就不能用"已离开"盖掉待机/缺权限提示
        val wasMonitoring = SubstitutionTimerCoordinator.state.value == TimerServiceState.MONITORING
        SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.GameLeft)
        overlay?.hide()
        detector?.resetBaseline("foreground_leave")
        if (wasMonitoring) pushState(detail = "已离开游戏")
    }

    private fun foregroundPackageSince(usm: UsageStatsManager, begin: Long, end: Long): String? {
        val events = usm.queryEvents(begin, end)
        var pkg: String? = null
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
            ) {
                pkg = event.packageName
            }
        }
        return pkg
    }

    private fun pauseSession() {
        SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.Pause)
        // 未校准时状态机不接受 Pause：引擎不能单独停下，否则界面上没有"继续"可点，校准完也不识别
        if (SubstitutionTimerCoordinator.state.value != TimerServiceState.PAUSED) return
        detector?.pause()
        pushState(detail = "已暂停本次（倒计时仍按截止时间计）")
    }

    private fun resumeSession() {
        detector?.resume()
        leavePausedState()
        pushState(detail = "")
    }

    /** Resume 只会回到 WAITING_FOR_GAME——人还在游戏里时立刻补发 GameForeground。 */
    private fun leavePausedState() {
        SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.Resume)
        if (_uiState.value.gameInForeground) {
            SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.GameForeground)
        }
    }

    private fun stopSession() {
        getSystemService(NotificationManager::class.java)?.cancel(NOTICE_ID)
        endSession { SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.Stop) }
    }

    private fun onSessionLost(reason: String) {
        AgentLog.e(TAG) {
            "session lost: $reason (inGame=${_uiState.value.gameInForeground} channel=$captureChannel " +
                "a11y=${AgentAccessibilityService.connected != null})"
        }
        endSession("$reason，返回 App 重新授权", notice = true) {
            SubstitutionTimerCoordinator.onLaunchEvent(LaunchEvent.SessionLost)
        }
    }

    /**
     * 会话收尾的唯一出口：释放资源、落状态、退出服务。
     * @param notice 非用户主动结束：悬浮窗与常驻通知都会消失，另发一条通知说明原因，
     *   否则人在游戏里只看到计时没了
     */
    private fun endSession(detail: String = "", notice: Boolean = false, transition: () -> Unit) {
        releaseSession()
        _uiState.value = UiState(detail = detail)
        transition()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (notice) {
            getSystemService(NotificationManager::class.java)?.notify(NOTICE_ID, buildNotice(detail))
        }
        // 带 startId：收尾期间又到了新的 START 时不能把它一起停掉
        stopSelf(lastStartId)
    }

    /** 释放会话持有的一切；幂等。 */
    private fun releaseSession() {
        started = false
        session?.cancel(); session = null
        a11ySource?.stop(); a11ySource = null
        releaseProjection()
        captureDead = false
        overlay?.destroy(); overlay = null
        previewCandidate = null
        detector = null
        diag = null
    }

    private fun releaseProjection() {
        val source = capture; val proj = projection
        capture = null; projection = null
        // 投影令牌归采集会话停；采集没建起来（启动途中失败/被停止）时在这里停，否则投屏图标一直挂着
        if (source != null) source.stop() else proj?.stop()
    }

    /** 只推说明文本；状态以 SubstitutionTimerCoordinator 状态机为准。 */
    private fun pushState(detail: String) {
        _uiState.update { it.copy(detail = detail) }
        updateNotification()
    }

    private fun startForegroundWithNotification() {
        createChannel()
        val type = if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else 0
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification("替身计时器运行中"), type)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification("替身计时器运行中"))
        }
    }

    private fun updateNotification() {
        if (!started) return
        val text = when (SubstitutionTimerCoordinator.state.value) {
            // 用户停止系统屏幕共享后也会走到无障碍通道，必须说明仍在截图以及如何结束
            TimerServiceState.MONITORING -> if (captureChannel == CHANNEL_A11Y) "识别中（改用无障碍截图）— 点「停止」结束"
            else "识别中 — 替身冷却会显示在游戏上方"
            TimerServiceState.WAITING_FOR_GAME -> "等待进入游戏"
            TimerServiceState.PAUSED -> "已暂停"
            TimerServiceState.NEEDS_CALIBRATION -> "需要校准豆槽位置"
            else -> "替身计时器运行中"
        }
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val paused = SubstitutionTimerCoordinator.state.value == TimerServiceState.PAUSED
        val pauseAction = NotificationCompat.Action.Builder(
            null,
            if (paused) "继续" else "暂停本次",
            PendingIntent.getService(
                this, 1,
                Intent(this, SubstitutionTimerService::class.java).setAction(
                    if (paused) ACTION_RESUME else ACTION_PAUSE
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        ).build()
        val stopAction = NotificationCompat.Action.Builder(
            null, "停止",
            PendingIntent.getService(
                this, 2,
                Intent(this, SubstitutionTimerService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        ).build()
        return notificationBuilder(text)
            .setOngoing(true)
            .addAction(pauseAction)
            .addAction(stopAction)
            .build()
    }

    /** 会话意外结束的说明通知：可划掉，点按回设置页重新授权。 */
    private fun buildNotice(text: String): Notification =
        notificationBuilder(text).setAutoCancel(true).build()

    private fun notificationBuilder(text: String): NotificationCompat.Builder =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("替身计时器")
            .setContentText(text)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java).setAction(ACTION_OPEN_SETTINGS),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "替身计时器", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onDisplayChanged()
    }

    override fun onDestroy() {
        releaseSession()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "xyz.chouxuewei.mobile_agent.substitution.START"
        const val ACTION_PAUSE = "xyz.chouxuewei.mobile_agent.substitution.PAUSE"
        const val ACTION_RESUME = "xyz.chouxuewei.mobile_agent.substitution.RESUME"
        const val ACTION_RESET = "xyz.chouxuewei.mobile_agent.substitution.RESET"
        const val ACTION_SWAP = "xyz.chouxuewei.mobile_agent.substitution.SWAP"
        const val EXTRA_SELF_LEFT = "xyz.chouxuewei.mobile_agent.substitution.SELF_LEFT"
        const val ACTION_DIAG_MARK = "xyz.chouxuewei.mobile_agent.substitution.DIAG_MARK"
        const val EXTRA_DIAG_MARK = "xyz.chouxuewei.mobile_agent.substitution.DIAG_MARK_KIND"
        const val ACTION_STOP = "xyz.chouxuewei.mobile_agent.substitution.STOP"
        const val ACTION_OPEN_SETTINGS = "xyz.chouxuewei.mobile_agent.substitution.OPEN_SETTINGS"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "substitution_timer"
        private const val NOTIFICATION_ID = 9401
        private const val NOTICE_ID = 9402
        private const val TAG = "SubTimer"
        private const val CHANNEL_PROJECTION = "projection"
        private const val CHANNEL_A11Y = "a11y"

        /**
         * 帧流静默超过此值就让悬浮窗重绘一次，逼虚拟屏出帧（见 SubstitutionOverlay.nudge）。
         * 须小于空闲刷新间隔：静止画面下仍有约 2fps，证据空白不会越过 uncertainGapMs。
         */
        private const val FRAME_SILENT_MS = 400L
        private const val RENDER_COUNTING_MS = 100L
        private const val RENDER_IDLE_MS = 500L
        private const val RENDER_HIDDEN_MS = 1000L

        /** 诊断写盘单线程：记录要按序追加，限额清理也不能并发。 */
        private val diagnosticsIo = Dispatchers.IO.limitedParallelism(1)

        private val _uiState = MutableStateFlow(UiState())
        val uiState: StateFlow<UiState> = _uiState

        private val _preview = MutableStateFlow<Bitmap?>(null)
        /** 校准页实时预览：内存帧，不落盘不上传。 */
        val preview: StateFlow<Bitmap?> = _preview

        /** 校准页打开时置位，加快预览帧产出；关闭时仍低频产出最后一帧供稍后校准。 */
        @Volatile var previewEnabled = false
        @Volatile private var lastPreviewAt = 0L
        private const val PREVIEW_WIDTH = 480
    }
}
