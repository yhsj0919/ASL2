package dev.asl.ng

import android.Manifest
import android.app.Activity
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.util.Log
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.GuestPackages
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import dev.asl.ng.runtime.SpaceAccounts

/** 仅独立验收包。扫描不执行桌面文件，依赖模拟不调用安装入口。 */
class DesktopTrialActivity : Activity() {
    @Suppress("DEPRECATION")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // 由系统在启动 Activity 前校验调用方的 DUMP 权限。清单漏配时拒绝工作。
        if (state != null || packageName != "dev.asl.ng.acceptance" ||
            packageManager.getActivityInfo(componentName, 0).permission != Manifest.permission.DUMP) return finish()
        val distro = intent.getStringExtra("distro") ?: return finish()
        val test = intent.getStringExtra("test") ?: "scan"
        if (distro !in setOf("ubuntu", "debian", "fedora") || test !in setOf("scan", "simulate", "prepare", "wayland", "x11", "stop", "clean", "check-packages", "reconnect", "add-kde", "plasma", "new-kde", "socket-check", "translations", "bench-tools", "bench-browser", "testufo", "bench-firefox", "testufo-firefox", "testufo-chrome"))
            return finish()
        Thread({
            try {
                if (test == "bench-tools" && distro == "ubuntu") {
                    // 已有空间只下载到全新临时目录。保留原软件源和已安装软件包集合。
                    val space = LinuxSpace(this, 51)
                    check(space.isReady)
                    PackageTransaction.transact(this, space, { if (it.startsWith("NG_BENCH=")) Log.i(TAG, it) }) {
                        run(listOf("/usr/bin/bash", "-ec", """
                            dir=$(mktemp -d /tmp/ngbench.XXXXXXXX)
                            echo "NG_BENCH=${'$'}dir"
                            cd "${'$'}dir"
                            chmod 755 .
                            apt-get -o Dir::Etc::sourcelist=/var/cache/asl-packages/ubuntu-arm64.sources \
                              -o Dir::Etc::sourceparts=/var/cache/asl-packages/parts \
                              -o Acquire::Retries=2 download glmark2-es2-wayland glmark2-data
                            for file in ./*.deb; do dpkg-deb -x "${'$'}file" .; done
                            test -x usr/bin/glmark2-es2-wayland
                        """.trimIndent()))
                    }
                    Log.i(TAG, "DONE bench-tools ${space.id()}")
                    return@Thread
                }
                if (test == "socket-check" && distro == "ubuntu") {
                    socketCheck(LinuxSpace(this, 51))
                    return@Thread
                }
                if (test !in setOf("scan", "simulate")) {
                    require(distro == "debian" || distro == "fedora")
                    desktopPair(test, distro)
                    return@Thread
                }
                val space = if (distro == "ubuntu") LinuxSpace(this, 51) else LinuxSpace.distribution(this, distro)
                check(space.isReady) { "Missing existing space ${space.id()}" }
                Log.i(TAG, "START $test ${space.id()}")
                if (test == "simulate") simulate(space, distro)
                scan(space, distro)
                Log.i(TAG, "PASS $test $distro")
            } catch (error: Exception) {
                Log.e(TAG, "FAIL $test $distro", error)
            } finally {
                runOnUiThread { finish() }
            }
        }, "ng-desktop-qa").start()
    }

    // 用发行版原生软件包提供两个独立的会话文件，不修改已有用户的桌面或默认设置。
    private fun desktopPair(test: String, distro: String) {
        val name = if (distro == "debian") "desktop-pair-trial" else "desktop-pair-trial-$distro"
        val record = getSharedPreferences(name, MODE_PRIVATE)
        val create = test == "prepare" || test == "new-kde"
        val slot = if (create) kotlin.random.Random.nextInt(10000000, 99999999) else record.getInt("slot", -1)
        require(slot in 10000000..99999999)
        val space = LinuxSpace.distribution(this, distro, slot)
        val path = filesDir.canonicalFile.toPath().resolve("ng-$distro-$slot")
        val marker = path.resolve(".desktop-pair-trial")
        check(space.guestPath("/").canonicalFile.toPath() == path)
        if (create) {
            check(!record.contains("slot") && Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
            val token = java.util.UUID.randomUUID().toString()
            space.prepare()
            Files.writeString(marker, token, StandardOpenOption.CREATE_NEW)
            check(record.edit().putInt("slot", slot).putString("token", token).commit())
        }
        check(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                && Files.readString(marker) == record.getString("token", null))
        val current = FusionWindowRegistry.active(this, withDesktop = true)
        val slotKey = FusionWindowRegistry.DESKTOP_SLOT
        if (test == "testufo" || test.startsWith("testufo-")) {
            // 只连接本轮空间的 KWin。用普通用户和 NG 原有的浏览器监督路径，
            // 固定测试网址，不导入个人资料，也不向浏览器传递关闭沙箱的参数。
            val window = checkNotNull(current[slotKey])
            // -1 表示启动时沿用空间所选用户，此时应重新读取账号，不能当成 root。
            val uid = checkNotNull(SpaceAccounts(space).selected()).uid()
            check(window.id == space.id() && uid > 0 && (window.uid == -1L || window.uid == uid))
            val choices = when (test) {
                "testufo-firefox" -> listOf("/usr/bin/firefox-esr", "/usr/bin/firefox")
                "testufo-chrome" -> listOf("/usr/bin/google-chrome-stable")
                else -> listOf("/usr/bin/chromium", "/usr/bin/chromium-browser")
            }
            val executable = choices.first { space.hasExecutable(it) }
            // 强制停止的旧 KWin 会留下 socket 节点。必须确认仍有监听者，
            // 不能按文件存在或时间排序推断哪个会话正在运行。
            val display = path.resolve("tmp").toFile().listFiles().orEmpty().single {
                it.name.matches(Regex("asl-kde[.][a-zA-Z0-9]{8}")) &&
                    Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    liveDisplay(it.toPath().resolve("wayland-0"))
            }
            // 复用正在运行的外层合成器目录，内层客户端仍只连接上面核实过的 KWin。
            check(current.size == 1)
            // 融合窗口刚关闭时其 socket 仍可能接受连接。只按桌面进程的
            // 内核对端身份选取，不能碰巧选中另一个空间或按修改时间猜测。
            val desktopPid = getSystemService(android.app.ActivityManager::class.java)
                .runningAppProcesses.orEmpty().single {
                    it.uid == android.os.Process.myUid() && it.processName == "$packageName:kde_desktop"
                }.pid
            val session = cacheDir.listFiles().orEmpty().single {
                it.name.startsWith("wl-") && Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    it.resolve("droiddeck-display-buffers").exists() &&
                    liveDisplay(it.toPath().resolve("wayland-0"), desktopPid)
            }
            Fusion(space).start(listOf(executable, "https://www.testufo.com/"), session,
                false, false, null, 240, uid) {
                mapOf("WAYLAND_DISPLAY" to "/tmp/${display.name}/wayland-0", "NG_SESSION_BIN" to "1",
                    "XDG_CURRENT_DESKTOP" to "KDE", "KDE_FULL_SESSION" to "true",
                    "KDE_SESSION_VERSION" to "6", "XDG_CONFIG_DIRS" to "/opt/asl-kde/defaults:/etc/xdg")
            }.use { child ->
                runOnUiThread { finish() }
                child.output().bufferedReader().useLines { lines -> lines.forEach { line ->
                    if ("error while loading" in line || "FATAL:" in line || "vkCreateInstance failed" in line ||
                        "GPU process exited" in line || "pcilib:" in line)
                        Log.w(TAG, line.take(240))
                } }
                Log.i(TAG, "testufo $distro ${child.await()}")
            }
            return
        }
        if (test == "reconnect") {
            val session = checkNotNull(current[slotKey])
            check(session.id == space.id())
            runOnUiThread { KdeDesktopActivity.reconnect(this, session) }
            return
        }
        if (test == "stop") {
            check(current[slotKey]?.id == space.id())
            KdeDesktopActivity.stop(this, space.id())
            return
        }
        check(slotKey !in current)
        if (test == "socket-check") {
            socketCheck(space)
        } else if (test == "clean") {
            space.delete()
            check(record.edit().clear().commit())
        } else if (test == "bench-browser" || test == "bench-firefox") {
            val browser = if (test == "bench-browser") "chromium"
                else if (distro == "fedora") "firefox" else "firefox-esr"
            PackageTransaction.transact(this, space, {}) {
                run(if (distro == "fedora") KdeInstallation.fedoraDesktopCommand("install", listOf(browser))
                    else listOf("/usr/bin/apt-get", "install", "-y", "--no-install-recommends", "--no-remove", browser))
            }
        } else if (test == "bench-tools") {
            // 仅对上面已校验标记的临时桌面补装原版测试工具和浏览器运行库。
            PackageTransaction.transact(this, space, {}) {
                run(if (distro == "fedora") KdeInstallation.fedoraDesktopCommand("install",
                    listOf("glmark2", "gtk3", "nss", "alsa-lib", "libXcomposite", "libXrandr", "cups-libs", "xdg-utils"))
                else listOf("/usr/bin/apt-get", "install", "-y", "--no-install-recommends", "--no-remove",
                    "glmark2-es2-wayland", "libgtk-3-0t64", "libnss3", "libasound2t64", "libcups2t64", "xdg-utils"))
            }
        } else if (test == "translations") {
            require(distro == "fedora")
            PackageTransaction.transact(this, space, {}) {
                run(KdeInstallation.fedoraDesktopCommand("reinstall",
                    listOf("plasma-desktop", "plasma-workspace", "plasma-systemsettings", "kwin")))
                check(space.guestPath("/usr/share/locale/zh_CN/LC_MESSAGES").list().orEmpty()
                    .any { it.startsWith("plasma") && it.endsWith(".mo") })
            }
        } else if (test == "check-packages") {
            simulate(space, distro)
        } else if (test == "add-kde" || test == "new-kde") {
            Log.i(TAG, "INSTALL ${space.id()}")
            if (create) SpaceAccounts(space).createAndSelect("ngdeskqa")
            KdeInstallation.install(this, space) { }
            check(scan(space, distro).any { it.plasma && !it.x11 })
        } else if (test == "prepare") {
            require(distro == "debian")
            Log.i(TAG, "SCRATCH ${space.id()}")
            PackageTransaction.transact(this, space, {}) {
                run(GuestPackages.serviceAccount("messagebus", "/nonexistent", "System Message Bus"))
                run(listOf("/usr/bin/apt-get", "update"))
                run(listOf("/usr/bin/apt-get", "install", "-y", "--no-install-recommends",
                    "dbus-daemon", "weston", "openbox", "xwayland", "xauth", "xkb-data", "python3-xdg", "fonts-dejavu-core"))
            }
            SpaceAccounts(space).createAndSelect("ngdeskqa")
            val sessions = scan(space, distro)
            check(sessions.any { !it.x11 } && sessions.any { it.x11 })
        } else {
            val session = scan(space, distro).first { it.x11 == (test == "x11") && it.plasma == (test == "plasma") }
            runOnUiThread { KdeDesktopActivity.open(this, space, android.widget.TextView(this), session) }
        }
        Log.i(TAG, "DONE $test ${space.id()}")
    }

    private fun liveDisplay(socket: java.nio.file.Path, owner: Int? = null): Boolean {
        if (!Files.exists(socket, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(socket)) return false
        return try {
            LocalSocket().use {
                it.connect(LocalSocketAddress(socket.toString(), LocalSocketAddress.Namespace.FILESYSTEM))
                owner == null || it.peerCredentials?.let { peer ->
                    peer.pid == owner && peer.uid == android.os.Process.myUid()
                } == true
            }
        } catch (_: IOException) {
            false
        }
    }

    // EIS 等程序先用 O_PATH 保留 socket，再交给另一个进程。短文件名和目录 FD
    // 需指向同一内核对象，不能因映射到宿主长路径而变成 ENOENT 或漏掉目录检查。
    private fun socketCheck(space: LinuxSpace) {
        check(space.isReady)
        val script = """
            import errno, os, select, socket, stat, tempfile
            with tempfile.TemporaryDirectory(dir='/tmp') as base:
                name = 'desktop-test-' + 'x' * 62
                path = base + '/' + name
                d = os.open(base, os.O_DIRECTORY | os.O_PATH)
                with socket.socket(socket.AF_UNIX) as server, socket.socket(socket.AF_UNIX) as client:
                    server.settimeout(2)
                    client.settimeout(2)
                    server.bind(path)
                    server.listen(1)
                    a = os.open(path, os.O_PATH | os.O_CLOEXEC)
                    b = os.open(name, os.O_PATH, dir_fd=d)
                    assert os.path.samestat(os.fstat(a), os.fstat(b))
                    assert stat.S_ISSOCK(os.fstat(a).st_mode)
                    try:
                        os.open(path, os.O_PATH | os.O_DIRECTORY)
                        raise AssertionError('socket is not a directory')
                    except OSError as err:
                        assert err.errno == errno.ENOTDIR, err
                    client.connect(path)
                    with server.accept()[0] as peer:
                        os.unlink(name, dir_fd=d)
                        assert not os.path.lexists(path)
                        assert stat.S_ISSOCK(os.fstat(a).st_mode)
                        client.sendall(b'ok')
                        assert peer.recv(2) == b'ok'
                    os.close(a)
                    os.close(b)
                fd = os.open('regular', os.O_CREAT | os.O_RDWR, 0o600, dir_fd=d)
                os.write(fd, b'abc')
                assert os.pread(fd, 3, 0) == b'abc'
                regular = os.open('regular', os.O_PATH, dir_fd=d)
                assert os.path.samestat(os.fstat(fd), os.fstat(regular))
                os.close(regular)
                os.close(fd)
                os.close(d)
            with socket.socket(socket.AF_NETLINK, socket.SOCK_RAW | socket.SOCK_NONBLOCK, 15) as monitor:
                monitor.bind((0,0))
                assert monitor.getsockname()[1] == 0
                poll = select.poll()
                poll.register(monitor, select.POLLIN)
                assert not poll.poll(100)
            print('pathfd+dirfd+unix+regular+uevent')
        """.trimIndent()
        space.startCommand(listOf("/usr/bin/python3", "-I", "-B", "-c", script), emptyMap()).use {
            it.input().close()
            val info = it.output().bufferedReader().readText().takeLast(450)
            check(it.await().succeeded() && info.contains("pathfd+dirfd+unix+regular+uevent")) { info }
            Log.i(TAG, "PASS socket-check ${space.id()} $info")
        }
    }

    private fun scan(space: LinuxSpace, distro: String): List<DesktopSessions.Session> {
        val sessions = DesktopSessions.installed(space)
        val programs = listOf("startplasma-wayland", "kwin_wayland", "plasmashell", "systemsettings",
            "kwriteconfig6", "python3", "dbus-run-session", "pipewire", "wireplumber", "Xwayland")
        val (present, missing) = programs.partition { space.hasExecutable("/usr/bin/$it") }
        Log.i(TAG, "$distro programs=$present missing=$missing")
        for (entry in sessions) {
            // .desktop 可包含用户自定义参数，只记录程序名与桌面标识。
            Log.i(TAG, "$distro session=${entry.id} name=${entry.title} desktop=${entry.desktop} " +
                "exec=${entry.argv.first()} plasma=${entry.plasma} x11=${entry.x11}")
        }
        Log.i(TAG, "$distro sessions=${sessions.size} kdeReady=${KdeInstallation.ready(space)}")
        return sessions
    }

    // 验收包直接读取正式安装器的静态清单，避免维护第二套不同步的包名。
    // Ubuntu 只向 APT 查询已装包和仓库依赖，不解包、不暂存安装器的定制 deb。
    private fun packageList(distro: String): List<String> {
        fun field(name: String) = KdeInstallation::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(KdeInstallation)
        val list = when (distro) {
            "debian", "fedora" -> field(distro) as List<*>
            "ubuntu" -> (field("desktop") as List<*>) +
                (field("bundled") as Map<*, *>).values.flatMap { it as List<*> }
            else -> error("Unsupported distro")
        }
        return list.map { it as String }.also { check(it.isNotEmpty()) }
    }

    private fun simulate(space: LinuxSpace, distro: String) {
        val packages = packageList(distro)
        Log.i(TAG, "$distro requested=${packages.size} packages=$packages")
        if (distro == "fedora") {
            // 即使用户在 dnf.conf 打开了自动确认，也只展示解算结果。
            solve(space, listOf("/usr/bin/dnf", "--setopt=assumeyes=False", "--assumeno",
                "--setopt=install_weak_deps=False", "install") + packages, dnf = true)
        } else {
            val apt = mutableListOf("/usr/bin/apt-get", "-o", "Acquire::Retries=2")
            // 已有 Ubuntu 空间优先使用 ASL 维护的来源副本，整个模拟不改写用户源。
            val cache = "/var/cache/asl-packages"
            if (distro == "ubuntu" && space.guestPath("$cache/ubuntu-arm64.sources").isFile) {
                apt += listOf("-o", "Dir::Etc::sourcelist=$cache/ubuntu-arm64.sources",
                    "-o", "Dir::Etc::sourceparts=$cache/parts")
            }
            if (distro == "debian" && space.guestPath("/var/lib/apt/lists").list().orEmpty()
                    .none { it.contains("_Packages") }) {
                solve(space, apt + listOf("update", "-o", "APT::Update::Error-Mode=any"))
            }
            solve(space, apt + listOf("-s", "--no-remove", "--no-install-recommends", "install") + packages)
        }
    }

    private fun solve(space: LinuxSpace, command: List<String>, dnf: Boolean = false) {
        val output = PackageOutput()
        var summary = false
        var declined = false
        val env = mapOf("LC_ALL" to "C", "DEBIAN_FRONTEND" to "noninteractive", "SYSTEMD_OFFLINE" to "1")
        GuestPackages.start(space, command, env).use { process ->
            process.input().close()
            process.output().bufferedReader().forEachLine { line ->
                output.add(line)
                val text = line.trim()
                if (text.startsWith("Transaction Summary", ignoreCase = true)) summary = true
                if (text.startsWith("Operation aborted by the user", ignoreCase = true)) declined = true
                if (summary || text.contains("newly installed") || text.startsWith("Nothing to do") ||
                    text.contains("but it is not installable") || text.contains("is to be installed") ||
                    text.startsWith("No match") || text.startsWith("E:")) Log.i(TAG, "${space.id()} $text")
            }
            val result = process.await()
            // DNF 的 --assumeno 可以返回 1。须同时看见解算摘要和拒绝确认，
            // 避免把找不到包、依赖冲突或网络错误误判成通过。
            val cancelled = dnf && summary && declined && result.kind() == GuestExecution.Kind.EXITED && result.code() == 1
            if (!result.succeeded() && !cancelled)
                throw IOException("Dependency check failed $result\n" + output.details(space.guestPath("/").absolutePath))
        }
    }

    private companion object {
        const val TAG = "NGDesktopTest"
    }
}
