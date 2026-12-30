package dev.asl.ng

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.util.Log
import dev.asl.components.docker.DockerInstaller
import dev.asl.components.docker.SpaceEngine
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceServices
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

// 每份后台工作只持有自己的绑定。相同 action 由 Android 合并，最后一个客户端
// 解绑或进程消失后才移除这一类，避免多窗口/多空间退出时互相撤销通知。
internal class BackgroundTask(private val kind: String) : ServiceConnection {
    private var bound = false

    fun set(context: Context, active: Boolean) {
        if (bound == active) return
        val app = context.applicationContext
        bound = try {
            if (active) {
                val request = Intent(app, BackgroundSessionService::class.java).setAction(kind)
                app.bindService(request, this, Context.BIND_AUTO_CREATE)
            } else {
                app.unbindService(this)
                false
            }
        } catch (error: RuntimeException) {
            Log.w("ASLBackground", "无法更新后台状态", error)
            false
        }
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
    override fun onServiceDisconnected(name: ComponentName) = Unit

    companion object {
        private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        private val services = BackgroundTask("系统服务")
        private val docker = BackgroundTask("Docker")
        private var observed: Set<LinuxSpace.Id>? = null
        private var watcher: Job? = null

        // 服务和 Docker 可在主页面销毁后继续工作。只观察已有状态流，不轮询进程或唤醒客体。
        fun observeSpaces(app: Context, ids: Set<LinuxSpace.Id>) {
            if (observed == ids) return
            if (observed == null) {
                BackgroundSessionService.clearStale(app)
                scope.launch {
                    combine(SpaceEngine.spaces, DockerInstaller.progress) { engines, jobs ->
                        engines.isNotEmpty() || jobs.values.any { !it.failed }
                    }.distinctUntilChanged().collect { docker.set(app, it) }
                }
            }
            observed = ids
            watcher?.cancel()
            if (ids.isEmpty()) {
                services.set(app, false)
                return
            }
            watcher = scope.launch {
                combine(ids.map { SpaceServices.forSpace(it).active }) { states ->
                    states.any { it.isNotEmpty() }
                }.distinctUntilChanged().collect { services.set(app, it) }
            }
        }
    }
}

/** 只显示宿主的运行状态，不启动客体通知总线，不改变 Android 的后台进程策略。 */
class BackgroundSessionService : Service() {
    companion object {
        internal const val CHANNEL = "space-background"
        private const val ID = 2101
        private var current: BackgroundSessionService? = null

        internal fun allowed(context: Context) = LinuxNotifications.allowed(context) &&
            context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

        internal fun ensureChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "后台运行", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                    setSound(null, null)
                })
        }

        internal fun refresh() { current?.publish() }

        internal fun clearStale(context: Context) {
            if (current == null) context.getSystemService(NotificationManager::class.java)?.cancel(ID)
        }
    }

    private val kinds = linkedSetOf<String>()
    private val token = Binder()

    override fun onCreate() {
        super.onCreate()
        current = this
        ensureChannel(this)
    }

    override fun onBind(intent: Intent): IBinder {
        kinds.add(requireNotNull(intent.action))
        publish()
        return token
    }

    override fun onRebind(intent: Intent) {
        kinds.add(requireNotNull(intent.action))
        publish()
    }

    override fun onUnbind(intent: Intent): Boolean {
        kinds.remove(intent.action)
        publish()
        return true
    }

    override fun onDestroy() {
        current = null
        clearStale(this)
        super.onDestroy()
    }

    private fun publish() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (kinds.isEmpty() || !allowed(this)) {
            manager.cancel(ID)
            return
        }
        // 复用主任务，不清除正在进行的安装或终端。锁屏上不暴露文件名、账号和命令。
        val target = Intent.makeMainActivity(ComponentName(this, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(this, ID, target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_background_terminal)
            .setContentTitle("正在后台运行")
            .setContentText(kinds.joinToString("、") + " · 点按返回应用")
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        try {
            manager.notify(ID, notification)
        } catch (denied: SecurityException) {
            Log.i("ASLBackground", "通知授权已撤销", denied)
        }
    }
}
