package dev.asl.ng

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.asl.audio.MicrophoneRelay
import dev.asl.audio.PulseEndpoint
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.NgFailure
import dev.asl.ng.runtime.SpaceDevices
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.util.Comparator

/** ASL policy for one visible audio session. Device leases are owned by NG. */
internal class MicrophoneSession(context: Context, private val space: LinuxSpace,
                                 private val directory: File) : AutoCloseable {
    private data class Capture(val lease: SpaceDevices.Microphone, val relay: MicrophoneRelay)
    private val context = context.applicationContext
    private val devices = SpaceDevices.get(context)
    private val endpoint = PulseEndpoint()
    private var visible = false
    private var authorized = false
    private var demanded = false
    private var closed = false
    private var preferredInput = 0
    private var captureSerial = 0L
    private var stoppedFrames = 0L
    private var capture: Capture? = null

    fun start(): String = endpoint.start(context, directory, ::demand)

    fun captureDescriptors(): Int {
        val descriptors = File("/proc/self/fd").listFiles() ?: throw IOException("无法读取音频服务 FD")
        val suffix = "/${directory.name}/${PulseEndpoint.microphonePipe(directory).name}"
        return descriptors.count {
            try {
                Os.readlink(it.path).endsWith(suffix)
            } catch (missing: ErrnoException) {
                if (missing.errno != OsConstants.ENOENT) throw IOException(missing)
                false
            }
        }
    }

    @Synchronized
    fun visible(value: Boolean) {
        visible = value
        if (!value) revoke()
    }

    @Synchronized
    fun authorize() {
        if (closed || !visible)
            throw NgFailure(NgFailure.Operation.DEVICE, NgFailure.Code.ACCESS_DENIED, "请在音频窗口前台授权")
        devices.authorizeMicrophone(space)
        authorized = true
        refresh()
    }

    @Synchronized
    fun revoke() {
        if (!authorized) return
        authorized = false
        devices.revokeMicrophone(space.id())
        capture?.let { stoppedFrames = it.relay.deliveredFrames() }
        capture = null
    }

    @Synchronized
    fun selectInput(id: Int) {
        if (id != 0 && MicrophoneRelay.inputs(context).none { it.id() == id })
            throw IOException("所选输入设备已断开")
        if (preferredInput == id) return
        preferredInput = id
        stopCapture()
        refresh()
    }

    @Synchronized
    fun status(): SpaceAudio.Status {
        val relay = capture?.relay
        return SpaceAudio.Status(authorized, preferredInput, relay?.routedInput() ?: 0,
            captureSerial, relay?.deliveredFrames() ?: 0, stoppedFrames, endpoint.playbackStarts())
    }

    private fun stopCapture() {
        val current = capture ?: return
        current.lease.close()
        stoppedFrames = current.relay.deliveredFrames()
        capture = null
    }

    @Synchronized
    private fun demand(active: Boolean) {
        demanded = active
        refresh()
    }

    private fun refresh() {
        if (closed || !visible || !authorized || !demanded) {
            stopCapture()
            return
        }
        if (capture != null) return
        try {
            lateinit var relay: MicrophoneRelay
            val lease = devices.openMicrophone(space) {
                MicrophoneRelay.open(context, PulseEndpoint.microphonePipe(directory), preferredInput).also { relay = it }
            }
            capture = Capture(lease, relay)
            captureSerial++
        } catch (error: IOException) {
            Log.e("NGMic", "Cannot open microphone for ${space.id()}", error)
        }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            revoke()
        }
        endpoint.close()
        try {
            Files.walk(directory.toPath()).use { files ->
                files.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        } catch (error: Exception) {
            if (error !is IOException && error !is UncheckedIOException) throw error
            Log.w("NGMic", "Could not remove the private audio endpoint", error)
        }
    }
}
