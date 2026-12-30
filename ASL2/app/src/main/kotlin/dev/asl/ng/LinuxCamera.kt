package dev.asl.ng

import android.Manifest
import android.app.Activity
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.util.Log
import dev.asl.ng.runtime.GuestCamera
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.GuestSessionBus
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import kotlinx.coroutines.*
import java.io.Closeable
import java.io.IOException

internal object LinuxCamera {
    private const val RUNTIME = "/run/asl-camera"
    private const val CAMERA = "camera"
    private const val FRONT = "camera.front"
    private val clients = mutableMapOf<Activity, ServiceConnection>()
    private val visible = mutableMapOf<LinuxSpace.Id, LinuxSpace>()
    private val sessions = mutableMapOf<LinuxSpace.Id, Publisher>()
    private val stopping = mutableMapOf<LinuxSpace.Id, Job>()
    private val cleanup = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val pipewire = mapOf("PIPEWIRE_RUNTIME_DIR" to RUNTIME, "PIPEWIRE_REMOTE" to "$RUNTIME/pipewire-0")

    fun granted(context: Context) =
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    fun enabled(context: Context, space: LinuxSpace) =
        granted(context) && context.devicePrefs(space).getBoolean(CAMERA, false)
    fun front(context: Context, space: LinuxSpace) = context.devicePrefs(space).getBoolean(FRONT, true)

    fun quality(context: Context, space: LinuxSpace) = context.devicePrefs(space).getInt("camera.height", 1080)
    fun setQuality(context: Context, space: LinuxSpace, height: Int) {
        context.devicePrefs(space).edit().putInt("camera.height", height).apply()
        refresh(context.applicationContext, space.id())
    }

    fun configure(context: Context, space: LinuxSpace, value: Boolean, front: Boolean) {
        context.devicePrefs(space).edit().putBoolean(CAMERA, value).putBoolean(FRONT, front).apply()
        refresh(context.applicationContext, space.id())
    }

    // This only tells the client which PipeWire socket to use. The main process
    // checks its own grant on each bind and owns all Camera2 access.
    @Suppress("DEPRECATION")
    fun environment(context: Context, space: LinuxSpace): Map<String, String> {
        val id = space.id()
        val prefs = context.getSharedPreferences("devices-${id.distribution()}-${id.number()}", Context.MODE_MULTI_PROCESS)
        return if (granted(context) && prefs.getBoolean(CAMERA, false))
            pipewire + space.mediaPluginEnvironment() + ("ASL_SHARED_CAMERA" to "1") else emptyMap()
    }

    fun enter(activity: Activity, number: Int, distro: String) {
        if (number < 1 || activity in clients) return
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        // Intent extras are ignored when Android counts service bindings.
        val request = Intent(activity, CameraSessionService::class.java)
            .setData(Uri.Builder().scheme("asl-camera").authority(distro).appendPath(number.toString()).build())
        if (activity.bindService(request, connection, Context.BIND_AUTO_CREATE)) clients[activity] = connection
    }

    fun leave(activity: Activity) {
        clients.remove(activity)?.let(activity::unbindService)
    }

    fun visibility(context: Context, intent: Intent, active: Boolean) {
        val number = intent.data?.lastPathSegment?.toIntOrNull()?.takeIf { it > 0 } ?: return
        val distro = intent.data?.authority ?: return
        if (distro !in setOf("ubuntu", "debian", "fedora", "alpine")) return
        val space = LinuxSpace.distribution(context, distro, number)
        visibility(context, space, active)
    }

    // 保留完整的空间标识。不能按发行版名称把临时或并行的实例重定向到空间 1。
    internal fun visibility(context: Context, space: LinuxSpace, active: Boolean) {
        if (active) visible[space.id()] = space else visible.remove(space.id())
        refresh(context.applicationContext, space.id())
    }

    // 独立验收只读计数。保活黑帧也能通过 GStreamer，不能据此断言已经取得硬件。
    internal fun frameCount(id: LinuxSpace.Id) = sessions[id]?.frames ?: 0
    internal fun queued(id: LinuxSpace.Id) = sessions[id]?.queued == true
    internal fun isIdle(id: LinuxSpace.Id) = id !in sessions && id !in stopping

    fun shutdown() {
        visible.clear()
        sessions.values.toList().forEach { it.close() }
        sessions.clear()
    }

    private fun refresh(context: Context, id: LinuxSpace.Id) {
        val space = visible[id]
        if (space == null || !enabled(context, space)) {
            sessions.remove(id)?.close()
            return
        }
        val front = front(context, space)
        try {
            sessions[id]?.let { it.select(front, quality(context, space)); return }
            val session = Publisher(context, space, Lenses(context, front, quality(context, space)))
            sessions[id] = session
            session.start(stopping[id])
        } catch (failure: Exception) {
            Log.w("NGCamera", "Camera unavailable", failure)
        }
    }

    private class Feed(val camera: GuestCamera) {
        @Volatile var serial: Long? = null
    }

    // 只有一个 Video/Source 时相机应用会隐藏换镜按钮。前后摄分别枚举，但
    // 并不因此打开两个硬件设备。单次读取完整链接图，避免两个轮询器争用相机。
    private class Lenses(context: Context, val preferredFront: Boolean, val height: Int,
                         first: Boolean = preferredFront) {
        val feeds = listOf(first, !first).mapNotNull { front ->
            try {
                if (GuestCamera.profiles(context, front).isEmpty()) null
                else Feed(GuestCamera(context, front, height))
            } catch (e: Exception) {
                Log.w("NGCamera", "无法枚举镜头 front=$front", e)
                null
            }
        }
        val subscribed = CompletableDeferred<Unit>()
        @Volatile var selected = feeds.first()
            private set

        fun demand(active: Set<Long>) {
            val next = selected.takeIf { it.serial in active }
                ?: feeds.firstOrNull { it.serial in active }
            if (next != null) {
                selected = next
                subscribed.complete(Unit)
            }
            feeds.forEach { if (it !== next) it.camera.request(false) }
            next?.camera?.request(true)
        }

        fun requiresResize() = feeds.any { it.camera.requiresResize() }
        fun close() {
            feeds.forEach { it.camera.close() }
            subscribed.complete(Unit)
        }
    }

    private class Publisher(val context: Context, val space: LinuxSpace, private var camera: Lenses) : Closeable {
        val frames get() = camera.feeds.sumOf { it.camera.converted }
        val queued get() = camera.feeds.any { it.camera.waiting }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val sources = kotlinx.coroutines.channels.Channel<Lenses>(kotlinx.coroutines.channels.Channel.CONFLATED)
        @Volatile private var bus: GuestExecution.Command? = null
        private val streams = java.util.concurrent.ConcurrentHashMap.newKeySet<GuestExecution.Command>()
        private var closed = false
        private val displays = context.getSystemService(DisplayManager::class.java)
        private val main = Handler(Looper.getMainLooper())
        private val resize = Runnable {
            if (!closed && camera.requiresResize()) refresh(context, space.id())
        }
        private val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
            override fun onDisplayChanged(id: Int) {
                if (id != Display.DEFAULT_DISPLAY || closed) return
                main.removeCallbacks(resize)
                if (camera.requiresResize()) main.postDelayed(resize, 180)
            }
        }

        // 预览软件往往只在设备枚举时读取 api.libcamera.location。原地替换像素会让
        // 后摄沿用前摄的自拍镜像。只更换视频源，保留当前空间的总线和应用连接。
        fun select(front: Boolean, height: Int) {
            val changeDefault = front != camera.preferredFront
            if (!changeDefault && height == camera.height && !camera.requiresResize()) return
            val first = if (changeDefault) front else camera.selected.camera.front
            val next = Lenses(context, front, height, first)
            camera.close()
            camera = next
            sources.trySend(next)
        }

        fun start(previous: Job?) {
            displays?.registerDisplayListener(listener, main)
            sources.trySend(camera)
            scope.launch {
                try {
                    // 将读写子任务的异常收回发布器，避免管道断开时异常越过
                    // 外层 try，作为未处理的 launch 异常终止宿主进程。
                    coroutineScope {
                        previous?.join()
                        launchPublisher(null).use { process ->
                            bus = process
                            if (!isActive) return@use
                            val ready = CompletableDeferred<Unit>()
                            val monitor = launch {
                                process.output().bufferedReader().useLines { lines ->
                                    for (line in lines) {
                                        when {
                                            line == "ASL_CAMERA_BUS_READY" -> ready.complete(Unit)
                                            line.startsWith("ASL_CAMERA_DEMAND=") -> {
                                                val active = line.substringAfter('=').split(',').mapNotNull { it.toLongOrNull() }.toSet()
                                                main.post { if (!closed) camera.demand(active) }
                                            }
                                            else -> Log.d("NGCamera", line)
                                        }
                                    }
                                }
                                if (isActive) throw IOException("PipeWire 已退出")
                            }
                            try {
                                withTimeout(12000) { ready.await() }
                                val live = mutableMapOf<Feed, GuestExecution.Command>()
                                var previousSet: Lenses? = null
                                for (group in sources) {
                                    if (group.feeds.first().camera.closed) continue
                                    // 旋转时先撤下备用节点，再发布当前镜头的新尺寸，最后下线
                                    // 旧尺寸。自动接到首个可用相机的客户端因而不会跳到另一面。
                                    val previousFeed = previousSet?.selected
                                    val last = live.remove(previousFeed)
                                    live.values.forEach { it.stop() }
                                    live.clear()
                                    for ((index, feed) in group.feeds.withIndex()) {
                                        if (index > 0 && feed.camera.closed) break
                                        val announced = CompletableDeferred<GuestExecution.Command>()
                                        launch { publish(feed, index == 0, announced) }
                                        live[feed] = withTimeout(20000) { announced.await() }
                                        if (index == 0 && last != null) {
                                            delay(300)
                                            last.stop()
                                        }
                                        // 部分程序按摄像头发现顺序选择默认源。等首选源完成连接
                                        // 后再公布备用镜头。尚无相机应用时也应在短时间内列全。
                                        if (index == 0 && group.feeds.size > 1) {
                                            withTimeoutOrNull(1200) { group.subscribed.await() }
                                        }
                                    }
                                    previousSet = group
                                }
                            } finally {
                                streams.forEach { it.stop() }
                                monitor.cancel()
                                process.stop()
                            }
                        }
                    }
                } catch (failure: Exception) {
                    if (isActive) Log.w("NGCamera", "Camera publisher failed", failure)
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        if (sessions[space.id()] === this@Publisher) sessions.remove(space.id())
                        close()
                    }
                }
            }
        }

        private suspend fun publish(feed: Feed, first: Boolean, announced: CompletableDeferred<GuestExecution.Command>) = coroutineScope {
            val source = feed.camera
            val process = launchPublisher(source, first)
            streams.add(process)
            try {
                ensureActive()
                val writer = launch {
                    try {
                        val output = process.input()
                        // 即使快速转屏抢在 Gst 初始化前完成，也要发送一帧黑场来发布格式，
                        // 否则下一次切换会永远等不到这个节点的 ready。
                        output.write(source.blankFrame())
                        while (isActive && process.isAlive) {
                            if (source.closed) { delay(100); continue }
                            val frame = source.frame() ?: continue
                            output.write(frame)
                            output.flush()
                        }
                    } catch (e: IOException) {
                        // 切换或撤权时关闭另一端会打断正在进行的阻塞写入。
                        if (isActive && !source.closed) throw e
                    } finally { process.stop() }
                }
                try {
                    process.output().bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (line.startsWith("PipeWire video source ready,")) {
                                feed.serial = line.substringAfter("serial=").trim().toLong()
                                announced.complete(process)
                            }
                            Log.d("NGCamera", line)
                        }
                    }
                } finally {
                    writer.cancel()
                }
                if (isActive && (!source.closed || !announced.isCompleted)) throw IOException("视频源提前退出")
            } catch (failure: IOException) {
                if (isActive && (!source.closed || !announced.isCompleted)) throw failure
            } finally {
                process.stop()
                process.await()
                streams.remove(process)
            }
        }

        private fun launchPublisher(source: GuestCamera?, first: Boolean = false): GuestExecution.Command {
            val user = SpaceAccounts(space).selected()
            val identity = LinuxSpace.Identity(user?.uid() ?: 0L, user?.gid() ?: 0L, user?.groups().orEmpty())
            if (source != null) {
                fun asset(name: String) = context.assets.open("camera/$name").bufferedReader().use { it.readText() }
                val args = listOf("/usr/bin/bash", "-ec", asset("source.sh"), "asl-camera",
                    user?.home() ?: "/root", user?.name() ?: "root")
                return space.startCommandAs(identity, args, pipewire + space.mediaPluginEnvironment() + mapOf(
                    "XDG_RUNTIME_DIR" to RUNTIME,
                    "NG_CAMERA_PRIORITY" to if (first) "2000" else "1000",
                    "NG_CAMERA_FACING" to if (source.front) "Front" else "Back",
                    "NG_CAMERA_WIDTH" to source.outputSize.width.toString(),
                    "NG_CAMERA_HEIGHT" to source.outputSize.height.toString(),
                    "NG_CAMERA_FPS" to source.fps.toString()))
            }
            val prepare = listOf("/usr/bin/bash", "-ec",
                "install -d -m 700 -o ${identity.uid()} -g ${identity.gid()} $RUNTIME")
            space.startCommand(prepare, emptyMap()).use {
                if (!it.await().succeeded()) throw IOException("无法创建摄像头运行目录")
            }
            fun script(name: String) = context.assets.open("camera/$name").bufferedReader().use { it.readText() }
            val args = listOf("/usr/bin/bash", "-ec", """
                umask 077
                export HOME="$1" USER="$2" LOGNAME="$2" XDG_RUNTIME_DIR="$RUNTIME"
                cd "$1"
                ${GuestSessionBus.WRITE_CONFIG}
                exec dbus-run-session --config-file="$RUNTIME/dbus.conf" -- bash -c "$3" asl-camera "$4"
            """.trimIndent(), "asl-camera", user?.home() ?: "/root", user?.name() ?: "root",
                script("session.sh"), script("demand.py"))
            return space.startCommandAs(identity, args, pipewire + space.mediaPluginEnvironment())
        }

        override fun close() {
            if (closed) return
            closed = true
            displays?.unregisterDisplayListener(listener)
            main.removeCallbacks(resize)
            camera.close()
            sources.close()
            scope.cancel()
            val id = space.id()
            // Closing the process streams can wait for a blocked frame write.
            // Never do that on the main looper.
            stopping[id] = cleanup.launch {
                try {
                    streams.forEach { it.stop() }
                    bus?.stop()
                    scope.coroutineContext.job.join()
                    bus?.await()
                } finally {
                    val current = coroutineContext.job
                    withContext(Dispatchers.Main.immediate) {
                        if (stopping[id] === current) stopping.remove(id)
                    }
                }
            }
        }
    }
}

class CameraSessionService : Service() {
    override fun onBind(intent: Intent): IBinder {
        LinuxCamera.visibility(this, intent, true)
        return Binder()
    }

    override fun onUnbind(intent: Intent): Boolean {
        LinuxCamera.visibility(this, intent, false)
        return true
    }

    override fun onRebind(intent: Intent) = LinuxCamera.visibility(this, intent, true)
    override fun onDestroy() {
        LinuxCamera.shutdown()
        super.onDestroy()
    }
}
