package dev.asl.ng

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import dev.asl.ng.runtime.SpaceTun
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 仅验收包。探针来自 runtime/android/qa/space_tun_test.c，不能通过预先启用服务掩盖首次打开失败。 */
class TunTrialActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val distro = intent.getStringExtra("distro") ?: return finish()
        val number = intent.getIntExtra("number", 1)
        val scratch = intent.getBooleanExtra("scratch", false)
        if (state != null || packageName != "dev.asl.ng.acceptance" ||
            distro !in setOf("ubuntu", "debian", "fedora", "alpine") ||
            number < 1 || (distro != "ubuntu" && number != 1) || (scratch && distro != "alpine")) return finish()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread({
            try {
                val abi = if (distro == "alpine") "musl" else "glibc"
                val source = cacheDir.toPath().resolve("qa-tun/space_tun_test-$abi")
                check(Files.isRegularFile(source, NOFOLLOW_LINKS)) { "Missing $source" }
                val space = if (distro == "ubuntu") LinuxSpace(this, number)
                    else LinuxSpace.distribution(this, distro)
                if (scratch) temporaryAlpine { verify(it, source) } else verify(space, source)
                Log.i(TAG, "PASS $distro $number scratch=$scratch")
            } catch (e: Exception) {
                Log.e(TAG, "FAIL $distro $number", e)
            } finally {
                runOnUiThread { finish() }
            }
        }, "ng-tun-qa").start()
    }

    // 没有 Alpine 测试空间时才显式请求隔离导入。不得借用已有账号或清理原空间。
    private fun temporaryAlpine(run: (LinuxSpace) -> Unit) {
        val slot = kotlin.random.Random.nextInt(10000000, 99999999)
        val path = filesDir.toPath().resolve("ng-alpine-$slot")
        val space = LinuxSpace::class.java.getDeclaredConstructor(
            Context::class.java, Integer.TYPE, String::class.java
        ).apply { isAccessible = true }.newInstance(this, slot, "alpine")
        check(Files.notExists(path, NOFOLLOW_LINKS) && space.guestPath("/").toPath() == path.toFile().canonicalFile.toPath())
        Log.i(TAG, "temporary Alpine $slot")
        space.prepare()
        try {
            BaseTools.install(space)
            SpaceAccounts(space).createAndSelect("ngtunqa")
            run(space)
        } finally {
            if (space.isReady && space.guestPath("/").canonicalFile == path.toFile().canonicalFile) space.delete()
        }
    }

    private fun verify(space: LinuxSpace, source: java.nio.file.Path) {
        check(space.isReady && !SpaceTun.isActive(space.id())) { "Need an installed, idle space" }
        val users = SpaceAccounts(space)
        val user = checkNotNull(users.selected()) { "Select a normal user first" }
        check(user.uid() > 0)
        val guest = "/tmp/ng-tun-${UUID.randomUUID()}"
        val target = space.guestPath(guest).toPath()
        Files.copy(source, target)
        try {
            Os.chmod(target.toString(), 493) // 0755
            terminal(space.id(), users.launch(), user.uid(), guest)
            terminal(space.id(), space.launch(), 0L, guest)
        } finally {
            Files.deleteIfExists(target)
        }
    }

    private fun terminal(id: LinuxSpace.Id, login: LinuxSpace.Launch, uid: Long, guest: String) {
        // 同一个交互 shell 在创建接口前已启动。通过 PTY 应答继续，确保 dup 仍保留设备，
        // 且不重启 shell 就能在最后一个 FD 关闭后再次使用相同的接口名。
        val root = uid == 0L
        val command = """
            set -eu
            unset HISTFILE
            test -t 0 && test -t 1 || exit 41
            test "$(id -u)" = "$uid"
            echo NG_TUN_SHELL
            read -r ready
            ${if (root) "$guest cycle && $guest cycle || exit 42" else "$guest denied"}
            echo NG_TUN_DONE
        """.trimIndent()
        val args = login.arguments().dropLast(1) + listOf("-ic", command)
        val task = LinuxSpace.Launch(login.executable(), login.cwd(), args.toTypedArray(), login.environment())
        val done = CountDownLatch(1)
        val observed = LinkedBlockingQueue<String>()
        var count = 0
        var result = -1
        var shell: UbuntuTerminal? = null
        var output = ""
        runOnUiThread {
            val term = UbuntuTerminal(this, task, { code ->
                result = code
                window.decorView.postDelayed({
                    output = shell?.transcript().orEmpty()
                    done.countDown()
                    observed.offer("EXIT")
                }, 120)
            }, {
                output = shell?.transcript().orEmpty()
                MARKER.findAll(output).drop(count).forEach { observed.offer(it.value); count++ }
            })
            shell = term
            setContentView(term.view)
        }
        try {
            val cycle = listOf("OPEN", "DUP_HELD", "LAST_CLOSED")
            val phases = listOf("SHELL") + if (root) cycle + cycle else listOf("OPEN")
            for (phase in phases) {
                val next = observed.poll(12, TimeUnit.SECONDS)
                check(next == "NG_TUN_$phase") { "uid=$uid expected=$phase got=$next ${output.takeLast(350)}" }
                val active = phase == "DUP_HELD"
                val until = SystemClock.elapsedRealtime() + 5000
                while (phase == "LAST_CLOSED" && SpaceTun.isActive(id) && SystemClock.elapsedRealtime() < until)
                    Thread.sleep(20)
                check(SpaceTun.isActive(id) == active) { "uid=$uid $phase expected active=$active" }
                Log.i(TAG, "$id uid=$uid $phase active=$active")
                runOnUiThread { shell?.resumeTiming() }
            }
            check(done.await(10, TimeUnit.SECONDS) && result == 0 && !SpaceTun.isActive(id) &&
                output.contains("NG_TUN_DONE") &&
                (if (root) Regex("NG_TUN_CYCLE_OK").findAll(output).count() == 2 else output.contains("NG_TUN_EPERM"))) {
                "uid=$uid exit=$result ${output.takeLast(350)}"
            }
            Log.i(TAG, "$id uid=$uid ${if (root) "cycle x2" else "EPERM"}")
        } finally {
            runOnUiThread { shell?.close() }
        }
    }

    private companion object {
        const val TAG = "NGTunQA"
        val MARKER = Regex("NG_TUN_(SHELL|OPEN|DUP_HELD|LAST_CLOSED)")
    }
}
