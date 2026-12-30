package dev.asl.ng.runtime

/** NG 不充当宿主 PID 1。仅托管空间管理员选中的服务，启用状态仍由客体链接决定。 */
internal class InitServices(private val space: LinuxSpace, private val manager: SpaceServices) {
    private val root = LinuxSpace.Identity(0, 0)
    private val accounts by lazy { SpaceAccounts(space).ordinary() }
    private data class UnitSpec(
        val name: String, val user: String, val start: List<List<String>>, val stop: List<List<String>>,
        val after: List<String>, val required: List<String>, val before: List<String>,
        val once: Boolean, val remain: Boolean, val cwd: String = "/",
        val restart: String = "no", val delay: Long = 100, val limit: Int = 5, val interval: Long = 10000,
        val pre: List<List<String>> = emptyList(), val post: List<List<String>> = emptyList()
    )

    // 混有静态程序或其他 ABI 时不能只看 ELF 魔数。核对 ELF64 小端 ARM64 的 PT_INTERP。
    private fun muslExecutable(path: String): Boolean {
        val file = space.guestPath(path)
        if (!file.isFile) return false
        java.io.RandomAccessFile(file, "r").use { f ->
            if (f.length() < 64 || f.readInt() != 0x7f454c46 || f.readByte().toInt() != 2 ||
                f.readByte().toInt() != 1) return false
            f.seek(18)
            if (f.readUnsignedShort() != 0xb700) return false
            f.seek(32)
            val offset = java.lang.Long.reverseBytes(f.readLong())
            f.seek(54)
            if (f.readUnsignedShort() != 0x3800) return false
            val count = java.lang.Short.reverseBytes(f.readShort()).toInt()
            if (count !in 1..512 || offset !in 0..(f.length()-56L*count)) return false
            repeat(count) { i ->
                f.seek(offset + i*56L)
                if (f.readInt() == 0x03000000) {
                    f.skipBytes(4)
                    val pos = java.lang.Long.reverseBytes(f.readLong())
                    f.skipBytes(16)
                    val size = java.lang.Long.reverseBytes(f.readLong())
                    val loader = "/lib/ld-musl-aarch64.so.1\u0000".toByteArray()
                    if (size != loader.size.toLong() || pos !in 0..(f.length()-size)) return false
                    f.seek(pos)
                    val bytes = ByteArray(loader.size)
                    f.readFully(bytes)
                    return bytes.contentEquals(loader)
                }
            }
            return false
        }
    }

    private fun runAs(user: String, cwd: String, argv: List<String>, service: Boolean = false, port: Int? = null): GuestExecution.Command {
        val account = if (user == "root" || user == "0") null else
            accounts.firstOrNull { it.name() == user || it.uid().toString() == user } ?: error("未知服务用户 $user")
        val id = account?.let { LinuxSpace.Identity(it.uid(), it.gid(), it.groups()) } ?: root
        if (service && account == null && MuslBridge.required(space.guestPath("/").toPath()) &&
            argv.first().startsWith("/") && muslExecutable(argv.first())) return space.startMuslService(argv, null, cwd, port)
        val shell = """
            [[ ${'$'}EUID == ${id.uid()} ]] || exit 126
            export HOME="${'$'}1" USER="${'$'}2" LOGNAME="${'$'}2"
            cd -- "${'$'}3" || exit 125
            shift 3
            exec "${'$'}@"
        """.trimIndent()
        return space.startCommandAs(id, listOf("/usr/bin/bash", "--noprofile", "--norc", "-c",
            shell, "ng-init", account?.home() ?: "/root", account?.name() ?: "root", cwd) + argv, buildMap {
            if (service) put("NG_SESSION_SERVICE","1")
            if (port != null) put("NG_SESSION_LISTEN", port.toString())
        })
    }

    // 短命令排空输出并限制等待，避免失效的停止钩子卡住整个空间。
    private fun sync(user: String, cwd: String, argv: List<String>): String {
        return capture(runAs(user, cwd, argv))
    }

    private fun capture(process: GuestExecution.Command): String {
        process.use { cmd ->
            cmd.input().close()
            val output = java.io.ByteArrayOutputStream()
            val reader = kotlin.concurrent.thread(name = "ng-init-read") {
                try {
                    val buf = ByteArray(4096)
                    val input = cmd.output()
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (output.size() <= 65536) output.write(buf, 0, n)
                    }
                } catch (_: java.io.IOException) { }
            }
            val end = android.os.SystemClock.elapsedRealtime() + 15000
            while (cmd.isAlive && android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(20)
            check(!cmd.isAlive) { "服务命令超时" }
            val result = cmd.await()
            reader.join(1000)
            check(result.succeeded() && !reader.isAlive && output.size() <= 65536) { "服务命令失败 $result" }
            return output.toString("UTF-8")
        }
    }

    // 在客体内校验实际属主、权限和启用链接，避免通过宿主 UID 推断客体权限。
    private fun read(path: String, link: String = ""): String {
        val check = """
            set -e
            [[ -f "${'$'}1" && ! -L "${'$'}1" ]] || exit 126
            target=${'$'}1
            while :; do
                [[ -O "${'$'}target" && ! -L "${'$'}target" ]] || exit 126
                mode=${'$'}(LC_ALL=C /bin/ls -ldn "${'$'}target")
                [[ ${'$'}mode == ?????-??-?* ]] || exit 126
                [[ ${'$'}target == / ]] && break
                target=${'$'}{target%/*}
                [[ -n ${'$'}target ]] || target=/
            done
            [[ -z "${'$'}2" || ( -L "${'$'}2" && "${'$'}2" -ef "${'$'}1" ) ]] || exit 125
            cat "${'$'}1"
        """.trimIndent()
        return capture(space.startCommandAs(root, listOf("/usr/bin/bash", "--noprofile", "--norc",
            "-c", check, "ng-read", path, link), emptyMap()))
    }

    // 只实现无展开的 argv 子集。不能将 ExecStart 作为 shell 程序执行。
    private fun words(value: String): List<String> {
        val out = mutableListOf<String>()
        val part = StringBuilder()
        var quote: Char? = null
        var token = false
        for (c in value) {
            require(c != '\\' && c != '%' && c != '$') { "不支持 unit 展开或转义" }
            when {
                quote != null -> if (quote == c) quote = null else part.append(c)
                c == '"' || c == '\'' -> { quote = c; token = true }
                c.isWhitespace() -> if (token) { out.add(part.toString()); part.clear(); token = false }
                else -> { part.append(c); token = true }
            }
        }
        require(quote == null)
        if (token) out.add(part.toString())
        return out
    }

    private fun unit(name: String, text: String): UnitSpec {
        val options = mutableMapOf<String, MutableList<String>>()
        var section = ""
        for (line in text.lines().map { it.trim() }) {
            if (line.isEmpty() || line.startsWith('#') || line.startsWith(';')) continue
            if (line.startsWith('[')) { section = line; continue }
            if (section == "[Install]") continue
            val key = line.substringBefore('=').trim()
            val value = line.substringAfter('=').trim()
            val allowed = when (section) {
                "[Unit]" -> listOf("StartLimitIntervalSec","StartLimitBurst","After","Before","Requires","Wants","Description","Documentation")
                "[Service]" -> listOf("Restart","RestartSec","Type","User","WorkingDirectory","ExecStart","ExecStop","ExecStartPre","ExecStartPost","RemainAfterExit")
                else -> emptyList()
            }
            require(key in allowed && '=' in line) { "$name 不支持 $key" }
            if (value.isEmpty()) options.remove(key) else options.getOrPut(key) { mutableListOf() }.add(value)
        }
        fun last(k: String) = options[k]?.lastOrNull()
        fun cmds(k: String) = options[k].orEmpty().map { words(it).also { a -> require(a.first().startsWith('/')) } }
        fun deps(k: String) = options[k].orEmpty().flatMap(::words)
        val type = last("Type") ?: "simple"
        val start = cmds("ExecStart")
        require(type in listOf("simple","exec","oneshot") && start.isNotEmpty() && (type == "oneshot" || start.size == 1))
        val restart = last("Restart") ?: "no"
        require(restart in listOf("no","always","on-success","on-failure","on-abnormal","on-abort"))
        require(type != "oneshot" || restart == "no")
        return UnitSpec(name, last("User") ?: "root", start, cmds("ExecStop"), deps("After"),
            deps("Requires"), deps("Before"), type == "oneshot", last("RemainAfterExit") in listOf("yes","true","1"),
            last("WorkingDirectory") ?: "/", restart, millis(last("RestartSec") ?: "100ms"),
            (last("StartLimitBurst") ?: "5").toInt(), millis(last("StartLimitIntervalSec") ?: "10s"), cmds("ExecStartPre"), cmds("ExecStartPost"))
    }

    // 精简镜像没有 openrc-run 时，读取同一份管理员脚本的依赖与前台命令。
    // 不启动独立守护进程或宿主 init。自定义 start/stop 作为同步动作执行。
    private fun openrc(name: String, source: String): UnitSpec {
        require(source.startsWith("#!/sbin/openrc-run"))
        val base = """
            RC_SVCNAME=${'$'}1
            export RC_SVCNAME
            need() { echo "need ${'$'}*"; }
            use() { echo "use ${'$'}*"; }
            after() { echo "after ${'$'}*"; }
            before() { echo "before ${'$'}*"; }
            ebegin() { :; }
            eend() { return "${'$'}1"; }
            $source
        """.trimIndent() + "\n"
        fun script(body: String) = listOf("/bin/sh", "-c", base + body, "ng-openrc", name)
        val fields = sync("root", "/", script("""
            if command -v depend >/dev/null; then depend || exit 1; fi
            if command -v start >/dev/null; then echo custom; fi
            if command -v stop >/dev/null; then echo halt; fi
            echo "cmd ${'$'}command"
            echo "args ${'$'}command_args"
            echo "user ${'$'}command_user"
            echo "supervisor ${'$'}supervisor"
            echo "delay ${'$'}respawn_delay"
            echo "limit ${'$'}respawn_max"
            echo "period ${'$'}respawn_period"
            echo "dir ${'$'}directory"
        """)).lines()
        fun entries(k: String) = fields.filter { it.startsWith("$k ") }.map { it.substringAfter(' ').trim() }
        fun deps(k: String) = entries(k).flatMap(::words)
        val custom = "custom" in fields
        val cmd = entries("cmd").single()
        val user = entries("user").single().ifBlank { "root" }
        require(!custom || user == "root")
        require(custom || cmd.startsWith('/'))
        return UnitSpec(name, user, listOf(if (custom) script("start") else listOf(cmd) + deps("args")),
            if ("halt" in fields) listOf(script("stop")) else emptyList(),
            deps("after") + deps("use") + deps("need"), deps("need"), deps("before"),
            custom, custom, entries("dir").single().ifBlank { "/" },
            if (!custom && entries("supervisor").single() == "supervise-daemon") "always" else "no",
            millis(entries("delay").single().ifBlank { "1" }),
            entries("limit").single().ifBlank { "5" }.toInt(),
            millis(entries("period").single().ifBlank { "10" }))
    }

    private fun millis(raw: String): Long {
        val m = Regex("([0-9]+(?:[.][0-9]+)?)(ms|s|sec|min|h)?").matchEntire(raw.trim())
            ?: error("不支持的时间格式 $raw")
        return (m.groupValues[1].toDouble() * when(m.groupValues[2]) {
            "ms" -> 1; "min" -> 60000; "h" -> 3600000; else -> 1000
        }).toLong()
    }

    private fun unitPath(name: String) = listOf("/etc/systemd/system","/usr/lib/systemd/system","/lib/systemd/system")
        .map { "$it/$name" }.firstOrNull { space.guestPath(it).isFile } ?: error("找不到 $name")

    // 只实现单调计时和 Accept=no 的单个本机监听。禁止将省略地址的端口意外暴露在局域网。
    private fun activate(name: String, socket: Boolean, link: String): String? {
        val section = if (socket) "[Socket]" else "[Timer]"
        val options = mutableMapOf<String,String>()
        var inSection = false
        for (line in read(unitPath(name), link).lines().map { it.trim() }) {
            if (line.startsWith("[")) { inSection = line == section; continue }
            if (!inSection || line.isBlank() || line.startsWith("#") || line.startsWith(";")) continue
            val key = line.substringBefore('=').trim()
            require(key !in options && '=' in line)
            options[key] = line.substringAfter('=').trim()
        }
        val target = options.remove(if(socket) "Service" else "Unit") ?: name.substringBeforeLast('.') + ".service"
        require(target.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.@-]*[.]service")))
        val item = unit(target, read(unitPath(target)))
        require(item.required.isEmpty())
        val key = "init/$target"
        if (key in manager.active.value) return null
        if (socket) {
            require(options.remove("Accept") in listOf(null,"no","false","0"))
            val address = options.remove("ListenStream") ?: error("缺少 ListenStream")
            require(address.startsWith("127.0.0.1:") && options.isEmpty())
            val port = address.substringAfter(':').toInt()
            require(port in 1024..65535 && !item.once && item.pre.isEmpty() && item.post.isEmpty() && item.stop.isEmpty())
            manager.start(key) { supervise(item, port); "" }
        } else {
            val repeat = options.remove("OnUnitActiveSec")?.let(::millis)
            val initial = options.remove("OnActiveSec")?.let(::millis) ?: repeat ?: error("缺少计时起点")
            require(options.isEmpty() && item.once && !item.remain && (repeat == null || repeat >= 100))
            manager.start(key) {
                fun tick() {
                    val start = android.os.SystemClock.elapsedRealtime()
                    (item.pre + item.start + item.post + item.stop).forEach { sync(item.user, item.cwd, it) }
                    if (repeat != null) later((repeat - (android.os.SystemClock.elapsedRealtime()-start)).coerceAtLeast(1), ::tick)
                }
                later(initial, ::tick)
                ""
            }
        }
        return key
    }

    private fun SpaceServices.Group.supervise(item: UnitSpec, port: Int? = null) {
        val starts = ArrayDeque<Long>()
        fun spawn() {
            val now = android.os.SystemClock.elapsedRealtime()
            while (starts.isNotEmpty() && now-starts.first() >= item.interval) starts.removeFirst()
            if (item.limit > 0 && item.interval > 0) {
                check(starts.size < item.limit) { "服务重启过于频繁" }
                starts.addLast(now)
            }
            item.pre.forEach { sync(item.user,item.cwd,it) }
            val cmd = launch { runAs(item.user, item.cwd, item.start.single(), true, port) }
            Thread.sleep(100)
            if (item.restart == "no") check(cmd.isAlive) { "${item.name} 启动后提前退出" }
            if (cmd.isAlive) item.post.forEach { sync(item.user,item.cwd,it) }
        }
        onExit = { outcome ->
            val signal = outcome.kind() == GuestExecution.Kind.SIGNALED
            val clean = outcome.succeeded() || (signal && outcome.code() in listOf(1,2,13,15))
            val retry = when (item.restart) {
                "always" -> true
                "on-success" -> clean
                "on-failure" -> !clean
                "on-abnormal", "on-abort" -> signal && !clean
                else -> false
            }
            if (retry) later(item.delay, ::spawn)
            retry
        }
        spawn()
    }

    fun boot() {
        // 显式选择可托管服务。不能让导入镜像中所有已启用的硬件服务在安卓自动运行。
        val config = "/etc/asl-services.list"
        if (!space.guestPath("/etc").resolve("asl-services.list").exists()) return
        val names = read(config).lineSequence().map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }.distinct().toList()
        val triggers = mutableListOf<Triple<String,Boolean,String>>()
        val specs = linkedMapOf<String, UnitSpec>()
        for (name in names) {
            require(name.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.@-]*")))
            if (name.endsWith(".timer") || name.endsWith(".socket")) {
                val socket = name.endsWith(".socket")
                val target = if (socket) "sockets" else "timers"
                val link = "/etc/systemd/system/$target.target.wants/$name"
                if (java.nio.file.Files.isSymbolicLink(space.guestPath("/etc").resolve(link.removePrefix("/etc/")).toPath()))
                    triggers.add(Triple(name, socket, link))
            } else if (name.endsWith(".service")) {
                val link = "/etc/systemd/system/multi-user.target.wants/$name"
                if (!java.nio.file.Files.isSymbolicLink(space.guestPath("/etc").resolve(link.removePrefix("/etc/")).toPath())) continue
                val path = listOf("/etc/systemd/system","/usr/lib/systemd/system","/lib/systemd/system")
                    .map { "$it/$name" }.firstOrNull { space.guestPath(it).isFile } ?: continue
                specs[name] = unit(name, read(path, link))
            } else {
                val link = "/etc/runlevels/default/$name"
                if (!java.nio.file.Files.isSymbolicLink(space.guestPath("/etc").resolve(link.removePrefix("/etc/")).toPath())) continue
                specs[name] = openrc(name, read("/etc/init.d/$name", link))
            }
        }
        val pending = specs.values.toMutableList()
        val sorted = mutableListOf<UnitSpec>()
        while (pending.isNotEmpty()) {
            val next = pending.firstOrNull { item ->
                pending.none { it.name in item.after || item.name in it.before }
            } ?: error("服务依赖循环")
            require(next.required.all { it in specs }) { "${next.name} 缺少依赖" }
            sorted.add(next)
            pending.remove(next)
        }
        val created = mutableListOf<String>()
        try {
            for (item in sorted) {
                val key = "init/" + item.name
                if (key in manager.active.value) continue
                fun call(cmd: List<String>) { sync(item.user, item.cwd, cmd) }
                if (item.once && !item.remain) {
                    item.pre.forEach(::call)
                    item.start.forEach(::call)
                    item.post.forEach(::call)
                    continue
                }
                manager.start(key) {
                    if (item.once) (item.pre + item.start + item.post).forEach(::call)
                    else supervise(item)
                    onStop = { item.stop.forEach(::call) }
                    ""
                }
                created.add(key)
            }
            for ((name,socket,link) in triggers) activate(name,socket,link)?.let { created.add(it) }
        } catch (e: Exception) {
            created.asReversed().forEach { manager.stop(it) }
            throw e
        }
    }
}
