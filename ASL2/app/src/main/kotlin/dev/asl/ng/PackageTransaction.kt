package dev.asl.ng

import android.content.Context
import android.util.Log
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.GuestPackages
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.function.Consumer

/**
 * 桌面和应用安装可能从不同 ASL 进程发起。锁覆盖刷新索引、安装和校验，
 * 使用旧版 Ubuntu 的锁名，以免同一空间并行安装。仓库和包名由调用方选择。
 */
internal class PackageTransaction private constructor(
    private val space: LinuxSpace,
    private val progress: Consumer<String>,
) {
    companion object {
        fun <T> transact(context: Context, space: LinuxSpace, progress: Consumer<String>,
                         work: PackageTransaction.() -> T): T {
            space.prepare()
            val id = space.id()
            val lock = context.filesDir.toPath().resolve(".asl-package-${id.distribution()}-${id.number()}.lock")
            FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                var waiting = false
                while (true) {
                    val guard = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                    if (guard != null) return guard.use { PackageTransaction(space, progress).work() }
                    if (!waiting) progress.accept("正在等待该空间的软件包事务")
                    waiting = true
                    Thread.sleep(150)
                }
            }
        }
    }

    private var checkedApt = false

    fun run(command: List<String>) {
        // 仅在该事务第一次实际安装前检查。不能让刷新索引、模拟、清理或
        // Fedora 等其他包管理器意外触发 dpkg 维护脚本。
        if (!checkedApt && command.firstOrNull() == "/usr/bin/apt-get" &&
            command.none { it == "-s" || it == "--simulate" || it == "--dry-run" }) {
            val install = command.indexOf("install")
            if (install > 0) {
                execute(AptRecovery.command(command.take(install), AptRecovery.Mode.AUTO))
                checkedApt = true
            }
        }
        execute(command)
    }

    private fun execute(command: List<String>) {
        val output = PackageOutput()
        val environment = mapOf("DEBIAN_FRONTEND" to "noninteractive", "LC_ALL" to "C", "SYSTEMD_OFFLINE" to "1")
        GuestPackages.start(space, command, environment).use { process ->
            process.input().close()
            val reader = Thread({
                try {
                    process.output().bufferedReader().useLines { lines -> lines.forEach { line ->
                        output.add(line)
                        Log.i("ASLPackages", line)
                        progress.accept(line)
                    } }
                } catch (_: IOException) {
                    // 取消安装时 NG 会关闭此命令的管道。
                }
            }, "asl-package-output")
            reader.start()
            val outcome: GuestExecution.Outcome
            try {
                outcome = process.await()
                reader.join()
            } catch (interrupted: InterruptedException) {
                process.stop()
                try {
                    process.await()
                    reader.join()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                throw interrupted
            }
            if (!outcome.succeeded()) {
                val reason = when (outcome.kind()) {
                    GuestExecution.Kind.EXITED -> "退出码 ${outcome.code()}"
                    GuestExecution.Kind.SIGNALED -> "收到信号 ${outcome.code()}"
                    else -> "进程异常 ${outcome.code()}"
                }
                throw IOException("软件包操作失败（$reason）\n" + output.details(space.guestPath("/").absolutePath))
            }
        }
    }
}
