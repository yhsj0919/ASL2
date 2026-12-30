package dev.asl.ng.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/** 空间服务与 PTY 分开。每个服务组按依赖顺序启动，逆序停止。 */
class SpaceServices private constructor(private val spaceId: LinuxSpace.Id) {
    companion object {
        private val spaces = java.util.concurrent.ConcurrentHashMap<LinuxSpace.Id, SpaceServices>()
        fun forSpace(id: LinuxSpace.Id) = spaces.computeIfAbsent(id) { SpaceServices(it) }
        // PR_SET_PDEATHSIG 绑定创建线程，不能用启动页面的临时线程创建常驻子进程。
        private val owner = Executors.newSingleThreadExecutor { Thread(it, "ng-service-owner") }
    }

    private val scheduler = java.util.concurrent.ScheduledThreadPoolExecutor(1) {
        Thread(it, "ng-unit-clock").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true; setKeepAliveTime(30, java.util.concurrent.TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }

    private val groups = mutableMapOf<String, Group>()
    private val current = MutableStateFlow<Map<String, String>>(emptyMap())
    val active = current.asStateFlow()
    private val problem = MutableStateFlow<String?>(null)
    val failure = problem.asStateFlow()
    private fun publish() { current.value = groups.mapValues { it.value.address } }

    inner class Group internal constructor(private val name: String) {
        internal var address = ""
        internal var onStop: (() -> Unit)? = null
        private var future: java.util.concurrent.ScheduledFuture<*>? = null
        internal var onExit: ((GuestExecution.Outcome) -> Boolean)? = null
        internal fun later(delay: Long, task: () -> Unit) {
            future = scheduler.schedule({
                synchronized(this@SpaceServices) {
                    if (groups[name] === this) try { task() } catch (e: Exception) {
                        problem.value = "$name 激活失败"
                        android.util.Log.w("NGService", name, e)
                        stop(name)
                    }
                }
            }, delay, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        private val commands = mutableListOf<GuestExecution.Command>()
        fun launch(factory: () -> GuestExecution.Command): GuestExecution.Command {
            val pending = owner.submit<GuestExecution.Command> { factory() }
            val cmd = try { pending.get() } catch (e: InterruptedException) {
                owner.execute { runCatching { pending.get().close() } }
                throw e
            }
            commands.add(cmd)
            cmd.input().close()
            Thread({
                try { cmd.output().use { input ->
                    val buffer = ByteArray(8192)
                    while (input.read(buffer) >= 0) Unit
                } } catch (_: java.io.IOException) { /* 停止时管道可能提前关闭 */ }
                // EOF 不表示退出。旧实例的延迟通知不得误停同名新实例。
                val result = cmd.await()
                synchronized(this@SpaceServices) {
                    if (groups[name] === this) {
                        android.util.Log.i("NGService", "$name exited $result")
                        commands.remove(cmd)
                        if (onExit?.invoke(result) != true) stop(name)
                    }
                }
            }, "ng-service-output").start()
            return cmd
        }

        internal fun close() {
            future?.cancel(false)
            try { onStop?.invoke() } catch (e: Exception) {
                android.util.Log.w("NGService", "$name 停止钩子失败", e)
            }
            commands.asReversed().forEach { it.close() }
            commands.forEach { it.await() }
        }
    }

    @Synchronized fun start(name: String, setup: Group.() -> String): String {
        groups[name]?.let { return it.address }
        val group = Group(name)
        try {
            group.address = group.setup()
            groups[name] = group
            publish()
            return group.address
        } catch (e: Exception) {
            group.close()
            throw e
        }
    }

    @Synchronized internal fun stop(name: String) {
        groups.remove(name)?.close()
        publish()
    }
    @Synchronized fun stopAll() {
        SpaceTun.forget(spaceId)
        groups.keys.toList().asReversed().forEach { stop(it) }
    }

    // 独立于桌面和 PTY。按文件名启动前台脚本，不执行完整的 init 或路由器网络脚本。
    @Synchronized fun startConfigured(space: LinuxSpace, asRoot: Boolean) {
        // 配置不完整时仍保留管理终端，方便在客体内修复；不放宽服务的权限要求。
        try { InitServices(space, this).boot(); problem.value = null }
        catch (e: InterruptedException) { throw e }
        catch (e: Exception) {
            android.util.Log.w("NGService", "空间服务启动失败 " + space.id(), e)
            problem.value = "系统服务启动失败，请检查 /etc/asl-services.list 和服务配置"
        }
        val system = "/etc/asl-autostart.d"
        val root = LinuxSpace.Identity(0L, 0L, emptyList())
        startDirectory(space, system, root, "root", "/root", true)
        if (asRoot) return
        val account = SpaceAccounts(space).selected() ?: return
        if (account.uid() == 0L) return
        startDirectory(space, account.home() + "/.config/asl/autostart.d",
            LinuxSpace.Identity(account.uid(), account.gid(), account.groups()),
            account.name(), account.home(), false)
    }

    private fun startDirectory(space: LinuxSpace, dir: String, identity: LinuxSpace.Identity,
                               user: String, home: String, system: Boolean) {
        val files = space.guestPath(dir).listFiles() ?: return
        // 宿主文件全属于同一 Android UID，必须在客体中检查实际属主和权限。
        // 系统脚本与父目录必须归 root，拒绝软链接及组/其他用户可写的条目。
        val guard = if (!system) "" else """
            for path in / /etc /etc/asl-autostart.d "${'$'}3"; do
                [[ ! -L "${'$'}path" && -O "${'$'}path" ]] || exit 126
                # 最小 BusyBox 镜像不一定有 stat。只检查 POSIX ls 固定的模式字段。
                mode=${'$'}(LC_ALL=C /bin/ls -ldn "${'$'}path") || exit 126
                [[ ${'$'}mode == ?????-??-?* ]] || exit 126
            done
        """.trimIndent()
        val script = """
            [[ ${'$'}EUID == ${identity.uid()} ]] || exit 126
            $guard
            [[ -f "${'$'}3" && -x "${'$'}3" && ! -L "${'$'}3" ]] || exit 126
            export HOME="${'$'}1" USER="${'$'}2" LOGNAME="${'$'}2"
            cd -- "${'$'}1" && exec /bin/sh "${'$'}3"
        """.trimIndent()
        for (file in files.sortedBy { it.name }) {
            // 托管 inode 的宿主表示可能是内部链接，类型和可执行位只在客体检查。
            if (!file.name.endsWith(".sh")) continue
            start((if (system) "system/" else "user/${identity.uid()}/") + file.name) {
                launch {
                    space.startCommandAs(identity, listOf("/usr/bin/bash", "--noprofile", "--norc",
                        "-c", script, "ng-service", home, user, dir + "/" + file.name), emptyMap())
                }
                ""
            }
        }
    }
}
