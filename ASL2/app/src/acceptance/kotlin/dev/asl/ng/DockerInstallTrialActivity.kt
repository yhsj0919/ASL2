package dev.asl.ng

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.TextView
import dev.asl.components.docker.DockerInstaller
import dev.asl.components.docker.LocalDocker
import dev.asl.components.docker.SpaceEngine
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** 只从干净的临时根目录验收，拒绝通过 Intent 指定已有空间。 */
class DockerInstallTrialActivity : Activity() {
    private companion object { const val TAG = "NGDockerInstall" }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // 调用方权限由 Android 在启动 Activity 时验证。注册遗漏 DUMP 时即使在验收包也拒绝运行。
        if (state != null || packageName != "dev.asl.ng.acceptance" ||
            packageManager.getActivityInfo(componentName, PackageManager.ComponentInfoFlags.of(0)).permission != Manifest.permission.DUMP) {
            return finish()
        }
        val distro = intent.getStringExtra("distro") ?: "ubuntu"
        if (distro !in setOf("ubuntu", "debian", "fedora")) return finish()
        val label = TextView(this).apply { gravity = Gravity.CENTER }
        setContentView(label)
        Thread({
            try {
                runBlocking { verify(distro) { message ->
                    Log.i(TAG, message)
                    runOnUiThread { label.text = "$distro · Docker 快捷安装验收\n$message" }
                } }
                Log.i(TAG, "PASS")
            } catch (error: Exception) {
                Log.e(TAG, "FAIL", error)
            } finally {
                runOnUiThread { finish() }
            }
        }, "ng-docker-install-qa").start()
    }

    private suspend fun verify(distro: String, report: (String) -> Unit) {
        val slot = Random.nextInt(100_000_000, 1_000_000_000)
        val space = LinuxSpace.distribution(this, distro, slot)
        val prefix = if (distro == "ubuntu") "ubuntu-root" else "ng-$distro"
        val root = filesDir.canonicalFile.toPath().resolve("$prefix-$slot")
        val marker = root.resolve(".ng-docker-install-trial")
        val token = UUID.randomUUID().toString()
        report("IMPORT $distro $slot")
        synchronized(LinuxSpace::class.java) {
            check(Files.notExists(root, NOFOLLOW_LINKS) && space.guestPath("/").toPath() == root)
            check(!DockerInstaller.installing(space.id()) && !SpaceEngine.owns(space.id()))
            space.prepare()
            check(space.isReady && Files.isDirectory(root, NOFOLLOW_LINKS))
            Files.writeString(marker, token, CREATE_NEW)
        }
        try {
            val accounts = SpaceAccounts(space)
            accounts.createAndSelect("ngdockqa")
            val user = checkNotNull(accounts.selected())
            check(user.uid() > 0)
            val docker = LocalDocker(space)
            val before = docker.inspect()
            check(before.client == null && !before.installed)
            report("INSTALL $distro $slot")
            DockerInstaller.install(applicationContext, space)
            var last = -1
            val result = DockerInstaller.progress.first { jobs ->
                val step = jobs[space.id()] ?: return@first true
                if (step.failed || step.percent != last) {
                    report("${step.percent}% ${step.text}")
                    last = step.percent
                }
                step.failed
            }
            val identity = LinuxSpace.Identity(user.uid(), user.gid(), user.groups())
            val failure = result[space.id()]
            if (failure != null) {
                // 系统目录的最终权限和版本查询必须由实际用户复核，管理员的 -x 不足以说明普通用户能执行。
                val check = """
                    export PATH=/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin
                    id
                    for path in /usr/local /usr/local/bin /usr/local/bin/{docker,dockerd,containerd,ng-oci,ng-network} \
                        /usr/local/libexec /usr/local/libexec/ng-upstream{,/docker,/docker-compose} \
                        /usr/local/lib{,/docker,/docker/cli-plugins,/docker/cli-plugins/docker-compose,/docker/cli-plugins/docker-buildx}
                    do
                        stat -c '%a %u:%g %s %n' "${'$'}path" || :
                    done
                    for cmd in docker dockerd containerd timeout; do command -v "${'$'}cmd" || echo "missing ${'$'}cmd"; done
                    probe() {
                        echo "test ${'$'}*"
                        timeout -k 1 10 "${'$'}@" 2>&1 | head -c 1000
                        echo " rc=${'$'}{PIPESTATUS[0]}"
                    }
                    probe docker --version
                    probe docker compose version --short
                    probe docker buildx version
                    probe /usr/local/libexec/ng-upstream/docker --version
                    probe /usr/local/lib/docker/cli-plugins/docker-compose docker-cli-plugin-metadata
                    probe /usr/local/lib/docker/cli-plugins/docker-buildx docker-cli-plugin-metadata
                """.trimIndent()
                val args = listOf("/usr/bin/bash", "--noprofile", "--norc", "-c", check)
                space.startCommandAs(identity, args, mapOf("HOME" to user.home(), "LC_ALL" to "C")).use { task ->
                    task.input().close()
                    task.output().bufferedReader().useLines { lines ->
                        lines.forEach { Log.i(TAG, "CHECK ${it.take(1000)}") }
                    }
                    task.await()
                }
                error(failure.text)
            }
            val view = docker.inspect()
            check(view.installed && view.user == user.name() && view.client != null &&
                view.compose != null && view.buildx != null && view.failure == null)
            val commands = """
                export PATH=/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin
                docker --version
                docker compose version
                docker buildx version
                dockerd --version
                containerd --version
                test -x /usr/local/bin/ng-oci && test -x /usr/local/bin/ng-network
            """.trimIndent()
            val args = listOf("/usr/bin/bash", "--noprofile", "--norc", "-ec", commands)
            space.startCommandAs(identity, args, mapOf("HOME" to user.home(), "LC_ALL" to "C")).use { task ->
                task.input().close()
                task.output().bufferedReader().useLines { lines -> lines.forEach { report("VERSION $it") } }
                check(task.await().succeeded())
            }
            try {
                SpaceEngine.start(space, user.name())
                val running = docker.inspect()
                check(running.engine != null && running.socket != null && running.failure == null) {
                    "Engine not reachable: ${running.failure}"
                }
                report("ENGINE $distro ${running.engine} ${running.storage}")
            } finally {
                SpaceEngine.stop(space.id())
            }
            check(!SpaceEngine.owns(space.id()) && docker.inspect().engine == null)
        } finally {
            // 安装器独立于页面运行。即使验收中途报错，也绝不在它仍写入时删除空间。
            DockerInstaller.progress.first { it[space.id()]?.failed != false }
            synchronized(LinuxSpace::class.java) {
                check(!DockerInstaller.installing(space.id()) && !SpaceEngine.owns(space.id()))
                check(space.isReady && Files.isDirectory(root, NOFOLLOW_LINKS) && space.guestPath("/").toPath() == root)
                check(Files.isRegularFile(marker, NOFOLLOW_LINKS) && Files.readString(marker) == token)
                space.delete()
                DockerInstaller.dismissFailure(space.id())
                check(Files.notExists(root, NOFOLLOW_LINKS))
            }
            report("CLEAN $distro $slot")
        }
    }
}
