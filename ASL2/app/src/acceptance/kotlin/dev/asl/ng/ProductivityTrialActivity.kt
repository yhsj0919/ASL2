package dev.asl.ng

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.UUID

/** 只编入独立包。分轮安装与跑分，不接受外部传入的路径、空间号或 shell 命令。 */
class ProductivityTrialActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("productivity-qa", MODE_PRIVATE) }
    private val tag = "NGDevQA"

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null || packageName != "dev.asl.ng.acceptance") return finish()
        val action = intent.getStringExtra("test") ?: return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread({
            try {
                synchronized(ProductivityTrialActivity::class.java) { runTrial(action) }
                Log.i(tag, "DONE $action")
            } catch (e: Exception) { Log.e(tag, "FAIL $action", e) }
            finally { runOnUiThread { finish() } }
        }, "ng-dev-qa").start()
    }

    private fun runTrial(action: String) {
        val id = prefs.getInt("space", 0)
        val number = if (id == 0) kotlin.random.Random.nextInt(10000000, 99999999) else id
        check(number in 10000000..99999999)
        val space = LinuxSpace(this, number)
        val root = filesDir.toPath().resolve("ubuntu-root-$number")
        check(root.toFile().canonicalFile == space.guestPath("/").canonicalFile)
        val marker = root.resolve(".qa-productivity")
        val accounts = SpaceAccounts(space)
        if (id == 0) {
            check(action == "prepare" && Files.notExists(root, LinkOption.NOFOLLOW_LINKS))
            space.prepare()
            val token = UUID.randomUUID().toString()
            Files.writeString(marker, token, java.nio.file.StandardOpenOption.CREATE_NEW)
            check(prefs.edit().putInt("space", number).putString("token", token).commit())
        }
        check(Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) &&
                Files.readString(marker) == prefs.getString("token", null))
        check(FusionWindowRegistry.active(this).values.none { it == null || it.space == number })
        Log.i(tag, "$number $action")
        if (action == "cleanup") {
            // 桌面占用独立槽位。只检查融合窗口会在 KWin 仍运行时删掉测试空间。
            val active = FusionWindowRegistry.active(this, withDesktop = true)
            check(active.values.none { it == null || it.id == space.id() })
            space.delete()
            check(prefs.edit().clear().commit())
            return
        }
        space.prepare()
        if (action == "prepare") AptSources(this, space).select(UbuntuMirror.TUNA)
        var last = 0L
        val progress = java.util.function.Consumer<String> { line ->
            val now = android.os.SystemClock.elapsedRealtime()
            if (now > last + 10000 || line.startsWith("E:") || line.contains("error:")) {
                Log.i(tag, line.take(220))
                last = now
            }
        }
        if (action == "prepare") {
            SpaceInitialization.apply(this, space, progress)
            if (accounts.selected() == null) accounts.createAndSelect("ngdev", UUID.randomUUID().toString() + "aA!", true)
            return
        }
        val user = checkNotNull(accounts.selected())
        check(user.name() == "ngdev" && user.uid() != 0L)
        if (action == "isolation-qa") {
            check(FusionWindowRegistry.active(this, withDesktop = true).isEmpty())
            ScopedIsolationTrial.run(this, space, LinuxSpace.Identity(user.uid(), user.gid()))
            return
        }
        // 仅使用上方凭随机目录与令牌匹配的临时 Ubuntu。桌面沿用看板安装与启动路径，
        // 防止验收脚本另配图形环境，掩盖实际驱动探测或桌面会话中的问题。
        if (action in setOf("add-kde", "plasma", "stop-kde", "add-chrome")) {
            val windows = FusionWindowRegistry.active(this, withDesktop = true)
            if (action == "stop-kde") {
                val desktop = checkNotNull(windows[FusionWindowRegistry.DESKTOP_SLOT])
                check(desktop.id == space.id() && (desktop.uid == -1L || desktop.uid == user.uid()))
                KdeDesktopActivity.stop(this, space.id())
                return
            }
            check(windows.isEmpty()) { "请先结束独立包中的图形会话" }
            if (action == "add-chrome") {
                // 固定原版 google-chrome-stable 158.0.8127.107-1 arm64，安装不启动浏览器，
                // 不写入首启资料、授权或默认浏览器选择。
                val target = copyPayload(space, "chrome158.deb" to
                    "5219b93ae567c8ccc4e80626d1c5f959147222caee961b8efa6bd2f60f1b9fa5")
                UbuntuPackages.transact(this, space, progress) {
                    refresh()
                    installLocal(target)
                    run(listOf("/usr/bin/test", "-x", "/usr/bin/google-chrome-stable"))
                }
                return
            }
            if (action == "add-kde") KdeInstallation.install(this, space, progress)
            check(KdeInstallation.ready(space))
            val session = DesktopSessions.installed(space).first { it.standardPlasma }
            Log.i(tag, "KDE ready ${space.id()} ${session.id}")
            if (action == "plasma") runOnUiThread {
                val status = android.widget.TextView(this)
                KdeDesktopActivity.open(this, space, status, session)
                if (status.text.isNotEmpty()) Log.e(tag, "FAIL plasma ${status.text}")
            }
            return
        }
        if (action == "caps") {
            val directory = Files.createTempDirectory(space.guestPath("/tmp").toPath(), "ng-capcheck-")
            val probe = directory.resolve("probe")
            try {
                assets.open("guest-namespace-test").use { Files.copy(it, probe) }
                check(directory.toFile().setExecutable(true, false))
                check(probe.toFile().setExecutable(true, false) && probe.toFile().setReadable(true, false))
                space.startCommandAs(LinuxSpace.Identity(user.uid(), user.gid()),
                    listOf("/tmp/" + directory.fileName + "/probe"), mapOf("LC_ALL" to "C"),
                    GuestExecution.Isolation.SCOPED_CHILDREN).use { task ->
                    task.input().close()
                    val lines = task.output().bufferedReader().readLines()
                    lines.forEach { Log.i(tag, it.take(228)) }
                    val result = task.await()
                    check(result.succeeded() && lines.any { "guest_caps=ok host_caps=zero regain=denied" in it }) { "$result" }
                }
            } finally {
                Files.deleteIfExists(probe)
                Files.deleteIfExists(directory)
            }
            return
        }
        if (action == "tree") {
            // 桌面进程使用受管子域，每次调整能力查询都复查降权和宿主权限边界。
            val checks = dev.asl.ng.runtime.IsolationProbe.tree(space)
            check(checks.any { it.feature() == "guest_libc" && it.result() == "verified" })
            Log.i(tag, "PASS guest_libc " + checks.joinToString { it.feature() })
            return
        }
        // 直接走普通应用的图形启动链。使用随调试包携带的 Linux 测试程序，
        // 等待真实 GPU 栅栏并逐字核对回读数据，不能只看系统上报的 GPU 名称。
        if (action == "vktransfer") {
            check(FusionWindowRegistry.active(this).isEmpty())
            val probe = space.guestPath("/tmp/ng-vulkan-transfer")
            val data = assets.open("ng-vulkan-transfer").use { it.readBytes() }
            if (!probe.exists()) {
                Files.write(probe.toPath(), data, java.nio.file.StandardOpenOption.CREATE_NEW)
                check(probe.setReadable(true, false) && probe.setExecutable(true, false))
            }
            check(Files.isRegularFile(probe.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                probe.length() == data.size.toLong() && probe.readBytes().contentEquals(data))
            runOnUiThread {
                startActivity(Intent(this, FusionActivity::class.java)
                    .putExtra("space", number).putExtra("accountUid", user.uid())
                    .putExtra("args", arrayOf("/tmp/ng-vulkan-transfer"))
                    .putExtra("title", "Vulkan 传输验证").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        val small = action in setOf("bench800", "benchfree", "benchoff", "hudcheck")
        val offline = action in setOf("benchoff", "offhd", "offuhd")
        val uhd = action == "bench4k" || action == "offuhd"
        if (small || offline || action in setOf("benchmark", "bench4k", "nativebench", "shortbench", "fullbench", "reuse", "loopbench")) {
            check(FusionWindowRegistry.active(this).isEmpty())
            // 对齐同一套场景，分别检查全尺寸、窗口缩放和上下文销毁产生的内存。
            // 短运行只用于定位，绝不将其总分作为默认套件的得分。
            val args = mutableListOf<String>()
            // 仅限独立包的受控对比，mailbox 仍遵循交换链释放栅栏，绝不改动用户渲染设置。
            if (action == "benchfree") args += listOf("/usr/bin/env",
                "MESA_VK_WSI_PRESENT_MODE=mailbox", "vblank_mode=0")
            args += listOf("/usr/bin/glmark2-es2-wayland", "--size", when {
                small -> "800x600"
                uhd -> "3840x2160"
                else -> "1920x1080"
            })
            if (offline) args += "--off-screen"
            when (action) {
                "hudcheck" -> args += listOf("-b", "build:use-vbo=true:duration=30")
                "fullbench" -> args += listOf("--fullscreen", "-b", "build:use-vbo=true:duration=25")
                "reuse" -> args += "--reuse-context"
                "shortbench" -> args += listOf("-b", "conditionals:vertex-steps=5:fragment-steps=0",
                    "-b", "function:fragment-steps=5:fragment-complexity=low")
                "loopbench" -> repeat(12) { args += listOf("-b", "build:use-vbo=true:duration=2.0") }
            }
            runOnUiThread {
                startActivity(Intent(this, FusionActivity::class.java)
                    .putExtra("space", number).putExtra("accountUid", user.uid())
                    .putExtra("qaBenchmarkOutput", small || offline || action == "benchmark" || uhd)
                    .putExtra("qaBenchmark800", small)
                    .putExtra("qaBenchmark4k", uhd)
                    .putExtra("qaHud", action == "hudcheck" || action == "shortbench" || action == "loopbench")
                    .putExtra("args", args.toTypedArray())
                    .putExtra("title", "glmark2 ES 2.0").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        val gui = action.removePrefix("launch")
        // 只允许启动本轮普通用户从 Flutter 模板编译的固定产物，不能作为 deb 安装。
        val exec = if (action == "launchflutter") "/home/ngdev/ng_demo/build/linux/arm64/release/bundle/ng_demo"
            else if (action == "launchchrome") "/usr/bin/google-chrome-stable"
            else applications[gui]
        val archive = gui == "vscode" || gui == "idea" || gui == "navicat"
        if (exec != null) {
            if (action.startsWith("launch")) {
                check(FusionWindowRegistry.active(this).isEmpty())
                runOnUiThread {
                    startActivity(Intent(this, FusionActivity::class.java)
                        .putExtra("space", number).putExtra("accountUid", user.uid())
                        // 实测 Flutter 计数器空闲时 mtrack 仍占数百 MiB。用相同
                        // 二进制对照 1080p，区分分辨率开销和随点击累积的内存，
                        // 不改应用代码或用户保存的渲染分辨率。
                        .putExtra("qaBenchmarkOutput", gui == "flutter" && intent.getBooleanExtra("qa1080", false))
                        .putExtra("qaIntegerScale", gui == "flutter" && intent.getBooleanExtra("qa200", false))
                        .putExtra("args", if (gui == "idea") arrayOf("/usr/bin/env",
                            "JAVA_TOOL_OPTIONS=-Dawt.toolkit.name=WLToolkit", exec)
                            else if (gui == "dbeaver") arrayOf("/usr/bin/env", "NO_AT_BRIDGE=1", exec)
                            else arrayOf(exec))
                        // 优先使用应用目录识别出的 Wayland 运行时。保留独立的
                        // X11 对照入口，不更改程序参数、桌面文件或沙箱开关。
                        .putExtra("x11", gui == "navicat" || gui == "wechat" ||
                            intent.getBooleanExtra("testX11", false))
                        .putExtra("title", gui).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                return
            } else if (!archive) {
                val target = copyPayload(space, packages.getValue(action))
                UbuntuPackages.transact(this, space, progress) {
                    refresh()
                    installLocal(target)
                    run(listOf("/usr/bin/test", "-x", exec))
                }
                return
            }
        }
        val creative = action == "writer" || action == "blender"
        val cli = action == "codex" || action == "claude"
        // 测试包仅在自己的临时空间运行，白名单中没有启动命令和文件路径输入框。
        // 先验证原版包的系统依赖，再测试 GUI。失败时仍允许单独复测另一项。
        val sets = linkedMapOf(
            "base" to "gcc g++ libc6-dev make python3 git file zip",
            "graphics" to "glmark2-es2-wayland",
            "desktop" to "libegl1 libgles2 libgl1 gir1.2-atspi-2.0 squashfs-tools",
            "node" to "nodejs",
            "java" to "default-jdk-headless",
            "rust" to "rustc cargo",
            "go" to "golang-go"
        )
        if (action == "krita") sets[action] = "krita python3-pil"
        if (action == "flutterdeps") sets[action] = "clang cmake ninja-build pkg-config libgtk-3-dev time"
        if (creative) sets[action] = if (action == "blender") "blender"
            else "libreoffice-writer-nogui poppler-utils"
        val failures = mutableListOf<String>()
        if (action == "all" || action in sets) {
            UbuntuPackages.transact(this, space, progress) {
                refresh()
                for ((name, packages) in sets) {
                    if (action != "all" && action != name) continue
                    Log.i(tag, "install $name")
                    try {
                        install(packages.split(' '))
                        Log.i(tag, "installed $name")
                    } catch (error: java.io.IOException) {
                        Log.e(tag, "install $name failed", error)
                        failures.add(name)
                    }
                }
            }

        } else check(cli || archive || action in listOf("verify", "pipeline", "flutter", "widget", "flutterlinux", "flutterclean"))
        if (cli || archive) copyPayload(space, packages.getValue(action))
        if (action == "flutter") {
            copyPayload(space, "flutter-source.tar" to "b3ab0bc64a432d971c5278b3a6bc6d1ba10bc15ac1c4d494744085dba8a90884")
            copyPayload(space, "dart-sdk-linux-arm64.zip" to "fae969baffbfe18c17efcb5124f3668baa886db19a80851a51f1fdb20074649a")
        }
        if (action == "desktop" || action == "flutterdeps") {
            check(failures.isEmpty())
            return
        }
        val program = when {
            action == "krita" -> "qa-krita.sh"
            archive -> "qa-archive.sh"
            creative -> "qa-creative.sh"
            cli -> "qa-developer-tools.sh"
            else -> "qa-development.sh"
        }
        val script = assets.open(program).bufferedReader().use { it.readText() }.replace("\r", "")
        if (action == "verify") {
            val terminal = dev.asl.ng.runtime.GuestAudio.terminal(space, "unix:" + File(cacheDir, "qa-socket").path)
            check(terminal.environment().toList().containsAll(listOf("NG_UID=${user.uid()}", "HOME=${user.home()}",
                "PULSE_SERVER=unix:/run/ng-audio.sock")))
            Log.i(tag, "PASS audio endpoint / uid / home")
        }
        val login = accounts.launch()
        val args = login.arguments().dropLast(1) + listOf("-c", script, program, action)
        GuestExecution.start(this, LinuxSpace.Launch(login.executable(), login.cwd(), args.toTypedArray(), login.environment())).use { task ->
            task.input().close()
            task.output().bufferedReader().forEachLine { Log.i(tag, it.take(380)) }
            val result = task.await()
            check(result.succeeded() && failures.isEmpty()) { "$result failed=$failures" }
        }
    }

    // 文件名和 SHA256 固定在独立包内，拒绝 Intent 中传入任意安装包。
    private val packages = mapOf(
        "dbeaver" to ("dbeaver.deb" to "4366439037b2fe1f98db4f8f61ba92ca29cb421fa8bfb06038c1d3a515129ae8"),
        "navicat" to ("navicat.AppImage" to "2795829ecd3c98c88d8d03c348affbfcaf3cddde88f16f6f52004600a586718c"),
        "qq" to ("qq.deb" to "d523b00a52fb8cc81cf40700943fa51dd57b925c2210fda80de5ebdfa364d167"),
        "vscode" to ("vscode-1.151.1-linux-arm64.tar.gz" to "29b3a13fb1e730602330c96406a97a3afb57f95c9ec5d20e9fb59acd4b639404"),
        "idea" to ("idea-2026.3.2-aarch64.tar.gz" to "4ab466d8a656d77098e6148545f70e03a62794df356512003b03b73d8620d6a4"),
        "codex" to ("codex-0.180.0-linux-arm64.tgz" to "c023b0091a4ecbd300f3dccdda38c65b325149569afd3b23878a151ee6372c12"),
        "claude" to ("claude-code-linux-arm64-2.1.358.tgz" to "481284aeba50821b2ba3dbd10a9e94e348f85ccc3133b9b8b50ac80123693844"),
        "wechat" to ("wechat.deb" to "b9ee12ba417ff68840d57020ef7014abb23c7b4f4c00ce807672b100c90bc853"),
        "cursor" to ("cursor.deb" to "4a941f28c38048dc6b909727e5b13aea2e1b50273db57e9ca9c1b77f73b4a72b"),
        "workbuddy" to ("WorkBuddy-arm64-5.11.8.45417984-2cb2a2cb.deb" to "1981b6665fcc1d1a356c438c54236c1d0e4559b40f5430da48da166e74113e3a"),
    )
    private val applications = mapOf(
        "dbeaver" to "/usr/share/dbeaver-ce/dbeaver",
        "qq" to "/opt/QQ/qq",
        "navicat" to "/home/ngdev/navicat/squashfs-root/AppRun",
        "vscode" to "/home/ngdev/vscode/code",
        "idea" to "/home/ngdev/idea/bin/idea.sh",
        "wechat" to "/opt/wechat/wechat",
        "cursor" to "/usr/share/cursor/cursor",
        "workbuddy" to "/opt/WorkBuddy/workbuddy",
    )

    private fun copyPayload(space: LinuxSpace, payload: Pair<String, String>): String {
        val (file, hash) = payload
        val tmp = space.guestPath("/tmp").toPath()
        check(Files.isDirectory(tmp, LinkOption.NOFOLLOW_LINKS))
        val target = tmp.resolve(file)
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) Files.copy(File(cacheDir, "qa-sdk/$file").toPath(), target)
        check(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
        val digest = MessageDigest.getInstance("SHA-256")
        java.security.DigestInputStream(Files.newInputStream(target), digest).use { stream ->
            val bytes = ByteArray(131072)
            while (stream.read(bytes) >= 0) Unit
        }
        check(java.util.HexFormat.of().formatHex(digest.digest()) == hash)
        android.system.Os.chmod(target.toString(), 420)

        return "/tmp/$file"
    }
}
