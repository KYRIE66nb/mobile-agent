package xyz.chouxuewei.mobile_agent.device.root

import xyz.chouxuewei.mobile_agent.core.localizedText
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import xyz.chouxuewei.mobile_agent.core.AppTarget
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** libsu 和 AIDL 只在设备模块内出现，上层只看到 DeviceGateway。 */
internal class RootBridge(private val context: Context) {
    @Volatile private var remote: IRootDevice? = null
    @Volatile private var connection: ServiceConnection? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    suspend fun connect(): IRootDevice {
        // Root 进程崩溃后断开回调可能还没送达，先确认 Binder 仍然存活。
        remote?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        // 自身超时要作为普通失败返回；withTimeout 抛出的取消异常会被上层误当成用户停止。
        return withTimeoutOrNull(CONNECT_TIMEOUT_MS) { bind() }
            ?: throw IllegalStateException(localizedText("连接 Root 服务超时", "Timed out connecting to the Root service."))
    }

    private suspend fun bind(): IRootDevice = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            val callback = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    if (connection !== this) {
                        // 等待方已经超时或取消，不会再有人关闭这个迟到的连接，留着会让 Root 进程常驻。
                        runCatching { RootService.unbind(this) }
                        return
                    }
                    val service = IRootDevice.Stub.asInterface(binder)
                    remote = service
                    if (continuation.isActive) continuation.resume(service)
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    if (connection === this) remote = null
                }

                override fun onNullBinding(name: ComponentName) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException(localizedText("Root 服务未返回 Binder", "The Root service returned no Binder.")))
                    }
                }
            }
            connection = callback
            continuation.invokeOnCancellation {
                // libsu 只允许在主线程解绑，而取消回调可能运行在任意线程。
                mainHandler.post {
                    if (connection === callback) {
                        connection = null
                        remote = null
                        runCatching { RootService.unbind(callback) }
                    }
                }
            }
            try {
                RootService.bind(Intent(context, RootDeviceService::class.java), callback)
            } catch (error: Exception) {
                connection = null
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }
    }

    fun service(): IRootDevice = checkNotNull(remote) { localizedText("Root 连接已断开", "Root connection disconnected.") }

    fun enableNodeService() = service().enableNodeService()
    fun createDisplay(surface: Surface): Int = service().createDisplay(surface)
    fun releaseDisplay(displayId: Int) = service().releaseDisplay(displayId)
    fun gesture(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) =
        service().gesture(displayId, x1, y1, x2, y2, durationMs)
    fun pressKey(displayId: Int, keyCode: Int) = service().pressKey(displayId, keyCode)
    fun launch(displayId: Int, target: AppTarget): String = service().launchApp(displayId, target.packageName)
    fun captureMain(): ParcelFileDescriptor = service().captureMain()
    fun clearPackageCache(packageName: String): Long = service().clearPackageCache(packageName)

    suspend fun close() {
        val callback = connection ?: return
        remote = null
        connection = null
        // 解绑会释放虚拟屏并结束 Root 进程，任务被停止时也必须执行完。
        withContext(NonCancellable + Dispatchers.Main.immediate) { RootService.unbind(callback) }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 60_000L
    }
}
