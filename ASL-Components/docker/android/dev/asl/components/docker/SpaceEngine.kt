package dev.asl.components.docker

import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Own only daemons started by this process. A socket alone never grants stop rights. */
object SpaceEngine {
    private class Run(val command: GuestExecution.Command) {
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        @Volatile var ready = false
        @Volatile var failure = "引擎启动失败，请检查本空间的服务日志"
    }

    private val runs = mutableMapOf<LinuxSpace.Id, Run>()
    private val active = MutableStateFlow(emptySet<LinuxSpace.Id>())
    val spaces = active.asStateFlow()
    fun owns(id: LinuxSpace.Id) = id in spaces.value

    suspend fun start(space: LinuxSpace, expectedUser: String) = runInterruptible(Dispatchers.IO) {
        val id = space.id()
        val user = SpaceAccounts(space).selected()
        if ((user?.name() ?: "root") != expectedUser) throw IOException("当前用户已改变，请刷新")
        val run = synchronized(runs) {
            if (runs.containsKey(id)) throw IOException("本空间已有引擎在运行")
            val args = listOf("/usr/bin/bash", "--noprofile", "--norc", "-c", SERVICE,
                "asl-docker-service", (user?.gid() ?: 0).toString())
            Run(space.startCommand(args, mapOf("LC_ALL" to "C"))).also {
                runs[id] = it
                active.value = runs.keys.toSet()
            }
        }
        thread(name = "asl-docker-${id.distribution()}-${id.number()}") {
            try {
                run.command.use { command ->
                    command.output().bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            when (line) {
                                "ASL-ENGINE-READY" -> { run.ready = true; run.started.countDown() }
                                "ASL-ENGINE-CONFLICT" -> run.failure = "已有本机引擎或套接字，未接管"
                                "ASL-ENGINE-CTR" -> run.failure = "本空间的 containerd 未就绪"
                                "ASL-ENGINE-API" -> run.failure = "本空间的 Docker API 未就绪"
                            }
                        }
                    }
                    command.await()
                }
            } catch (_: IOException) {
                run.failure = "引擎连接意外中断"
            } finally {
                synchronized(runs) {
                    runs.remove(id, run)
                    active.value = runs.keys.toSet()
                }
                run.ready = false
                run.started.countDown()
                run.stopped.countDown()
            }
        }
        try {
            if (!run.started.await(18, TimeUnit.SECONDS)) throw IOException("引擎启动超时")
            if (!run.ready) throw IOException(run.failure)
        } finally {
            if (!run.ready && run.stopped.count != 0L) run.command.stop()
        }
    }

    suspend fun stop(id: LinuxSpace.Id) = runInterruptible(Dispatchers.IO) {
        val run = synchronized(runs) { runs[id] } ?: return@runInterruptible
        run.command.input().close()
        if (!run.stopped.await(10, TimeUnit.SECONDS)) {
            run.command.stop()
            if (!run.stopped.await(3, TimeUnit.SECONDS)) throw IOException("引擎尚在退出，请稍后刷新")
        }
    }

    // Separate state from the distribution's daemon. Never connect to a remote
    // endpoint, load its daemon.json or replace an already bound socket.
    private val SERVICE = """
        set -eu
        umask 077
        export USER=root LOGNAME=root HOME=/root PATH=/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin
        export NG_NETLINK_MODE=loopback NG_MOUNT_VIEW=private NG_PEER_VIEW=tree GOMAXPROCS=2 GODEBUG=asyncpreemptoff=1
        unset DOCKER_CONTEXT DOCKER_HOST DOCKER_TLS_VERIFY DOCKER_CERT_PATH CONTAINERD_ADDRESS
        [ "${'$'}(id -u)" = 0 ] || exit 1
        run=/run/asl-docker
        data=/var/lib/asl-docker
        for path in /run /var/lib "${'$'}run" "${'$'}data"; do [ ! -L "${'$'}path" ] || exit 1; done
        if [ -f /run/asl-docker/network-owner.json ] && [ -x /usr/local/bin/ng-network ]; then
            /usr/local/bin/ng-network --recover
        fi
        for file in /run/docker.sock /var/run/docker.sock; do
            if [ -e "${'$'}file" ] || [ -L "${'$'}file" ]; then echo ASL-ENGINE-CONFLICT; exit 1; fi
        done
        mkdir -p "${'$'}run" "${'$'}data" "${'$'}run/tmp" "${'$'}run/config" "${'$'}run/home"
        export XDG_RUNTIME_DIR="${'$'}run" DOCKER_CONFIG="${'$'}run/config" TMPDIR="${'$'}run/tmp" HOME="${'$'}run/home"
        cd "${'$'}run"
        printf '{}\n' > daemon.json
        printf 'version = 3\n' > containerd.toml
        ctr=
        engine=
        gateway=
        endpoint=/run/docker.sock
        if [ -x /usr/local/bin/ng-network ] && [ -x /usr/local/bin/ng-oci ]; then endpoint=/run/asl-docker/daemon.sock; fi
        close_service() {
            if [ -n "${'$'}gateway" ]; then kill "${'$'}gateway" 2>/dev/null || :; wait "${'$'}gateway" || :; fi
            if [ -n "${'$'}engine" ]; then kill "${'$'}engine" 2>/dev/null || :; wait "${'$'}engine" || :; fi
            if [ -n "${'$'}ctr" ]; then kill "${'$'}ctr" 2>/dev/null || :; wait "${'$'}ctr" || :; fi
        }
        trap close_service EXIT
        trap 'exit 0' TERM HUP INT
        containerd --config "${'$'}run/containerd.toml" --root "${'$'}data/ctr" --state "${'$'}run/state" \
            --address "${'$'}run/ctr.sock" >containerd.log 2>&1 &
        ctr=${'$'}!
        for _ in {1..120}; do
            if grep -q 'successfully booted' containerd.log || ! kill -0 "${'$'}ctr" 2>/dev/null; then break; fi
            sleep .05
        done
        if ! grep -q 'successfully booted' containerd.log; then echo ASL-ENGINE-CTR; exit 1; fi
        extra=()
        engine_path="${'$'}PATH"
        if [ -f /usr/local/bin/ng-oci ] && [ -x /usr/local/bin/ng-oci ] && [ ! -L /usr/local/bin/ng-oci ]; then
            # BuildKit looks up runc independently of Docker's default runtime.
            # Keep this adapter private to dockerd and leave the distro binary intact.
            [ ! -L build-bin ] || exit 1
            mkdir -p build-bin
            if [ -L build-bin/runc ] || [ ! -x build-bin/runc ] || ! cmp -s /usr/local/bin/ng-oci build-bin/runc; then
                stage=${'$'}(mktemp build-bin/.runc.XXXXXX)
                cp /usr/local/bin/ng-oci "${'$'}stage"
                chmod 755 "${'$'}stage"
                mv -fT "${'$'}stage" build-bin/runc
            fi
            engine_path="/run/asl-docker/build-bin:${'$'}PATH"
            extra+=(--add-runtime=ng=/usr/local/bin/ng-oci --default-runtime=ng --no-new-privileges)
        fi
        PATH="${'$'}engine_path" dockerd "${'$'}{extra[@]}" --config-file "${'$'}run/daemon.json" --containerd="${'$'}run/ctr.sock" --host=unix://${'$'}endpoint \
            --group="${'$'}1" --data-root="${'$'}data/engine" --exec-root="${'$'}run/exec" --pidfile="${'$'}run/docker.pid" \
            --storage-driver=vfs --bridge=none --iptables=false --ip6tables=false --ip-forward=false \
            --ip-masq=false >engine.log 2>&1 &
        engine=${'$'}!
        for _ in {1..120}; do
            if grep -q 'API listen' engine.log || ! kill -0 "${'$'}engine" 2>/dev/null; then break; fi
            sleep .05
        done
        if ! grep -q 'API listen' engine.log; then echo ASL-ENGINE-API; exit 1; fi
        if [ "${'$'}endpoint" != /run/docker.sock ]; then
            /usr/local/bin/ng-network >network.log 2>&1 &
            gateway=${'$'}!
            for _ in {1..100}; do
                if [ -S /run/docker.sock ]; then break; fi
                kill -0 "${'$'}gateway" || exit 1
                sleep .05
            done
            chgrp "${'$'}1" /run/docker.sock
            chmod 660 /run/docker.sock
        fi
        echo ASL-ENGINE-READY
        while kill -0 "${'$'}engine" "${'$'}ctr" 2>/dev/null; do
            rc=0
            read -rt 1 _ || rc=${'$'}?
            [ "${'$'}rc" -gt 128 ] || break
        done
    """.trimIndent()
}
