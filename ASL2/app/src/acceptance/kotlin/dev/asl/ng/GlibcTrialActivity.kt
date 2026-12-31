package dev.asl.ng

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.util.Log
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 只编入独立验收包。原有空间可能没有 sudo 或使用旧的元数据，
 * 认证必须在新导入的系统验证，不能改现有账号、权限或密码。 */
class GlibcTrialActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val images = intent.getStringExtra("distro")?.split(',')?.distinct().orEmpty()
        if (packageName != "dev.asl.ng.acceptance" || images.isEmpty() || !IMAGES.containsAll(images) ||
            state != null) return finish()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread({
            for (distro in images) {
                try {
                    verify(distro)
                    Log.i(TAG, "PASS $distro")
                } catch (e: Exception) {
                    Log.e(TAG, "FAIL $distro", e)
                }
            }
            runOnUiThread { finish() }
        }, "ng-glibc-qa").start()
    }

    // 真实 TerminalView 分配 PTY。确认进入的账号和工作目录，文件写入放在
    // 随机测试空间自己的 HOME。认证另走管道，避免终端回显或留在历史中。
    private fun terminal(users: SpaceAccounts, distro: String) {
        val login = users.launch()
        val user = checkNotNull(users.selected())
        val command = """
            set -eu
            trap 'echo "PTY check failed on line ${'$'}LINENO"' ERR
            test -t 0 && test -t 1 || exit 41
            test "$(id -u)" = "${user.uid()}"
            test "$(pwd -P)" = "${user.home()}"
            # 实际调用 libc，不能只凭 LANG 判断。验证中文文件名、字符计数、
            # 交互式 shell、子进程及终端渲染，避免退回按字节计数的 C 环境。
            echo "NG_LANG ${'$'}LANG $(locale charmap) $(locale country_ab2)"
            test "$(locale charmap)" = UTF-8
            test "$(LC_ALL=zh_CN.UTF-8 locale country_ab2)" = CN
            test "$(LC_ALL=C.UTF-8 locale charmap)" = UTF-8
            test -z "${'$'}{DDNATV_LOCALE_CACHE-}"
            for ref in ${'$'}{LOCPATH//:/ }; do
                case "${'$'}ref" in
                    /proc/self/fd/*/.)
                        # readlink 是另一个进程，exec 后会重开自己的 CLOEXEC 目录。
                        # 要验证的是拥有这个编号的交互 shell，不能假定子进程 FD 相同。
                        f=${'$'}{ref%/.}
                        resolved=$(readlink "/proc/${'$'}${'$'}/fd/${'$'}{f##*/}") || {
                            echo "locale FD ${'$'}ref unreadable"
                            exit 42
                        }
                        if test "${'$'}resolved" != /usr/lib/locale; then
                            echo "locale FD ${'$'}ref unexpected: ${'$'}resolved"
                            exit 43
                        fi ;;
                esac
            done
            test "$(LOCPATH=/tmp/explicit /usr/bin/bash -c 'echo "${'$'}LOCPATH"')" = /tmp/explicit
            text=中文终端
            test "${'$'}{#text}" = 4
            printf '%s' "${'$'}text" > 中文测试.txt
            test "$(cat 中文测试.txt)" = "${'$'}text"
            test "$(wc -m < 中文测试.txt)" -eq 4
            printf 'NG_UTF8 %s %s\n' "$(cat 中文测试.txt)" "$(locale country_ab2)"
            rm 中文测试.txt
            printf ok > .ng-check
            test "$(cat .ng-check)" = ok
            rm .ng-check
            printf 'PTY_OK '
            getconf GNU_LIBC_VERSION
        """.trimIndent()
        Log.i(TAG, "$distro ${login.environment().firstOrNull { it.startsWith("LANG=") }}")
        val args = login.arguments().dropLast(1) + listOf("-ic", command)
        val task = LinuxSpace.Launch(login.executable(), login.cwd(), args.toTypedArray(), login.environment())
        val done = CountDownLatch(1)
        var result = -1
        var output = ""
        var shell: UbuntuTerminal? = null
        runOnUiThread {
            val term = UbuntuTerminal(this, task, { code ->
                result = code
                window.decorView.postDelayed({
                    output = shell?.transcript().orEmpty()
                    done.countDown()
                }, 120)
            }, {})
            shell = term
            setContentView(term.view)
        }
        try {
            check(done.await(25, TimeUnit.SECONDS) && result == 0 && output.contains("PTY_OK glibc")
                && output.contains("NG_UTF8 中文终端") &&
                (distro == "void" && login.environment().any { it.startsWith("LANG=en_US") } || output.contains("中文终端 CN"))) {
                "terminal $result ${output.takeLast(280)}"
            }
            Log.i(TAG, "$distro ${output.substringAfter("NG_LANG ").substringBefore("PTY_OK").trim()} PTY_OK")
        } finally {
            runOnUiThread { shell?.close() }
        }
    }

    private fun step(space: LinuxSpace, label: String, script: String) {
        val distro = space.id().distribution()
        Log.i(TAG, "$distro $label")
        space.startCommand(listOf("/usr/bin/bash", "-ec", "export LC_ALL=C\n" + script), emptyMap()).use { command ->
            command.input().close()
            val tail = ArrayDeque<String>()
            var last = 0L
            command.output().bufferedReader().forEachLine { line ->
                if (tail.size == 40) tail.removeFirst()
                tail.addLast(line.take(240))
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - last > 7000 || line.startsWith("NG_")) {
                    Log.i(TAG, "$distro $label ${line.take(220)}")
                    last = now
                }
            }
            val status = command.await()
            check(status.succeeded()) { "$label $status\n" + tail.joinToString("\n") }
        }
    }

    private fun verify(distro: String) {
        // 发行版公开入口只有一个空间。测试独占随机编号，禁止复用已有目录，
        // 不为此开放生产入口或将测试账号暴露给看板。
        // Portage 的完整树有数十万项。重试只允许当前独立包自己登记的新建
        // 临时空间，拒绝外部传入路径或空间号，也不借用看板中的现有空间。
        val resume = distro == "gentoo" && intent.getBooleanExtra("retryBuild", false)
        val prefs = getSharedPreferences("ng-glibc-trial", MODE_PRIVATE)
        val previous = if (resume) prefs.getInt(distro, 0) else 0
        val slot = if (previous == 0) kotlin.random.Random.nextInt(10000000, 99999999) else previous
        check(slot in 10000000..99999999)
        val path = filesDir.toPath().resolve(if (distro == "ubuntu") "ubuntu-root-$slot" else "ng-$distro-$slot")
        val space = LinuxSpace::class.java.getDeclaredConstructor(
            Context::class.java, Integer.TYPE, String::class.java
        ).apply { isAccessible = true }.newInstance(this, slot, distro)
        check(space.guestPath("/").toPath() == path.toFile().canonicalFile.toPath())
        val marker = path.resolve(".test-import")
        if (previous == 0) check(Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
        else check(Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) &&
            Files.readString(marker) == prefs.getString("owner", null) && space.isReady)
        Log.i(TAG, "import $distro $slot")
        space.prepare()
        if (resume && previous == 0) {
            val owner = UUID.randomUUID().toString()
            Files.writeString(marker, owner, java.nio.file.StandardOpenOption.CREATE_NEW)
            check(prefs.edit().putInt(distro, slot).putString("owner", owner).commit())
        }
        var verified = false
        try {
            // 在 apt 安装前验证离线组件自己创建的父目录，避免后续软件包
            // 偶然修正权限，掩盖普通用户编译 GTK 程序时头文件不可见的问题。
            if (distro == "ubuntu") step(space, "layer-dirs", """
                for dir in /usr/lib/aarch64-linux-gnu/glib-2.0 /usr/lib/aarch64-linux-gnu/gtk-3.0; do
                    test "$(stat -c '%u:%g:%a' "${'$'}dir")" = 0:0:755 || exit 44
                done
                echo NG_LAYER_DIRS_OK
            """.trimIndent())
            step(space, "locale-original", """
                test -z "${'$'}{DDNATV_LOCALE_CACHE-}"
                echo "NG_CTYPE $(LC_ALL=C.UTF-8 locale charmap)"
                test "$(LC_ALL=C.UTF-8 locale charmap)" = UTF-8
                if test -s /usr/lib/locale/locale-archive; then
                    echo "NG_ARCHIVE $(locale -a | head -10 | tr '\n' ' ')"
                fi
            """.trimIndent())
            val preview = intent.getBooleanExtra("localePreview", false)
            val update = if (preview) null else GlibcUpgrade.command(distro)
            if (update != null) step(space, "original", GlibcUpgrade.info(distro))
            Log.i(TAG, "tools $distro")
            var next = 0L
            val admin = if (preview) {
                step(space, "locale-preview", ChineseLocale.configure)
                space.setFallbackLocale(ChineseLocale.DEFAULT)
                false
            } else if (distro == "ubuntu") {
                // 仅限随机验收空间。与生产力测试使用同一镜像站，避免跨站版本差异。
                AptSources(this, space).select(UbuntuMirror.TUNA)
                SpaceInitialization.apply(this, space) { line ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= next) {
                        Log.i(TAG, "$distro init ${line.take(200)}")
                        next = now + 8000
                    }
                }
                true
            } else BaseTools.install(space) { line ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (now >= next || line.startsWith("!!!") || line.contains("Error:") ||
                    line.contains("error:") || line.contains("No such file") || line.contains("denied")) {
                    Log.i(TAG, "$distro tools ${line.take(200)}")
                    next = now + 8000
                }
            }
            if (update != null) {
                step(space, "upgrade", update)
                space.prepare()
                step(space, "installed", GlibcUpgrade.info(distro))
            }
            check(admin || preview) { "sudo unavailable" }
            // 第二遍运行相同的配置，已有有效数据时不能重复生成。
            step(space, "locale-reuse", ChineseLocale.configure)
            val users = SpaceAccounts(space)
            val secret = UUID.randomUUID().toString() + "xA!"
            users.createAndSelect("ngtrial", secret, admin)
            if (preview) {
                repeat(2) { terminal(users, distro) }
                verified = true
                return
            }
            val user = checkNotNull(users.selected())
            val script = """
                set -euo pipefail
                IFS= read -r test_password
                test "$(id -u)" = "${user.uid()}"
                test "$(pwd -P)" = "${user.home()}"
                test -z "${'$'}{DDNATV_ROOT-}${'$'}{LD_PRELOAD-}${'$'}{DDNATV_CLIENT_PRELOAD-}"
                getconf GNU_LIBC_VERSION
                grep -E '^Seccomp:[[:space:]]*2$' /proc/self/status
                if test -r /etc/shadow || getent shadow "${user.name()}" >/dev/null; then exit 34; fi
                # 预加载的客体库不能替换 NG，也不能在 unset 后继续传播。
                LD_PRELOAD=libm.so.6 /usr/bin/bash -ec '
                    test "${'$'}LD_PRELOAD" = libm.so.6
                    test -z "${'$'}{DDNATV_ROOT-}${'$'}{DDNATV_CLIENT_PRELOAD-}"
                    test "$(id -u)" = "${user.uid()}"
                    test "$(env -i PATH=/usr/bin:/bin id -u)" = "${user.uid()}"
                    unset LD_PRELOAD
                    test -r /etc/passwd
                    test "$(id -u)" = "${user.uid()}"
                '
                # execve 遇到 #! 仍要把同一份客体环境交给最终解释器。
                # 直接启动 ELF 测不到包装脚本丢库或重复注入 NG 的问题。
                probe=$(mktemp ./ng-script-XXXXXXXX)
                trap 'rm -f -- "${'$'}probe"' EXIT
                printf '%s\n' '#!/bin/bash' 'set -eu' \
                    'test "${'$'}{LD_PRELOAD-}" = "${'$'}1"' \
                    'test -z "${'$'}{DDNATV_ROOT-}${'$'}{DDNATV_CLIENT_PRELOAD-}"' \
                    'test "$(id -u)" = "${user.uid()}"' > "${'$'}probe"
                chmod 700 "${'$'}probe"
                "${'$'}probe" ''
                LD_PRELOAD=libm.so.6 "${'$'}probe" libm.so.6
                rm -f -- "${'$'}probe"
                trap - EXIT
                echo preload-ok
                test "$(printf NG | iconv -f UTF-8 -t UTF-16LE | iconv -f UTF-16LE -t UTF-8)" = NG
                sudo -k
                if test "${distro}" = ubuntu; then
                    # 只在本轮随机空间刷新索引。要求任一源失败时返回非零，
                    # 不能用旧索引或仅凭 sudo 能提权判定网络通过。
                    hostname -i >/dev/null || exit 49
                    printf '%s\n' "${'$'}test_password" | sudo -k -S -p '' apt-get -o APT::Update::Error-Mode=any update || exit 50
                    echo sudo-update-ok
                fi
                # 清空环境不能让仍加载网络桥的子进程失去空间路由。
                # 只比对端点，不向验收日志写入实际值。
                if test -n "${'$'}{NG_TUN_AUTO-}"; then
                    test "${'$'}(env -i /usr/bin/printenv NG_TUN_AUTO)" = "${'$'}NG_TUN_AUTO" || exit 47
                    test "${'$'}(printf '%s\n' "${'$'}test_password" | sudo -k -S -p '' /usr/bin/printenv NG_TUN_AUTO)" = "${'$'}NG_TUN_AUTO" || exit 48
                fi
                test "$(printf '%s\n' "${'$'}test_password" | LD_PRELOAD=libm.so.6 sudo -k -S -p '' /usr/bin/id -u)" = 0
                unset test_password
                echo allowed
                if printf '%s\n' incorrect | sudo -k -S -p '' /usr/bin/id -u 2>/dev/null; then exit 33; fi
                test "$(id -u)" -gt 0
                echo auth-ok
            """.trimIndent()
            repeat(2) {
                space.prepare()
                terminal(users, distro)
                // 和应用终端使用相同的身份、HOME、cwd 和库路径，仅将 -i 改为 -c。
                val login = users.launch()
                check(login.arguments().last() == "-i")
                val args = login.arguments().dropLast(1) + listOf("-c", script)
                val batch = LinuxSpace.Launch(login.executable(), login.cwd(), args.toTypedArray(), login.environment())
                GuestExecution.start(this, batch).use { command ->
                    // 密码只走管道，禁止写入 argv、日志或文件。
                    command.input().use { it.write((secret + "\n").toByteArray()) }
                    val response = command.output().bufferedReader().readText().trim()
                    val status = command.await()
                    check(status.succeeded() && response.endsWith("auth-ok")) { "$status " +
                        response.replace(secret, "***").takeLast(480) }
                    Log.i(TAG, "$distro session=${it+1} ${response.replace(secret, "***")}")
                }
            }
            verified = true
        } finally {
            if (resume && verified) prefs.edit().remove(distro).remove("owner").commit()
            if ((!resume || verified) && space.isReady && space.guestPath("/").canonicalFile == path.toFile().canonicalFile)
                space.delete()
        }
    }

    private companion object {
        const val TAG = "NGGlibcQA"
        val IMAGES = setOf("ubuntu", "debian", "fedora", "ubuntu24", "debian12", "kali", "arch", "suse",
            "void", "rockylinux", "almalinux", "gentoo")
    }
}
