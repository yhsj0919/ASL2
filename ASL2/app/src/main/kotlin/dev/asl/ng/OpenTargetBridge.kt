package dev.asl.ng

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import org.json.JSONObject

/** One per fusion session. No dependency on the optional notification bus. */
internal class OpenTargetBridge(
    private val context: Context,
    private val space: LinuxSpace,
    private val session: File,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    private var server: LocalServerSocket? = null

    fun start(): Map<String, String> {
        if (space.id().distribution() != "ubuntu") return emptyMap()
        return try {
            val uid = SpaceAccounts(space).selected()?.uid() ?: return emptyMap()
            val socket = "asl-open-" + UUID.randomUUID()
            context.assets.open("open-target.py").use { source ->
                File(session, "open-target.py").outputStream().use { source.copyTo(it) }
            }
            val listener = LocalServerSocket(socket)
            server = listener
            Thread({ receive(listener, uid) }, "fusion-open-target").start()
            // xdg-utils 不认识 ASL，每次查询会探测 D-Bus 和 X11。明确使用通用
            // 后端，保留 ASL 的 MIME 优先级和原版工具的写入、回读、失败回滚。
            mapOf("ASL_OPEN_SOCKET" to socket, "XDG_CURRENT_DESKTOP" to "ASL", "DE" to "generic")
        } catch (error: IOException) {
            Log.w("NGOpen", "跨窗口转发不可用", error)
            close()
            emptyMap()
        }
    }

    private fun receive(listener: LocalServerSocket, uid: Long) {
        while (!closed) {
            val client = try { listener.accept() } catch (_: IOException) { return }
            try {
                client.use {
                    if (it.peerCredentials.uid == Process.myUid()) dispatch(it, uid)
                }
            } catch (error: Exception) {
                if (!closed) Log.w("NGOpen", "无法转发 Linux 链接", error)
            }
        }
    }

    private fun dispatch(client: LocalSocket, uid: Long) {
        client.soTimeout = 2000
        val input = DataInputStream(client.inputStream)
        val size = input.readInt()
        if (size !in 1..65536) return
        val bytes = ByteArray(size)
        input.readFully(bytes)
        val request = JSONObject(bytes.toString(Charsets.UTF_8))
        val uri = Uri.parse(request.getString("target")).normalizeScheme()
        val scheme = uri.scheme ?: return
        if (!scheme.matches(Regex("[a-z][a-z0-9+.-]*"))) return
        if (SpaceAccounts(space).selected()?.uid() != uid) return
        val type = if (scheme == "file") "inode/directory" else "x-scheme-handler/$scheme"
        val id = request.getString("id")
        val app = Fusion(space).apps().firstOrNull { it.id() == id && type in it.mimeTypes() } ?: return
        val value = if (scheme == "file") {
            if (!uri.authority.isNullOrEmpty() && uri.authority != "localhost") return
            val path = uri.path?.takeIf { it.startsWith('/') && '\u0000' !in it } ?: return
            if (app.uriTarget()) uri.toString() else path
        } else uri.toString()
        main.post {
            if (!closed) {
                try {
                    context.openFusionTarget(space, uid, app, value)
                    Log.i("NGOpen", "$scheme → ${app.id()}")
                } catch (error: Exception) {
                    Toast.makeText(context, error.message ?: "无法打开 Linux 应用", Toast.LENGTH_LONG).show()
                }
            }
        }
        client.outputStream.write(1)
    }

    override fun close() {
        closed = true
        server?.let {
            runCatching { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { it.close() }
        }
        server = null
    }
}
