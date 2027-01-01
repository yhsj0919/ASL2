package dev.asl.ng

import android.content.Context
import android.util.Log
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** 仅由 ProductivityTrialActivity 校验过的临时 Ubuntu 执行。只检查图形程序实际使用的子域策略。 */
internal object ScopedIsolationTrial {
    private const val TAG = "NGDevQA"

    fun run(context: Context, space: LinuxSpace, user: LinuxSpace.Identity) {
        check(context.packageName == "dev.asl.ng.acceptance" && user.uid() > 0)
        val root = space.guestPath("/").toPath()
        val tmp = root.resolve("tmp")
        check(Files.isDirectory(tmp, NOFOLLOW_LINKS))
        val dir = Files.createTempDirectory(tmp, "ng-scoped-")
        val guest = "/tmp/${dir.fileName}"
        val probe = dir.resolve("probe")
        try {
            check(dir.toFile().setExecutable(true, false))
            // 用同一个真实文件做宿主正对照与客体反向验证，不访问用户或其他包的数据。
            fileBoundary(context, space, user, dir, guest)
            // Android 静态探针额外申请通知监听器会撞上现有监听器。使用相同源码的
            // Linux 动态版本，和受测应用一样经 glibc 进入 NG，保留全部验收断言。
            context.assets.open("ng-scoped-isolation").use { Files.copy(it, probe) }
            check(probe.toFile().setExecutable(true, false) && probe.toFile().setReadable(true, false))
            val report = execute(space, user, "scoped", listOf("/usr/bin/bash", "-c", "exec \"\$@\"",
                "ng-scoped", "$guest/probe", "--scoped-children", user.uid().toString(), user.gid().toString()))
            check(report.lineSequence().count { it.startsWith("outer_access=denied ") } == 2)
            for (expected in listOf("level=2 pid=1 ", "parent_tcp_before=ok",
                    "passcred=child_pid opath=same_inode_read_ebadf",
                    "inherited_connect=EPERM parent_same_fd=ok", "parent_tcp_after=ok", "socketpair=ok")) {
                check(expected in report) { "scoped missing $expected" }
            }
            Log.i(TAG, "PASS scoped_children")
        } finally {
            Files.deleteIfExists(probe)
            Files.deleteIfExists(dir)
        }
    }

    private fun fileBoundary(context: Context, space: LinuxSpace, user: LinuxSpace.Identity, dir: Path, guest: String) {
        val host = Files.createTempFile(context.cacheDir.toPath(), "ng-qa-control-", ".txt")
        val inside = dir.resolve("inside")
        val localLink = dir.resolve("local-link")
        val outerLink = dir.resolve("outer-link")
        try {
            // 目录内的相对链接必须能读。跨目录链接在宿主上解析至标记文件，
            // 在客体中不得越过根目录。先后均用同一宿主进程验证文件仍可读。
            Files.writeString(host, "host-control\n")
            Files.writeString(inside, "guest-control\n")
            check(inside.toFile().setReadable(true, false))
            Files.createSymbolicLink(localLink, dir.relativize(inside))
            Files.createSymbolicLink(outerLink, dir.relativize(host))
            check(Files.readString(host) == "host-control\n" && Files.isSameFile(outerLink, host))
            check(Files.readString(outerLink) == "host-control\n")
            val script = """
                set -eu
                for file in "${'$'}1/inside" "${'$'}1/local-link"; do
                    IFS= read -r line < "${'$'}file"
                    test "${'$'}line" = guest-control
                done
                if : < "${'$'}2"; then echo direct=unexpected; exit 2; fi
                if : < "${'$'}1/outer-link"; then echo symlink=unexpected; exit 3; fi
                echo inner=ok local_link=ok direct=denied outer_link=denied
                printf '%s\n' ng-qa-null > /dev/null
                echo dev_null_write=ok
            """.trimIndent()
            val args = listOf("/usr/bin/bash", "--noprofile", "--norc", "-c", script, "ng-boundary",
                guest, host.toString())
            val evidence = "inner=ok local_link=ok direct=denied outer_link=denied"
            // 独立检查 /dev/null 写入。若先把标准错误重定向过去，打开设备失败
            // 会令整个条件返回失败，哪怕目标本来可读，也会误记为已拒绝。
            val output = execute(space, user, "files", args)
            check(evidence in output && "dev_null_write=ok" in output)
            check(Files.readString(outerLink) == "host-control\n")
            Log.i(TAG, "PASS scoped_files host=readable $evidence dev_null_write=ok")
        } finally {
            for (path in listOf(outerLink, localLink, inside, host)) Files.deleteIfExists(path)
        }
    }

    private fun execute(space: LinuxSpace, user: LinuxSpace.Identity, label: String, args: List<String>): String {
        space.startCommandAs(user, args, mapOf("LC_ALL" to "C"),
            GuestExecution.Isolation.SCOPED_CHILDREN).use { command ->
            command.input().close()
            val report = FutureTask {
                val output = command.output().readNBytes(65537)
                check(output.size <= 65536)
                val text = output.toString(Charsets.UTF_8)
                text.lineSequence().filter { it.isNotBlank() }.forEach { Log.i(TAG, "$label ${it.take(228)}") }
                val outcome = command.await()
                check(outcome.succeeded()) { "$label $outcome" }
                text
            }
            Thread(report, "ng-isolation-qa").apply { isDaemon = true }.start()
            return try { report.get(20, TimeUnit.SECONDS) }
            finally { if (!report.isDone) report.cancel(true) }
        }
    }
}
