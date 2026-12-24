package xyz.chouxuewei.mobile_agent.substitution

import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import xyz.chouxuewei.mobile_agent.core.substitution.DiagJson

class DiagnosticRecorderTest {
    @get:Rule val temp = TemporaryFolder()

    private fun File.touch(name: String, modifiedAt: Long) =
        File(this, name).apply { writeText("x"); setLastModified(modifiedAt) }

    private fun DiagnosticRecorder.observe(at: Long, mark: String? = null) = record(
        atMs = at, clock = "test", channel = "projection", geoW = 1, geoH = 1,
        scene = "BATTLE", battle = true, selfCount = 4, enemyCount = 4, mark = mark,
    )

    @Test fun `pruning keeps the newest files by write time not by name`() {
        val dir = temp.root
        // 名字里的时刻是 elapsedRealtime：重启后归零，新文件的数字反而小
        dir.touch("frame_900000_a.jpg", 1_000_000)
        dir.touch("frame_990000_a.jpg", 2_000_000)
        dir.touch("frame_5000_a.jpg", 3_000_000)
        dir.touch("frame_12000_a.jpg", 4_000_000)
        dir.touch("crop_1.png", 500_000)
        DiagnosticRecorder.pruneOldest(dir, "frame_", keep = 2)
        assertEquals(setOf("frame_5000_a.jpg", "frame_12000_a.jpg", "crop_1.png"), dir.list()!!.toSet())
    }

    @Test fun `session files stay bounded across sessions`() {
        val dir = temp.root
        for (i in 1..6) dir.touch("diag_90000$i.jsonl", i * 1_000_000L)
        val recorder = DiagnosticRecorder(dir, maxSessionFiles = 3) { it() }
        recorder.observe(at = 100, mark = "missed")
        assertEquals(setOf("diag_900005.jsonl", "diag_900006.jsonl", "diag_100.jsonl"), dir.list()!!.toSet())
    }

    @Test fun `marks from the main thread do not corrupt the capture thread ring`() {
        val dir = temp.root
        // 落盘推迟到最后：两线程只争用 record 本身，且采集线程全程不停，保证真的重叠
        val writes = ConcurrentLinkedQueue<() -> Unit>()
        val recorder = DiagnosticRecorder(dir, ringSize = 8) { writes += it }
        val running = CountDownLatch(1)
        val marking = AtomicBoolean(true)
        val capture = thread {
            running.countDown()
            while (marking.get()) recorder.observe(1)
        }
        running.await()
        val marks = 5_000
        try {
            repeat(marks) { recorder.observe(1, mark = "missed") }
        } finally {
            marking.set(false)
            capture.join()
        }
        recorder.observe(1, mark = "last")
        writes.forEach { it() }
        val records = dir.listFiles()!!.single().readLines().map(DiagJson::decode)
        assertEquals(marks + 1, records.count { it.mark != null })
        assertEquals("序号不得重复", records.size, records.map { it.seq }.toSet().size)
    }

    @Test fun `legacy event frames are removed and nothing else`() {
        val legacy = temp.newFolder("subtimer_frames")
        legacy.touch("ev_1_CountConfirmed.jpg", 1_000_000)
        legacy.touch("ev_2_SubstitutionStarted.jpg", 1_000_000)
        legacy.touch("notes.txt", 1_000_000)
        val diag = temp.newFolder("subtimer_diag")
        diag.touch("diag_1.jsonl", 1_000_000)
        DiagnosticRecorder.purgeLegacyEventFrames(temp.root)
        assertEquals(listOf("notes.txt"), legacy.list()!!.toList())
        assertTrue(File(diag, "diag_1.jsonl").exists())
    }
}
