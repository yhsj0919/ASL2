package dev.asl.ng

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.atomic.AtomicInteger

/** 真机验收仅统计原始采集和 Linux 收到的缓冲。fakesink 不显示、不保存图像。 */
class CameraMatrixActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val context get() = applicationContext
    private val tag = "NGCamTest"

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val test = intent.getStringExtra("test")
        if (!isAcceptancePackage || state != null || test !in setOf("pair","debian","fedora","alpine")) return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(TextView(this).apply {
            text = "ASL2 独立验收 · $test\n摄像头测试仅统计出帧，不拍照或录像"
            gravity = android.view.Gravity.CENTER
        })
        scope.launch {
            try {
                check(LinuxCamera.granted(context))
                if (test == "pair") pair() else scratch(test!!)
                Log.i(tag, "PASS $test")
            } catch (e: Exception) {
                Log.e(tag, "FAIL $test", e)
            } finally {
                runOnUiThread { finish() }
            }
        }
    }

    override fun onStop() {
        scope.cancel()
        super.onStop()
    }

    private suspend fun scratch(distro: String) {
        val slot = kotlin.random.Random.nextInt(10000000, 99999999)
        val path = filesDir.toPath().resolve("ng-$distro-$slot")
        val space = LinuxSpace.distribution(this, distro, slot)
        check(Files.notExists(path, NOFOLLOW_LINKS) && space.guestPath("/").toPath() == path.toFile().canonicalFile.toPath())
        Log.i(tag, "temporary $distro $slot")
        space.prepare()
        try {
            CameraGuestTools.setup(space)
            SpaceAccounts(space).createAndSelect("ngcamqa")
            withSpace(space) {
                repeat(2) {
                    val start = frames()
                    consume {
                        waitFor("first frames", 35000) { frames() >= start + 75 && received.get() >= 65 }
                        Log.i(tag,"$distro cycle=$it captured=${frames()-start} received=${received.get()}")
                    }
                    delay(1200)
                    val before = frames()
                    delay(800)
                    check(frames() == before)
                }
            }
        } finally {
            if (space.isReady && space.guestPath("/").canonicalFile == path.toFile().canonicalFile &&
                withContext(NonCancellable + Dispatchers.Main) { LinuxCamera.isIdle(space.id()) }) space.delete()
        }
    }

    private suspend fun pair() = withSpace(LinuxSpace(context, 51)) {
        val a = this
        withSpace(LinuxSpace(context, 52)) {
            val b = this
            a.start()
            waitFor("first space", 30000) { a.frames() >= 60 && a.received.get() >= 50 }
            b.start()
            waitFor("wait for camera", 30000) { b.waiting() }
            val n = a.frames()
            delay(2200)
            check(a.frames() > n + 25 && b.frames() == 0 && b.waiting())
            Log.i(tag, "exclusive A=${a.frames()} B=${b.frames()} queued=true")
            val t = SystemClock.elapsedRealtime()
            a.stop()
            waitFor("handover", 10000) { b.frames() > 0 }
            Log.i(tag, "A->B first frame ms=${SystemClock.elapsedRealtime()-t}")
            waitFor("space B stream", 8000) { b.frames() > 60 && b.received.get() > 50 }
            val prev = a.frames()
            a.start()
            waitFor("wait in A", 10000) { a.waiting() }
            delay(1100)
            check(a.frames() == prev)
            val u = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { LinuxCamera.configure(context, b.space, false, false) }
            waitFor("revoke B", 9000) { a.frames() > prev }
            Log.i(tag, "B revoke->A first frame ms=${SystemClock.elapsedRealtime()-u}")
            waitFor("A resume", 7500) { a.frames() >= prev+60 && a.received.get() >= 50 }
            Log.i(tag,"A resumed frames=${a.frames()-prev} received=${a.received.get()}")
        }
    }

    private suspend fun waitFor(what: String, ms: Long, check: suspend () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + ms
        while (!check()) {
            if (SystemClock.elapsedRealtime() > end) error("timeout $what")
            delay(50)
        }
    }

    private suspend fun withSpace(space: LinuxSpace, run: suspend Client.() -> Unit) {
        check(space.isReady && withContext(Dispatchers.Main) { LinuxCamera.isIdle(space.id()) })
        val prefs = context.devicePrefs(space)
        val old = prefs.all.filterKeys { it in setOf("camera", "camera.front", "camera.height") }
        val client = Client(space)
        try {
            withContext(Dispatchers.Main) {
                LinuxCamera.setQuality(context,space,720)
                LinuxCamera.configure(context,space,true,false)
                LinuxCamera.visibility(context,space,true)
            }
            client.run()
        } finally {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main) {
                    LinuxCamera.visibility(context,space,false)
                    val editor = prefs.edit().remove("camera").remove("camera.front").remove("camera.height")
                    old.forEach { (key, value) -> when (value) {
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                    } }
                    editor.apply()
                }
                client.stop()
                waitFor("stop ${space.id()}", 10000) { withContext(Dispatchers.Main) { LinuxCamera.isIdle(space.id()) } }
            }
        }
    }

    private inner class Client(val space: LinuxSpace) {
        private var process: GuestExecution.Command? = null
        val received = AtomicInteger()
        suspend fun frames() = withContext(Dispatchers.Main) { LinuxCamera.frameCount(space.id()) }
        suspend fun waiting() = withContext(Dispatchers.Main) { LinuxCamera.queued(space.id()) }
        fun start() {
            val user = checkNotNull(SpaceAccounts(space).selected())
            check(user.uid() != 0L && process == null)
            val identity = LinuxSpace.Identity(user.uid(), user.gid(), user.groups())
            val args = listOf("/usr/bin/bash", "-ec", """
                export HOME="$1" XDG_RUNTIME_DIR=/run/asl-camera LC_ALL=C
                cd "$1"
                for ((i=0; i<200; i++)); do
                    serial=$(pw-cli ls Node 2>/dev/null | awk -F '"' '/object.serial = / {s=$2} /node.name = "asl_camera_Back"/ {print s;exit}')
                    if [ -n "${'$'}serial" ]; then
                        exec gst-launch-1.0 -v pipewiresrc target-object="${'$'}serial" ! video/x-raw,format=I420 ! fakesink silent=false sync=false async=false enable-last-sample=false
                    fi
                    sleep .1
                done
                exit 71
            """.trimIndent(), "ng-camera-test",user.home())
            received.set(0)
            val command = space.startCommandAs(identity,args,LinuxCamera.environment(context,space))
            process = command
            Log.i(tag,"start ${space.id()} uid=${user.uid()}")
            scope.launch {
                try {
                    command.output().bufferedReader().forEachLine {
                        if ("last-message = chain" in it) received.incrementAndGet()
                        else if ("ERROR" in it || "not found" in it || "GstFakeSink" in it && "caps =" in it)
                            Log.i(tag,it.take(250))
                    }
                } catch (_: java.io.IOException) { /* 终止接收方时管道同时关闭 */ }
            }
        }
        fun stop() {
            val p = process ?: return
            process = null
            p.stop()
            p.await()
        }
        suspend fun consume(block: suspend () -> Unit) {
            start()
            try { block() } finally { stop() }
        }
    }
}
