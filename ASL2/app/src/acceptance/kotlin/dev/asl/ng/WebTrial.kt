package dev.asl.ng

import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.components.docker.LocalDocker
import java.net.Socket
import java.net.ServerSocket
import java.net.InetAddress
import java.util.UUID

internal object WebTrial {
    private fun request(path: String, content: String? = null): String {
        Socket("127.0.0.1", 18763).use { socket ->
            socket.soTimeout = 9000
            val method = if (content == null) "GET" else "PUT"
            val query = "$method /$path HTTP/1.0\r\nHost: localhost\r\nConnection: close\r\n" +
                "Content-Length: ${content?.length ?: 0}\r\n\r\n" + content.orEmpty()
            socket.getOutputStream().write(query.toByteArray())
            val response = socket.getInputStream().readNBytes(4096).decodeToString()
            check(response.lineSequence().first().contains(" 200 ")) { "$path ${response.take(320)}" }
            return response.substringAfter("\r\n\r\n").trim()
        }
    }

    fun run(space: LinuxSpace, template: String) = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        val yaml = template.replace("QA_CALLBACK_PORT: \"0\"", "QA_CALLBACK_PORT: \"${server.localPort}\"")
        val project = "qa" + UUID.randomUUID().toString().replace("-", "")
        fun compose(action: String): String {
            val script = """
                set -eu
                export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root
                cd /
                timeout 60 docker -H unix:///run/docker.sock compose -p $project -f - $action <<'END'
            """.trimIndent() + "\n" + yaml.trimEnd() + "\nEND\n"
            val argv = listOf("/usr/bin/bash", "-c", script)
            space.startCommand(argv, mapOf("LC_ALL" to "C")).use {
                it.input().close()
                val output = it.output().bufferedReader().readText()
                Log.i("NGDockerQA", "$action ${output.takeLast(1800)}")
                check(it.await().succeeded())
                return output.trim()
            }
        }
        fun start(): Pair<String, String> {
            compose("up -d --pull never --no-build")
            val id = compose("ps -q web")
            check(id.matches(Regex("[0-9a-f]{12,64}")))
            repeat(120) {
                try { return id to request("health") }
                catch (ex: java.net.ConnectException) {
                    if (it % 20 == 19) {
                        Log.i("NGDockerQA", ex.message.orEmpty())
                        compose("ps -a")
                        compose("logs --tail 5")
                    }
                    Thread.sleep(200)
                }
            }
            error("web not ready")
        }
        try {
            val first = start()
            val outbound = runCatching { request("outbound") }
            outbound.onSuccess { Log.i("NGDockerQA", "WEB_OUTBOUND $it") }
            kotlinx.coroutines.runBlocking {
                val api = LocalDocker(space)
                val sample = api.usage(api.inspect())[first.first]
                Log.i("NGDockerQA", "WEB_USAGE $sample")
                check(sample != null && sample.threads > 0 && sample.rssKiB > 0 && sample.cpuMillis > 0)
            }
            val value = UUID.randomUUID().toString()
            check(request("record", value) == "saved")
            compose("down --timeout 3")
            val second = start()
            check(first.first != second.first && first.second != second.second)
            check(request("record") == value)
            Log.i("NGDockerQA", "WEB_RECREATE_OK")
            val nonce = UUID.randomUUID().toString()
            server.soTimeout = 5000
            val listener = java.util.concurrent.FutureTask {
                server.accept().use { it.getOutputStream().write(nonce.toByteArray()) }
            }
            Thread(listener, "ng-callback").start()
            check(request("callback") == nonce)
            listener.get()
            Log.i("NGDockerQA", "WEB_CALLBACK_OK")
            outbound.getOrThrow()
        } finally {
            try {
                Thread.sleep(1000)
                compose("ps -a")
                compose("logs --tail 30")
            } finally { compose("down --timeout 3 -v") }
        }
    }
}
