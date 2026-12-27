package dev.asl.ng

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import dev.asl.audio.MicrophoneRelay
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.nio.file.Files

/** Owns per-space audio endpoints and tracks visible clients across app processes. */
class SpaceAudioProvider : ContentProvider() {
    private data class Endpoint(val id: LinuxSpace.Id, val session: MicrophoneSession)
    private data class Client(val endpoint: Endpoint, val death: IBinder.DeathRecipient, val visible: Boolean)
    private val endpoints = mutableMapOf<LinuxSpace.Id, Endpoint>()
    private val clients = mutableMapOf<IBinder, Client>()

    companion object {
        private var owner: SpaceAudioProvider? = null
        fun refreshMicrophone(id: LinuxSpace.Id) {
            owner?.let { provider -> synchronized(provider) {
                provider.endpoints[id]?.session?.refreshPreference()
            } }
        }
    }

    override fun onCreate(): Boolean {
        owner = this
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != Process.myUid()) throw SecurityException("ASL audio caller")
        return try {
            val request = extras ?: throw IOException("缺少音频窗口")
            val token = request.getBinder("token") ?: throw IOException("缺少音频窗口")
            if (method != "attach") return control(method, token, request)
            val host = requireNotNull(context)
            val distro = request.getString("distribution", "ubuntu")
            val space = if (distro == "ubuntu") LinuxSpace(host, request.getInt("number"))
                else LinuxSpace.distribution(host, distro)
            val tcti = SoftwareTpm.environment(host, space)
            val endpoint = attach(token, space, request.getBoolean("visible"))
            try {
                Bundle().apply { putString("server", endpoint.session.start()); putString("tcti", tcti) }
            } catch (failure: IOException) {
                detach(token)
                throw failure
            }
        } catch (failure: Exception) {
            if (failure !is IOException && failure !is RemoteException && failure !is IllegalArgumentException) throw failure
            Bundle().apply { putString("error", failure.message ?: "ASL 音频操作失败") }
        }
    }

    @Synchronized
    private fun attach(token: IBinder, space: LinuxSpace, visible: Boolean): Endpoint {
        clients[token]?.let { return it.endpoint }
        if (!space.isReady) throw IOException("空间未就绪")
        val death = IBinder.DeathRecipient { detach(token) }
        token.linkToDeath(death, 0)
        try {
            val endpoint = endpoints.getOrPut(space.id()) {
                val host = requireNotNull(context)
                val directory = Files.createTempDirectory(host.cacheDir.toPath(), "ng-mic-").toFile()
                Endpoint(space.id(), MicrophoneSession(host, space, directory))
            }
            clients[token] = Client(endpoint, death, visible)
            updateVisibility(endpoint)
            return endpoint
        } catch (failure: IOException) {
            token.unlinkToDeath(death, 0)
            throw failure
        }
    }

    @Synchronized
    private fun control(method: String, token: IBinder, request: Bundle): Bundle {
        if (method == "detach") {
            detach(token)
            return Bundle.EMPTY
        }
        val client = clients[token] ?: throw IOException("音频窗口已断开")
        val endpoint = client.endpoint
        val session = endpoint.session
        when (method) {
            "visible" -> {
                clients[token] = client.copy(visible = request.getBoolean("visible"))
                updateVisibility(endpoint)
            }
            "authorize" -> {
                if (!client.visible) throw IOException("请在可见的 Linux 窗口授权")
                session.authorize()
            }
            "revoke" -> session.revoke()
            "output" -> session.output(request.getInt("input") != 0)
            "input" -> {
                if (!client.visible) throw IOException("请在可见的 Linux 窗口切换输入")
                session.selectInput(request.getInt("input"))
            }
            "status" -> return session.status().bundle()
            "capture-fds" -> {
                if (context?.packageName != "dev.asl.ng.acceptance") throw IOException("音频 FD 检查仅用于独立验收")
                return Bundle().apply { putInt("count", session.captureDescriptors()) }
            }
            "inputs" -> {
                val inputs = MicrophoneRelay.inputs(requireNotNull(context))
                return Bundle().apply {
                    putIntArray("ids", inputs.map { it.id() }.toIntArray())
                    putStringArray("names", inputs.map { it.name() }.toTypedArray())
                }
            }
            else -> throw IOException("未知音频操作")
        }
        return Bundle.EMPTY
    }

    private fun updateVisibility(endpoint: Endpoint) =
        endpoint.session.visible(clients.values.any { it.endpoint === endpoint && it.visible })

    @Synchronized
    private fun detach(token: IBinder) {
        val client = clients.remove(token) ?: return
        token.unlinkToDeath(client.death, 0)
        val endpoint = client.endpoint
        updateVisibility(endpoint)
        if (clients.values.none { it.endpoint === endpoint }) {
            endpoints.remove(endpoint.id)
            Thread(endpoint.session::close, "ng-space-audio-close").start()
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor = throw UnsupportedOperationException()
    override fun getType(uri: Uri): String = throw UnsupportedOperationException()
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
