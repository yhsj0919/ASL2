package dev.asl.ng

import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.components.docker.LocalDocker
import java.net.Socket
import java.net.ServerSocket
import java.net.InetAddress
import java.util.UUID

internal object WebTrial {
    private fun request(path: String, content: String? = null, port: Int = 18763): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 9000
            val method = if (content == null) "GET" else "PUT"
            val query = "$method /$path HTTP/1.0\r\nHost: localhost\r\nConnection: close\r\n" +
                "Content-Length: ${content?.length ?: 0}\r\n\r\n" + content.orEmpty()
            socket.getOutputStream().write(query.toByteArray())
            val response = socket.getInputStream().readNBytes(4096).decodeToString()
            if (response.isEmpty()) throw java.net.SocketException("upstream closed before HTTP response")
            check(response.lineSequence().first().contains(" 200 ")) { "$path ${response.take(320)}" }
            return response.substringAfter("\r\n\r\n").trim()
        }
    }

    fun run(space: LinuxSpace, template: String, name: String? = null, isolated: Boolean = false, terminal: Boolean = false, postgres: Boolean = false, nativePg: Boolean = false) = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        val yaml = template.replace("QA_CALLBACK_PORT: \"0\"", "QA_CALLBACK_PORT: \"${server.localPort}\"")
        val project = name ?: "qa" + UUID.randomUUID().toString().replace("-", "")
        val password = UUID.randomUUID().toString()
        fun compose(action: String): String {
            val script = if (terminal) """
                set -eu
                export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
                cd /tmp
                umask 077
                work=$(mktemp -d)
                trap 'rm -f "${'$'}work/compose.yaml"; rmdir "${'$'}work"' EXIT
                cat > "${'$'}work/compose.yaml" <<'END'
            """.trimIndent() + "\n" + yaml.trimEnd() + "\nEND\n" + """
                (cd "${'$'}work" && before=$(cksum compose.yaml) &&
                    timeout 60 docker compose -p $project $action && test "$(cksum compose.yaml)" = "${'$'}before")
            """.trimIndent() else """
                set -eu
                export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root
                cd /
                timeout 60 docker -H unix:///run/docker.sock compose -p $project -f - $action <<'END'
            """.trimIndent() + "\n" + yaml.trimEnd() + "\nEND\n"
            val argv = listOf("/usr/bin/bash", "-c", script)
            space.startCommand(argv, mapOf("LC_ALL" to "C", "NG_TEST_PASSWORD" to password)).use {
                it.input().close()
                val output = it.output().bufferedReader().readText()
                Log.i("NGDockerQA", "$action ${output.takeLast(1800)}")
                check(it.await().succeeded())
                return output.trim()
            }
        }
        fun checkNetwork(group: String, query: String) {
            val script = "cd / && HOME=/root timeout 15 /usr/local/bin/docker -H unix:///run/docker.sock run --rm --pull never --network ${project}_$group ubuntu:24.04 bash -ec '$query'"
            space.startCommand(listOf("/usr/bin/bash", "-c", script),mapOf("LC_ALL" to "C")).use {
                it.input().close()
                val out=it.output().bufferedReader().readText()
                Log.i("NGDockerQA", "NETWORK $group $query $out")
                check(it.await().succeeded())
            }
        }
        fun checkVolumes(expected: Boolean) {
            check(project.matches(Regex("asl-[0-9a-f]{16}")))
            val script = listOf("/usr/bin/bash", "-c",
                "cd / && HOME=/root timeout 6 /usr/local/bin/docker -H unix:///run/docker.sock volume ls -q --filter label=com.docker.compose.project=$project")
            space.startCommand(script,mapOf("LC_ALL" to "C")).use {
                it.input().close()
                val names = it.output().bufferedReader().readLines().filter { row -> row.isNotBlank() }.toSet()
                check(it.await().succeeded()) { "volume ls failed $names" }
                val expectedNames = if (expected && nativePg) setOf("sql","records","audit","temp","sock").map { "${project}_$it" }.toSet() else if (expected) setOf("${project}_sql","${project}_records","${project}_audit") else emptySet()
                check(names == expectedNames) { "unexpected volumes $names" }
                Log.i("NGDockerQA","BRIDGE_VOLUMES $project ${names.size}")
            }
        }
        fun start(): Pair<String, String> {
            compose("up -d --pull never --no-build")
            val id = compose("ps -q web")
            check(id.matches(Regex("[0-9a-f]{12,64}")))
            val readyDeadline = System.nanoTime() + 55_000_000_000L
            repeat(120) {
                try {
                    val health = request("health")
                    val log = if (postgres) compose("logs --tail 18 db") else ""
                    val ready = if (nativePg) log.substringAfterLast("listening on IPv4 address", "")
                        .contains("ready to accept connections") else log.contains("Ready for JDBC")
                    if (postgres && !ready) {
                        check(System.nanoTime() < readyDeadline && compose("ps -q db").isNotBlank()) { "PostgreSQL startup failed" }
                        Thread.sleep(1000)
                    } else return id to health
                }
                catch (ex: java.net.SocketException) {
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
            val outbound = if (postgres) Result.success(request("outbound")) else if (name == null) runCatching { request("outbound") } else null
            outbound?.onSuccess { Log.i("NGDockerQA", "WEB_OUTBOUND $it") }
            kotlinx.coroutines.runBlocking {
                val api = LocalDocker(space)
                val sample = api.usage(api.inspect())[first.first]
                Log.i("NGDockerQA", "WEB_USAGE $sample")
                check(sample != null && sample.threads > 0 && sample.rssKiB > 0 && sample.cpuMillis > 0)
            }
            val value = UUID.randomUUID().toString()
            if (name != null) {
                fun dbId() = compose("ps -q db").also { check(it.matches(Regex("[0-9a-f]{64}"))) }
                check(request("health", port = 18764) == first.second)
                Log.i("NGDockerQA","BRIDGE_PORTS_OK")
                checkVolumes(true)
                val before = dbId()
                if (isolated) {
                    check(request("isolation") == "name absent, IP denied")
                    Log.i("NGDockerQA","BRIDGE_SPLIT_OK")
                } else {
                    try { check(request("database", value) == value) }
                    finally { if (postgres) compose("logs --tail 22 web") }
                    if (postgres && !nativePg) check(compose("logs --tail 8 db").contains("New cluster"))
                    else compose("logs --tail 8 db")
                    if (nativePg) {
                        check(compose("logs --tail 30 web").contains("Three concurrent PostgreSQL backends"))
                        checkNetwork("frontend","getent hosts portal && getent hosts web && ! getent hosts api-internal && ! getent hosts pg-data && ! getent hosts db")
                        checkNetwork("backend","getent hosts api-internal && getent hosts pg-data && getent hosts db && ! getent hosts portal")
                        compose("kill -s SIGKILL db")
                        check(compose("ps -q db").isEmpty())
                        check(request("health") == first.second)
                        checkNetwork("backend","getent hosts api-internal && ! getent hosts pg-data && ! getent hosts db")
                        compose("up -d --no-deps --force-recreate --pull never --no-build db")
                        check(dbId() != before)
                        val deadline = System.nanoTime() + 55_000_000_000L
                        while (true) {
                            val data = runCatching { request("database") }
                            if (data.isSuccess) {
                                check(data.getOrThrow() == "$value|web-$value|audit-$value")
                                break
                            }
                            if (System.nanoTime() >= deadline) throw data.exceptionOrNull()!!
                            Thread.sleep(1000)
                        }
                        check(compose("logs --tail 40 db").contains("automatic recovery in progress"))
                        check(compose("ps -q web") == first.first && request("health") == first.second)
                        Log.i("NGDockerQA","DB_RECOVERED_SAME_WEB")
                    }
                    compose("down --timeout 3")
                    checkVolumes(true)
                    val after = start()
                    if (postgres && !nativePg) check(compose("logs --tail 8 db").contains("Existing cluster"))
                    check(first.first != after.first && first.second != after.second && dbId() != before)
                    check(request("database") == "$value|web-$value|audit-$value")
                    Log.i("NGDockerQA","BRIDGE_RECREATE_OK")
                }
                return@use
            }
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
            outbound?.getOrThrow()
        } finally {
            try {
                Thread.sleep(1000)
                compose("ps -a")
                compose("logs --tail 30")
            } finally {
                compose("down --timeout 3 -v")
                if (name != null) checkVolumes(false)
            }
        }
    }
}
