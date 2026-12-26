package dev.asl.ng

import android.content.Context
import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import org.json.JSONObject

internal object HostDiscoveryTrial {
    @JvmStatic
    @Throws(Exception::class)
    fun run(context: Context, space: LinuxSpace) {
        val peer = LinuxSpace(context, 35)
        space.prepare()
        peer.prepare()
        val former = space.capabilities().hostDiscoveryAuthorized()
        val peerFormer = peer.capabilities().hostDiscoveryAuthorized()
        try {
            space.setHostDiscoveryAuthorized(false)
            peer.setHostDiscoveryAuthorized(false)
            Client(space).use { guest ->
                Client(peer).use { other ->
                    checkDenied(guest.query())
                    checkDenied(other.query())
                    space.setHostDiscoveryAuthorized(true)
                    val report = guest.query()
                    checkDenied(other.query())
                    val host = report.getJSONObject("host")
                    val expected = space.hostInfo().orElseThrow()
                    if (!report.getBoolean("hostDevelopmentEnabled") ||
                        host.getString("manufacturer") != expected.manufacturer() ||
                        host.getString("model") != expected.model() ||
                        host.getString("android") != expected.androidVersion() ||
                        host.getInt("sdk") != expected.sdk() ||
                        host.getBoolean("usbHostSupported") != expected.usbHost()) {
                        throw IOException("Linux 宿主字段与 Android 不一致")
                    }
                    space.setHostDiscoveryAuthorized(false)
                    checkDenied(guest.query())
                    checkDenied(other.query())
                    Client(space).use { checkDenied(it.query()) }
                    Log.i("NGHostQA", "PASS ${space.id()} shellPid=${guest.pid} peerPid=${other.pid}" +
                        " denied/granted/revoked sameShell=true freshDenied=true peerDenied=true host=$host")
                }
            }
        } finally {
            try { space.setHostDiscoveryAuthorized(former) }
            finally { peer.setHostDiscoveryAuthorized(peerFormer) }
        }
    }

    private fun checkDenied(report: JSONObject) {
        if (report.getBoolean("hostDevelopmentEnabled") || report.has("host"))
            throw IOException("未授权空间能看到宿主字段")
    }

    private class Client(space: LinuxSpace) : AutoCloseable {
        private val process = space.startCommand(listOf("/bin/bash", "-c",
            """while IFS= read -r request; do printf '%s ' "${'$'}${'$'}"; asl-devices; done"""), emptyMap())
        private val output = process.output().bufferedReader()
        var pid: String? = null
            private set

        fun query(): JSONObject {
            process.input().write('\n'.code)
            process.input().flush()
            val line = output.readLine() ?: throw IOException("客体未返回 asl-devices 输出")
            val split = line.indexOf(' ')
            if (split < 1) throw IOException("客体未返回 asl-devices 输出")
            val current = line.substring(0, split)
            if (!current.matches(Regex("[1-9][0-9]*")) || (pid != null && pid != current))
                throw IOException("客体终端 PID 变化或输出错误 · $line")
            pid = current
            return JSONObject(line.substring(split + 1))
        }

        override fun close() = process.close()
    }
}
