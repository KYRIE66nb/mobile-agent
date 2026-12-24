package xyz.chouxuewei.mobile_agent.substitution

import android.graphics.Bitmap
import xyz.chouxuewei.mobile_agent.core.AgentLog
import xyz.chouxuewei.mobile_agent.core.substitution.DiagJson
import xyz.chouxuewei.mobile_agent.core.substitution.ObservationRecord
import java.io.File

/**
 * 本地诊断记录器（用户主动开启，默认关闭）：
 * - 内存环形缓存保留最近 [ringSize] 条观察——漏检发生前也有上下文；
 * - 事件/手动标记时把环形缓存快照追加为 JSONL 会话文件；
 * - 事件时刻另存豆槽小块无损像素和一张带采样格的整屏缩略图；
 * - 数据留在应用私有目录、各类文件按限额滚动删除（跨会话有效）、绝不上传。
 *
 * 线程约定：record 可在采集线程与主线程（手动标记）并发调用；
 * 文件 IO 由 [io] 投递，必须按投递顺序串行执行。
 */
class DiagnosticRecorder(
    private val dir: File,
    private val ringSize: Int = 400,
    private val maxSessionFiles: Int = 20,
    private val maxEventFrames: Int = 80,
    private val maxCropFiles: Int = 640,
    private val io: (() -> Unit) -> Unit,
) {
    private val ring = ArrayDeque<ObservationRecord>(ringSize)
    private var seq = 0
    /** 本会话的 JSONL 文件；只在 [io] 内读写。 */
    private var sessionFile: File? = null
    /** 已落盘的最大 seq——事件落盘只增量追加，不重写环形缓存。 */
    private var lastWrittenSeq = -1

    /** 追加一条观察；mark!=null 的条目同时触发落盘。 */
    @Synchronized
    fun record(
        atMs: Long, clock: String, channel: String,
        geoW: Int, geoH: Int, scene: String, battle: Boolean,
        selfCount: Int?, enemyCount: Int?,
        selfCells: List<String>? = null, enemyCells: List<String>? = null,
        events: List<String> = emptyList(), mark: String? = null,
    ) {
        val rec = ObservationRecord(
            seq = seq++, atMs = atMs, clock = clock, channel = channel,
            geoW = geoW, geoH = geoH, scene = scene, battle = battle,
            selfCount = selfCount, enemyCount = enemyCount,
            selfCells = selfCells, enemyCells = enemyCells,
            events = events, mark = mark,
        )
        if (ring.size >= ringSize) ring.removeFirst()
        ring.addLast(rec)
        if (rec.events.isNotEmpty() || rec.mark != null) flush(rec)
    }

    /** 事件产生/手动标记 → 环形上下文中尚未落盘的观察增量追加到会话文件。 */
    private fun flush(trigger: ObservationRecord) {
        val fresh = ring.filter { it.seq > lastWrittenSeq }
        lastWrittenSeq = trigger.seq
        write("records") {
            val f = sessionFile ?: File(dir, "diag_${trigger.atMs}.jsonl").also { sessionFile = it }
            f.appendText(fresh.joinToString("\n") { DiagJson.encode(it) } + "\n")
            pruneOldest(dir, "diag_", maxSessionFiles)
        }
    }

    /** 事件时刻的取证小块（调用方保证已在回调线程内完成像素拷贝）。 */
    fun dumpCrops(tag: String, atMs: Long, crops: List<Pair<String, Bitmap>>) = write("crops") {
        crops.forEach { (name, bmp) ->
            File(dir, "crop_${atMs}_${tag}_$name.png")
                .outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        pruneOldest(dir, "crop_", maxCropFiles)
    }

    /** 事件时刻的整屏缩略图；[frame] 所有权移交给本方法。 */
    fun dumpEventFrame(kind: String, atMs: Long, frame: Bitmap) = write("event frame") {
        try {
            File(dir, "frame_${atMs}_$kind.jpg")
                .outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        } finally {
            frame.recycle()
        }
        pruneOldest(dir, "frame_", maxEventFrames)
    }

    private fun write(what: String, block: () -> Unit) = io {
        runCatching { dir.mkdirs(); block() }
            .onFailure { AgentLog.e(TAG, it) { "diagnostic $what write failed" } }
    }

    companion object {
        private const val TAG = "SubTimer"

        /**
         * 只留最近修改的 [keep] 个同类文件。不能按文件名排：名字里的时刻是 elapsedRealtime，
         * 位数不齐且重启归零，按名排会先删掉刚写的。
         */
        internal fun pruneOldest(dir: File, prefix: String, keep: Int) {
            val files = dir.listFiles { f -> f.name.startsWith(prefix) } ?: return
            if (files.size <= keep) return
            files.map { it to it.lastModified() }
                .sortedWith(compareBy({ it.second }, { it.first.name }))
                .dropLast(keep)
                .forEach { it.first.delete() }
        }

        /** 旧版不看诊断开关就把事件帧整屏落盘到 subtimer_frames，且从不清理——升级后清掉遗留。 */
        internal fun purgeLegacyEventFrames(filesDir: File) {
            File(filesDir, "subtimer_frames")
                .listFiles { f -> f.name.startsWith("ev_") && f.name.endsWith(".jpg") }
                ?.forEach { it.delete() }
        }
    }
}
