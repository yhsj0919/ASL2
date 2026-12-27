package dev.asl.ng

import android.app.Activity
import android.os.Bundle
import android.util.Log
import dev.asl.components.docker.LocalDocker
import dev.asl.components.docker.SpaceEngine
import dev.asl.ng.runtime.IsolationProbe
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.File

/** Only compiled for the acceptance APK. The host selects a bundled case once. */
class ContainerTrialActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val distribution = intent.getStringExtra("distro")
        val test = intent.getStringExtra("test")
        if (packageName != "dev.asl.ng.acceptance" || distribution == null || test == null ||
            distribution !in setOf("ubuntu", "debian", "fedora") ||
            test !in setOf("image", "ports", "packet", "v6", "resume6", "dual", "switch", "live", "lan", "noble", "cli", "pg", "native-pg", "bridge", "web", "client", "linux-languages", "rootless", "engine", "native-uid", "setup-uid", "reset-uid", "caps", "repeat",
                "cleanup", "cleanup-engine", "cleanup-uid", "ui-install", "ui-config", "ui-seed", "ui-clean", "ui-check") ||
            !File(cacheDir, "allow-container-$distribution-$test").delete()
        ) {
            finish()
            return
        }
        if (test in setOf("image", "ports", "packet", "v6", "resume6", "dual", "switch", "live", "lan", "noble", "web", "bridge", "cli", "pg", "native-pg")) {
            try {
                startForegroundService(android.content.Intent(this, WebTrialService::class.java))
            } catch (e: IllegalStateException) {
                Log.w("NGDockerQA", "Foreground service unavailable", e)
            }
        }
        Thread({
            val tag = "NGDockerQA"
            try {
                val space = if (distribution == "ubuntu") LinuxSpace(this, 51)
                    else LinuxSpace.distribution(this, distribution)
                val account = checkNotNull(SpaceAccounts(space).selected())
                check(account.name() == if (distribution == "ubuntu") "ngfusionqa" else "nguserqa")
                if (test in setOf("image", "ports", "packet", "v6", "resume6", "dual", "switch", "live", "lan", "noble", "web", "bridge", "cli", "pg", "native-pg")) {
                    kotlinx.coroutines.runBlocking {
                        SpaceEngine.start(space, account.name())
                        try {
                            val api = LocalDocker(space)
                            if (test == "packet" || test == "ports" || test == "image") {
                                val script = assets.open("container/net-$test.sh").bufferedReader().use { it.readText().replace("\r","") }
                                val cycle = if (test == "image") intent.getStringExtra("cycle") else null
                                if (cycle != null) require(cycle.matches(Regex("[a-f0-9]{10}")))
                                val id = cycle ?: java.util.UUID.randomUUID().toString().take(10)
                                val argv = mutableListOf("/usr/bin/bash","-c",script,test,account.name(),id)
                                if (test == "image") {
                                    argv.add(assets.open("container/native-pg.yaml").bufferedReader().use { it.readText().replace("\r","") })
                                    argv.add(assets.open("container/build-mounts.sh").bufferedReader().use { it.readText().replace("\r","") })
                                    argv.add(if (cycle == null) "normal" else if (intent.getBooleanExtra("interrupt", false)) "interrupt" else "resume")
                                }
                                space.startCommand(argv,mapOf("LC_ALL" to "C")).use {
                                    it.input().close()
                                    // The logcat ring can wrap before the host reads it.
                                    val journal = cycle?.let { key ->
                                        java.io.File(cacheDir, "build-$key.log").bufferedWriter()
                                    }
                                    journal.use { sink ->
                                        it.output().bufferedReader().forEachLine { line ->
                                            val record = "${test.uppercase()} $line"
                                            sink?.apply { write("${android.os.Process.myPid()} ${android.os.Process.myTid()} I NGDockerQA: $record")
                                                newLine(); flush() }
                                            Log.i(tag, record)
                                        }
                                    }
                                    check(it.await().succeeded())
                                }
                                return@runBlocking
                            } else if (test == "v6" || test == "resume6") {
                                val script = assets.open("container/net-v6.sh").bufferedReader().use { it.readText().replace("\r","") }
                                val marker = File(cacheDir,"v6-$distribution")
                                if (test == "v6") marker.writeText(java.util.UUID.randomUUID().toString().take(10))
                                val id = marker.readText()
                                check(id.matches(Regex("[a-f0-9-]{10}")))
                                space.startCommand(listOf("/usr/bin/bash","-c",script,test,account.name(),id),mapOf("LC_ALL" to "C")).use {
                                    it.input().close()
                                    it.output().bufferedReader().forEachLine { line -> Log.i(tag,"V6 $line") }
                                    check(it.await().succeeded())
                                }
                                if (test == "v6") {
                                    Log.i(tag, "V6 READY_FOR_FORCE_STOP $distribution")
                                    Thread.sleep(120000)
                                } else marker.delete()
                                return@runBlocking
                            } else if (test == "dual") {
                                val script=assets.open("container/net-dual.sh").bufferedReader().use { it.readText().replace("\r","") }
                                val id=java.util.UUID.randomUUID().toString().take(10)
                                for (phase in listOf("start", "finish")) {
                                    if (phase == "finish") {
                                        SpaceEngine.stop(space.id())
                                        SpaceEngine.start(space, account.name())
                                        Log.i(tag,"DUAL ENGINE_RESTART")
                                    }
                                    space.startCommand(listOf("/usr/bin/bash","-c",script,"dual",account.name(),id,phase),mapOf("LC_ALL" to "C")).use {
                                        it.input().close()
                                        it.output().bufferedReader().forEachLine { line -> Log.i(tag,"DUAL $line") }
                                        check(it.await().succeeded())
                                    }
                                }
                                return@runBlocking
                            } else if (test == "switch") {
                                val script=assets.open("container/net-switch.sh").bufferedReader().use { it.readText().replace("\r","") }
                                space.startCommand(listOf("/usr/bin/bash","-c",script,"switch",account.name()),mapOf("LC_ALL" to "C")).use {
                                    it.input().close()
                                    it.output().bufferedReader().forEachLine { line -> Log.i(tag,"SWITCH $line") }
                                    check(it.await().succeeded())
                                }
                                return@runBlocking
                            } else if (test == "live") {
                                val name="ng-"+java.util.UUID.randomUUID().toString().take(8)
                                val script="""
                                    set -eu
                                    export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
                                    work=$(mktemp -d /tmp/ng-live.XXXXXXXX)
                                    trap 'cat "${'$'}work/client" "${'$'}work"/server* 2>/dev/null || :; docker rm -f $name-client $name-svc >/dev/null 2>&1 || :; docker network rm $name-net >/dev/null 2>&1 || :; rm -f "${'$'}work/client" "${'$'}work/server1" "${'$'}work/server2"; rmdir "${'$'}work"' EXIT
                                    docker network create -d bridge $name-net
                                    docker network inspect $name-net --format '{{.Name}}'
                                    docker run --rm --pull never --name $name-client --network $name-net ubuntu:24.04 bash -ec '
                                        echo CLIENT-START
                                        for n in 1 2; do
                                            for i in {1..180}; do
                                                if { read -t 5 value < /dev/tcp/$name-svc/18081; } 2>/dev/null; then
                                                    test "${'$'}value" = "$name-${'$'}n"
                                                    echo CLIENT-OK-${'$'}n
                                                    break
                                                fi
                                                sleep 1
                                            done
                                            test "${'$'}{value:-}" = "$name-${'$'}n"
                                        done' >"${'$'}work/client" 2>&1 &
                                    client=${'$'}!
                                    for i in {1..40}; do grep -q CLIENT-START "${'$'}work/client" && break; sleep .25; done
                                    grep CLIENT-START "${'$'}work/client"
                                    port= udp=
                                    for n in 1 2; do
                                        docker run --rm --pull never --name $name-svc --network $name-net -t -p "127.0.0.1:${'$'}port:18080/tcp" -p "127.0.0.1:${'$'}udp:18080/udp" --expose 18081 ubuntu:24.04 bash -ec "
                                            apt-get update -qq
                                            apt-get install -y -qq netcat-traditional
                                            echo $name-${'$'}n | nc.traditional -n -l -p 18081 -w 10
                                            echo $name-${'$'}n | nc.traditional -n -l -p 18080 -w 10
                                            echo $name-${'$'}n | nc.traditional -u -n -l -p 18080 -w 2
                                        " >"${'$'}work/server${'$'}n" 2>&1 &
                                        server=${'$'}!
                                        for i in {1..120}; do
                                            kill -0 "${'$'}server" || exit 1
                                            grep -q CLIENT-OK-${'$'}n "${'$'}work/client" && break
                                            sleep 1
                                        done
                                        grep CLIENT-OK-${'$'}n "${'$'}work/client"
                                        tcpAddr=$(docker port $name-svc 18080/tcp)
                                        udpAddr=$(docker port $name-svc 18080/udp)
                                        echo "round=${'$'}n tcp=${'$'}tcpAddr udp=${'$'}udpAddr"
                                        if [ "${'$'}n" = 2 ]; then test "${'$'}tcpAddr" = "127.0.0.1:${'$'}port"; test "${'$'}udpAddr" = "127.0.0.1:${'$'}udp"; fi
                                        port=${'$'}{tcpAddr##*:}
                                        udp=${'$'}{udpAddr##*:}
                                        echo "CHECK ${'$'}port ${'$'}udp $name-${'$'}n"
                                        wait "${'$'}server"
                                    done
                                    wait "${'$'}client"
                                    docker network rm $name-net
                                """.trimIndent()
                                space.startCommand(listOf("/usr/bin/bash","-c",script),mapOf("LC_ALL" to "C")).use {
                                    it.input().close()
                                    it.output().bufferedReader().forEachLine { line ->
                                        if (!line.contains("Reading database")) Log.i(tag,"LIVE $line")
                                        if (line.startsWith("CHECK ")) {
                                            val (_,tcp,udp,marker)=line.split(" ")
                                            java.net.Socket("127.0.0.1",tcp.toInt()).use { sock ->
                                                sock.soTimeout=3000
                                                sock.shutdownOutput()
                                                check(sock.getInputStream().bufferedReader().readLine()==marker)
                                            }
                                            Thread.sleep(500)
                                            java.net.DatagramSocket().use { sock ->
                                                sock.soTimeout=4000
                                                sock.connect(java.net.InetAddress.getByName("127.0.0.1"),udp.toInt())
                                                sock.send(java.net.DatagramPacket(byteArrayOf(65,10),2))
                                                val pkt=java.net.DatagramPacket(ByteArray(128),128)
                                                sock.receive(pkt)
                                                check(String(pkt.data,0,pkt.length).trim()==marker)
                                            }
                                            Log.i(tag,"LIVE verified $marker")
                                        }
                                    }
                                    check(it.await().succeeded())
                                }
                                return@runBlocking
                            } else if (test == "lan") {
                                val ip = checkNotNull(intent.getStringExtra("address"))
                                check(android.util.Patterns.IP_ADDRESS.matcher(ip).matches() && ':' !in ip)
                                val port = java.net.ServerSocket(0).use { it.localPort }
                                val nonce = java.util.UUID.randomUUID().toString()
                                val name = "nglan-" + nonce.take(8)
                                val script = """
                                    set -eu
                                    export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
                                    docker run --rm --pull never --name $name -t -p $ip:$port:18080/tcp -p $ip:$port:18080/udp --expose 18081 ubuntu:24.04 bash -ec '
                                        apt-get update -qq
                                        apt-get install -y -qq netcat-traditional
                                        echo $nonce | nc.traditional -n -l -p 18081 -w 30
                                        echo lan-ready-$nonce
                                        echo $nonce | nc.traditional -n -l -p 18080 -w 20
                                        echo $nonce | nc.traditional -n -u -l -p 18080 -w 3
                                    ' > /tmp/$name.log 2>&1 &
                                    server=$!
                                    trap 'cat /tmp/$name.log; rm -f /tmp/$name.log; docker stop -t 1 $name >/dev/null 2>&1 || true' EXIT
                                    for i in {1..90}; do
                                        kill -0 "${'$'}server" || exit 1
                                        grep -q "Setting up netcat-traditional" /tmp/$name.log && break
                                        sleep 1
                                    done
                                    sleep 1
                                    docker run --rm --pull never ubuntu:24.04 bash -ec 'read -t 6 line < /dev/tcp/$name/18081; test "${'$'}line" = "$nonce"'
                                    echo LAN_READY $ip $port $nonce
                                    wait "${'$'}server"
                                """.trimIndent()
                                space.startCommand(listOf("/usr/bin/bash","-c",script),mapOf("LC_ALL" to "C")).use {
                                    it.input().close()
                                    it.output().bufferedReader().forEachLine { line -> Log.i(tag,"LAN $line") }
                                    check(it.await().succeeded())
                                }
                                return@runBlocking
                            } else if (test == "noble") {
                                val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
                                val marker = java.util.UUID.randomUUID().toString()
                                val script = """
                                    set -eu
                                    export PATH=/usr/local/bin:/usr/bin:/bin HOME=/root DOCKER_HOST=unix:///run/docker.sock
                                    work=$(mktemp -d /home/${account.name()}/ng-noble.XXXXXXXX)
                                    trap 'rm -f "${'$'}work/plain" "${'$'}work/private"; rmdir "${'$'}work/sub" "${'$'}work"' EXIT
                                    docker run --rm --pull never -t -p 127.0.0.1:$port:18080 -v "${'$'}work:/data" ubuntu:24.04 bash -ec '
                                        test -t 0
                                        umask
                                        echo visible >/data/plain
                                        mkdir /data/sub
                                        umask 077
                                        echo private >/data/private
                                        umask 022
                                        stat -c "%a %n" /data/plain /data/private /data/sub
                                        getent ahostsv4 example.com
                                        script -qec "echo nested-pty" /dev/null
                                        apt-get update
                                        apt-get install -y hello netcat-traditional
                                        hello
                                        echo ng-listener-ready
                                        echo $marker | nc.traditional -n -l -p 18080 -w 8
                                    '
                                    docker run --rm --pull never ubuntu:24.04 getent ahostsv4 example.com
                                    stat -c "%a %n" "${'$'}work/plain" "${'$'}work/private" "${'$'}work/sub"
                                    test "$(stat -c %a "${'$'}work/plain")" = 644
                                    test "$(stat -c %a "${'$'}work/private")" = 600
                                    test "$(stat -c %a "${'$'}work/sub")" = 755
                                """.trimIndent()
                                space.startCommand(listOf("/usr/bin/bash","-c",script),mapOf("LC_ALL" to "C")).use {
                                    it.input().close()
                                    val output=it.output().bufferedReader().useLines { lines ->
                                        lines.onEach { line ->
                                            if (!line.contains("% [") && line.isNotBlank()) Log.i(tag, "NOBLE $line")
                                            if (line.trim() == "ng-listener-ready") {
                                                var matched = false
                                                for (attempt in 1..30) {
                                                    Thread.sleep(100)
                                                    try {
                                                        java.net.Socket("127.0.0.1",port).use { socket ->
                                                            socket.soTimeout=3000
                                                            socket.shutdownOutput()
                                                            matched=socket.getInputStream().bufferedReader().readLine()==marker
                                                        }
                                                        break
                                                    } catch (_: java.net.ConnectException) { }
                                                }
                                                check(matched) { "loopback mapping failed" }
                                                Log.i(tag,"NOBLE Android loopback $port -> 18080 OK")
                                            }
                                        }.joinToString("\n")
                                    }
                                    check(it.await().succeeded() && "Hello, world!" in output && "nested-pty" in output &&
                                        "posix_openpt" !in output && "Can not write log" !in output)
                                }
                                return@runBlocking
                            } else if (test in setOf("cli", "pg", "native-pg")) {
                                val sample = if (test == "cli") "bridge" else test
                                val yaml = assets.open("container/$sample.yaml").bufferedReader().use { it.readText() }
                                val project = "asl-" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
                                if (test != "cli") {
                                    val root = if (distribution == "ubuntu") "ubuntu-root-51" else "ng-$distribution"
                                    if(test == "native-pg") {
                                        if ("localhost/asl-ng-jdbc:1" !in api.inspect().images) api.loadImage(api.inspect()) { File(filesDir, "$root/tmp/jdbc.tar").inputStream() }
                                        if ("postgres:16-bookworm" !in api.inspect().images) space.startCommand(listOf("/usr/bin/bash","-c",
                                            "cd / && HOME=/root timeout 150 /usr/local/bin/docker -H unix:///run/docker.sock load -i /tmp/native-pg.tar"),
                                            mapOf("LC_ALL" to "C")).use { command ->
                                            command.input().close()
                                            val result = command.output().bufferedReader().readText()
                                            Log.i(tag,"NATIVE_LOAD " + result.takeLast(1400))
                                            check(command.await().succeeded())
                                        }
                                    } else api.loadImage(api.inspect()) { File(filesDir, "$root/tmp/$test.tar").inputStream() }
                                }
                                WebTrial.run(space, yaml, project, terminal = true, postgres = test != "cli", nativePg = test == "native-pg")
                                return@runBlocking
                            }
                            val state = api.inspect()
                            val root = if (distribution == "ubuntu") "ubuntu-root-51" else "ng-$distribution"
                            api.loadImage(state) { File(filesDir, "$root/tmp/$test.tar").inputStream() }
                            val yaml = assets.open("container/$test.yaml").bufferedReader().use { it.readText() }
                            val project = api.preview(api.inspect(), "qa-" + java.util.UUID.randomUUID()) { yaml.byteInputStream() }
                            check(project.missing.isEmpty()) { project.missing.joinToString() }
                            if (test == "bridge") {
                                check(project.services == listOf("db","web"))
                                WebTrial.run(space, project.yaml.decodeToString(), project.name)
                                val split = yaml.replace("networks: [backend]\n    ports", "networks: [frontend]\n    ports")
                                    .replace("  backend:\n", "  frontend: {}\n  backend:\n")
                                val other = api.preview(api.inspect(), "qa-" + java.util.UUID.randomUUID()) { split.byteInputStream() }
                                val compiled = org.json.JSONObject(other.yaml.decodeToString())
                                val services = compiled.getJSONObject("services")
                                val ip = services.getJSONObject("db").getJSONObject("annotations")
                                    .getString("dev.asl.ng.routes").substringBefore(";").split(" ")[1].toInt()
                                val address = java.net.InetAddress.getByAddress(java.nio.ByteBuffer.allocate(4).putInt(ip).array())
                                services.getJSONObject("web").getJSONObject("environment").put("QA_PRIVATE_IP", address.hostAddress)
                                WebTrial.run(space, compiled.toString(), other.name, true)
                            } else WebTrial.run(space, yaml)
                        } finally { SpaceEngine.stop(space.id()) }
                    }
                    Log.i(tag, "END $distribution $test code=0")
                    return@Thread
                }
                if (test == "caps") {
                    for (row in IsolationProbe.host(this)) Log.i(tag, "HOST $row")
                    for (row in IsolationProbe.guest(this, space)) Log.i(tag, "GUEST $row")
                }
                val sample = assets.open("container/compose.yaml").bufferedReader().use { it.readText() }
                if (test == "ui-config") {
                    check(distribution == "ubuntu")
                    kotlinx.coroutines.runBlocking {
                        check(space.id() !in SpaceEngine.spaces.value)
                        SpaceEngine.start(space, account.name())
                        try {
                            val api = LocalDocker(space)
                            val image = "localhost/asl-ng-busybox:1"
                            val initial = api.inspect()
                            check(initial.engine != null && initial.user == account.name())
                            check(initial.containers.isEmpty())
                            if (image !in initial.images) {
                                api.loadImage(initial) {
                                    File(filesDir, "ubuntu-root-51/tmp/ng-container16/busybox.tar").inputStream()
                                }
                            }
                            val snapshot = api.inspect()
                            check(image in snapshot.images)
                            Log.i(tag, "COMPONENT_LOAD $image")
                            val project = api.preview(snapshot, "acceptance-compose-51") { sample.byteInputStream() }
                            check(project.missing.isEmpty() && project.services == listOf("web"))
                            check(project.images == listOf(image))
                            Log.i(tag, "COMPONENT_CONFIG ${project.name}")
                            try {
                                api.apply(snapshot, project, down = false)
                                for (action in listOf(LocalDocker.Action.STOP, LocalDocker.Action.START, LocalDocker.Action.RESTART)) {
                                    val view = api.inspect()
                                    val task = view.containers.single { it.name == "${project.name}-web-1" }
                                    check(task.state == if (action == LocalDocker.Action.START) "exited" else "running")
                                    api.change(view, task, action)
                                    Log.i(tag, "COMPONENT_ACTION $action")
                                }
                                java.net.Socket("127.0.0.1", 18761).use { socket ->
                                    socket.soTimeout = 2000
                                    socket.getOutputStream().write("GET /sample.txt HTTP/1.0\r\nHost: localhost\r\n\r\n".toByteArray())
                                    val response = socket.getInputStream().readNBytes(4096).decodeToString()
                                    check(response.contains(" 200 ") && response.substringAfter("\r\n\r\n").trim() == "NG-BUSYBOX-READ-OK")
                                    Log.i(tag, "COMPONENT_HTTP 200")
                                }
                            } finally {
                                api.apply(snapshot, project, down = true)
                            }
                            check(api.inspect().containers.isEmpty())
                            Log.i(tag, "COMPONENT_DOWN")
                        } finally {
                            SpaceEngine.stop(space.id())
                        }
                    }
                    Log.i(tag, "END ubuntu ui-config code=0")
                    return@Thread
                }
                val code = assets.open("container/trial.sh").bufferedReader().use { it.readText() }
                    .replace("#NG_COMPOSE_FIXTURE", sample.trimEnd())
                val argv = listOf("/usr/bin/bash", "--noprofile", "--norc", "-c",
                    code, "container-test", test, account.name(), android.system.Os.geteuid().toString(),
                    android.system.Os.getegid().toString())
                if (test in setOf("setup-uid", "reset-uid", "native-uid", "cleanup-uid")) check(distribution == "ubuntu")
                if (test.startsWith("ui-") || test == "linux-languages") check(distribution == "ubuntu")
                val env = if (test in setOf("engine", "native-uid") && distribution == "ubuntu")
                    mapOf("LC_ALL" to "C", "NG_TRIAL_START_TASK" to "1")
                    else mapOf("LC_ALL" to "C")
                val trial = when (test) {
                    "engine", "cleanup-engine", "setup-uid", "reset-uid", "ui-install" -> space.startCommand(argv, env)
                    // Compare the exact same app identity at both ends of an
                    // AF_UNIX connection. Keep the kernel credentials intact.
                    "native-uid", "cleanup-uid" -> space.startCommandAs(
                        LinuxSpace.Identity(android.system.Os.geteuid().toLong(),
                            android.system.Os.getegid().toLong()), argv, env)
                    else -> space.startCommandAs(
                        LinuxSpace.Identity(account.uid(), account.gid(), account.groups()), argv, env)
                }
                trial.use {
                    it.input().close()
                    it.output().bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            Log.i(tag, line.take(1600))
                            if (test == "engine" && line in setOf("NG_HTTP_READY", "NG_HTTP_STOPPED")) {
                                val check = runCatching {
                                    java.net.Socket().use { socket ->
                                        socket.connect(java.net.InetSocketAddress("127.0.0.1", 18761), 550)
                                        socket.soTimeout = 850
                                        socket.getOutputStream().write(
                                            "GET /sample.txt HTTP/1.0\r\nHost: localhost\r\n\r\n".toByteArray())
                                        val response = socket.getInputStream().readNBytes(4096).decodeToString()
                                        if (response.startsWith("HTTP/1.") && response.contains(" 200 ") &&
                                            response.substringAfter("\r\n\r\n").trim() == "NG-BUSYBOX-READ-OK")
                                            "200 body=verified" else "unexpected"
                                    }
                                }.getOrElse { it.javaClass.simpleName }
                                Log.i(tag, "ANDROID_$line $check")
                            }
                        }
                    }
                    Log.i(tag, "END $distribution $test ${it.await()}")
                }
            } catch (e: Exception) {
                Log.e(tag, "TRIAL_ERROR $distribution $test", e)
            } finally {
                if (test in setOf("image", "ports", "packet", "v6", "resume6", "dual", "switch", "live", "lan", "noble", "web", "bridge", "cli", "pg", "native-pg")) stopService(android.content.Intent(this, WebTrialService::class.java))
                runOnUiThread { finish() }
            }
        }, "ng-container-qa").start()
    }
}
