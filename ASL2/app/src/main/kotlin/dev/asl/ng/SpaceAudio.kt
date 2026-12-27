package dev.asl.ng

import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException

internal class SpaceAudio(context: Context, space: LinuxSpace, visible: Boolean) : AutoCloseable {
    @JvmRecord
    data class Status(val authorized: Boolean, val preferredInput: Int, val routedInput: Int, val serial: Long,
                      val frames: Long, val stoppedFrames: Long, val playbackStarts: Int) {
        fun bundle() = Bundle().apply {
            putBoolean("authorized", authorized)
            putInt("preferred", preferredInput)
            putInt("routed", routedInput)
            putLong("serial", serial)
            putLong("frames", frames)
            putLong("stopped", stoppedFrames)
            putInt("playback", playbackStarts)
        }
    }

    private val context = context.applicationContext
    var tcti: String? = null
        private set
    private val id = space.id()
    private val uri = Uri.parse("content://${context.packageName}.space-audio")
    private val token = Binder()
    @Volatile private var visible = visible
    @Volatile private var attached = false
    @Volatile private var closed = false

    @Throws(IOException::class)
    fun start(): String {
        if (closed) throw IOException("音频会话已关闭")
        try {
            val result = call("attach")
            tcti = result.getString("tcti")
            attached = true
            if (closed) throw IOException("音频会话已关闭")
            call("visible")
            return result.getString("server") ?: throw IOException("ASL 音频端点不可用")
        } catch (failure: IOException) {
            close()
            throw failure
        }
    }

    fun visible(value: Boolean) {
        visible = value
        if (!attached || closed) return
        try {
            call("visible")
        } catch (failure: IOException) {
            Log.w("NGMic", "Could not update audio visibility", failure)
        }
    }

    fun output(enabled: Boolean) { call("output", if (enabled) 1 else 0) }
    @Throws(IOException::class) fun authorize() { call("authorize") }
    @Throws(IOException::class) fun revoke() { call("revoke") }
    @Throws(IOException::class) fun selectInput(id: Int) { call("input", id) }
    @Throws(IOException::class) fun inputs(): Bundle = call("inputs")
    @Throws(IOException::class) fun captureDescriptors() = call("capture-fds").getInt("count")

    @Throws(IOException::class)
    fun status(): Status = call("status").let {
        Status(it.getBoolean("authorized"), it.getInt("preferred"), it.getInt("routed"),
            it.getLong("serial"), it.getLong("frames"), it.getLong("stopped"), it.getInt("playback"))
    }

    private fun call(method: String, input: Int = 0): Bundle {
        val request = Bundle().apply {
            putBinder("token", token)
            putString("distribution", id.distribution())
            putInt("number", id.number())
            putBoolean("visible", visible)
            putInt("input", input)
        }
        val result = try {
            context.contentResolver.call(uri, method, null, request)
        } catch (failure: RuntimeException) {
            throw IOException("无法连接 ASL 音频服务", failure)
        } ?: throw IOException("ASL 音频服务不可用")
        result.getString("error")?.let { throw IOException(it) }
        return result
    }

    override fun close() {
        closed = true
        try {
            call("detach")
        } catch (failure: IOException) {
            Log.w("NGMic", "Could not detach audio endpoint", failure)
        }
    }
}
