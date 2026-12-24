package xyz.chouxuewei.mobile_agent.triggers

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import xyz.chouxuewei.mobile_agent.core.AgentLog
import xyz.chouxuewei.mobile_agent.prototype.PrototypeApplication

/**
 * 定时任务执行期间的占位作业。闹钟广播结束后应用就算缓存进程，系统会在几秒后冻结它，WakeLock 拦不住；
 * 有作业在运行的进程不会被冻结。任务本身仍由 TriggerManager 执行：作业被系统拒绝或提前收回时，
 * 只是退回没有保活的状态，不会重复执行也不会中断任务。
 */
class TriggerKeepAliveJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var waiting: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val triggers = (applicationContext as? PrototypeApplication)?.triggers ?: return false
        waiting = scope.launch {
            // 进程被杀后系统可能单独拉起本作业，此时集合为空，会立即结束。
            triggers.running.first { it.isEmpty() }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        waiting?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 0x54_0001

        fun request(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            fun schedule(configure: JobInfo.Builder.() -> Unit) = runCatching {
                val job = JobInfo.Builder(JOB_ID, ComponentName(context, TriggerKeepAliveJob::class.java)).apply(configure).build()
                scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            // 加急作业会立即开始，但只有 Android 12 起才有，且每天有额度；其余情况用零延迟的普通作业。
            val accepted = (Build.VERSION.SDK_INT >= 31 && schedule { setExpedited(true) }) || schedule { setOverrideDeadline(0) }
            if (!accepted) AgentLog.w("Triggers") { "keep_alive_job_rejected" }
        }
    }
}
