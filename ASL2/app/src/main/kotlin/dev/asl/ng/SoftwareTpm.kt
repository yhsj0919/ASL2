package dev.asl.ng

import android.content.Context
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.IOException

/** One software TPM per space. The owning process is the ASL application process. */
internal object SoftwareTpm {
    private val running = mutableMapOf<LinuxSpace.Id, GuestExecution.Command>()
    private const val socket = "/run/asl-tpm/tpm.sock"

    fun configure(context: Context, space: LinuxSpace, enabled: Boolean) {
        if (enabled) {
            if (!space.guestPath("/usr/bin/swtpm").canExecute() ||
                !space.guestPath("/usr/lib/aarch64-linux-gnu/libtss2-tcti-swtpm.so.0").isFile) {
                if (space.id().distribution() != "ubuntu")
                    throw IOException("请先在此发行版安装 swtpm 和 tss2 的 swtpm 模块")
                UbuntuPackages.transact(context, space, {}) {
                    refresh()
                    install(listOf("swtpm", "libtss2-tcti-swtpm0t64"))
                    clean()
                }
            }
            start(space)
        } else synchronized(this) { running.remove(space.id())?.close() }
        context.devicePrefs(space).edit().putBoolean("tpm", enabled).apply()
    }

    @Synchronized
    fun environment(context: Context, space: LinuxSpace): String? {
        if (!context.devicePrefs(space).getBoolean("tpm", false)) return null
        start(space)
        return "swtpm:path=$socket"
    }

    @Synchronized
    private fun start(space: LinuxSpace) {
        if (running[space.id()]?.isAlive == true) return
        val account = SpaceAccounts(space).selected()
        val group = account?.gid() ?: 0
        space.startCommand(listOf("/usr/bin/bash", "-ec", """
            install -d -m 700 /var/lib/asl-tpm /run/asl-tpm
            rm -f $socket $socket.ctrl
            chown 0:$group /run/asl-tpm
            chmod 0710 /run/asl-tpm
        """.trimIndent()), emptyMap()).use {
            if (!it.await().succeeded()) throw IOException("无法初始化 TPM 目录")
        }
        // Only the selected group can traverse the root-owned socket directory.
        val command = space.startCommand(listOf("/usr/bin/bash", "-c", "exec /usr/bin/swtpm \"\$@\"", "asl-tpm", "socket", "--tpm2",
            "--seccomp", "action=none", "--tpmstate", "dir=/var/lib/asl-tpm,mode=0600,lock",
            "--server", "type=unixio,path=$socket,mode=0666",
            "--ctrl", "type=unixio,path=$socket.ctrl,mode=0666",
            "--flags", "not-need-init,startup-clear"), emptyMap())
        try {
            repeat(100) {
                Thread.sleep(40)
                if (!command.isAlive) throw IOException("软件 TPM 启动失败 " + command.output().bufferedReader().readText().takeLast(300))
                if (space.guestPath(socket).exists() && space.guestPath("$socket.ctrl").exists()) {
                    running[space.id()] = command
                    return
                }
            }
            throw IOException("软件 TPM 套接字未就绪")
        } finally {
            if (running[space.id()] !== command) command.close()
        }
    }
}
