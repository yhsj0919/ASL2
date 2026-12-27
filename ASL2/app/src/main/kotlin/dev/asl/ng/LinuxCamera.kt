package dev.asl.ng

import android.Manifest
import android.app.Activity
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.util.Log
import dev.asl.ng.runtime.GuestCamera
import dev.asl.ng.runtime.GuestExecution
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
            pipewire + ("ASL_SHARED_CAMERA" to "1") else emptyMap()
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
        val space = when (val distro = intent.data?.authority) {
            "ubuntu" -> LinuxSpace(context, number)
            "debian", "fedora" -> LinuxSpace.distribution(context, distro)
            else -> return
        }
        if (active) visible[space.id()] = space else visible.remove(space.id())
        refresh(context.applicationContext, space.id())
    }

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
        sessions[id]?.let { it.camera.switchTo(front); return }
        try {
            val session = Publisher(context, space, GuestCamera(context, front))
            sessions[id] = session
            session.start(stopping[id])
        } catch (failure: Exception) {
            Log.w("NGCamera", "Camera unavailable", failure)
        }
    }

    private class Publisher(val context: Context, val space: LinuxSpace, val camera: GuestCamera) : Closeable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        @Volatile private var command: GuestExecution.Command? = null
        private var closed = false

        fun start(previous: Job?) {
            scope.launch {
                try {
                    // A rapid background/foreground round trip may still be
                    // releasing this user's PipeWire socket.
                    previous?.join()
                    launchPublisher().use { process ->
                        command = process
                        if (!isActive) return@use
                        coroutineScope {
                            val writer = launch {
                                try {
                                    val output = process.input()
                                    while (isActive && process.isAlive) {
                                        output.write(camera.frame())
                                        output.flush()
                                        delay(100)
                                    }
                                } finally { process.stop() }
                            }
                            process.output().bufferedReader().useLines { lines ->
                                for (line in lines) {
                                    when (line) {
                                        "ASL_CAMERA_DEMAND=1" -> camera.request(true)
                                        "ASL_CAMERA_DEMAND=0" -> camera.request(false)
                                        else -> Log.d("NGCamera", line)
                                    }
                                }
                            }
                            writer.cancel()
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

        private fun launchPublisher(): GuestExecution.Command {
            val user = SpaceAccounts(space).selected()
            val identity = LinuxSpace.Identity(user?.uid() ?: 0L, user?.gid() ?: 0L, user?.groups().orEmpty())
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
                sed -e 's|<auth>EXTERNAL</auth>|<auth>DBUS_COOKIE_SHA1</auth>|' \
                    -e 's|<includedir>session.d</includedir>|<includedir>/usr/share/dbus-1/session.d</includedir>|' \
                    -e 's|unix:tmpdir=/tmp|unix:tmpdir=$RUNTIME|' \
                    /usr/share/dbus-1/session.conf > "$RUNTIME/dbus.conf"
                exec dbus-run-session --config-file="$RUNTIME/dbus.conf" -- /usr/bin/bash -c "$3" asl-camera "$4"
            """.trimIndent(), "asl-camera", user?.home() ?: "/root", user?.name() ?: "root",
                script("session.sh"), script("demand.py"))
            return space.startCommandAs(identity, args, pipewire)
        }

        override fun close() {
            if (closed) return
            closed = true
            camera.close()
            scope.cancel()
            val child = command ?: return
            val id = space.id()
            // Closing the process streams can wait for a blocked JPEG write.
            // Never do that on the main looper.
            stopping[id] = cleanup.launch {
                try {
                    child.stop()
                    child.await()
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
