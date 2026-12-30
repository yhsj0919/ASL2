package dev.asl.components.docker

import android.content.Context
import dev.asl.ng.runtime.LinuxSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** 安装任务归属 Linux 空间。离开页面或切换空间不取消下载，也不会改变写入目标。 */
object DockerInstaller {
    data class Progress(val text: String, val percent: Int = 0, val failed: Boolean = false)

    private const val ASSET = "docker/ng-tools.zip"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val jobs = MutableStateFlow<Map<LinuxSpace.Id, Progress>>(emptyMap())
    val progress = jobs.asStateFlow()
    private val downloads = Mutex()
    private class Failure(message: String) : IOException(message)

    fun supported(id: LinuxSpace.Id) = id.distribution() in setOf("ubuntu", "debian", "fedora")
    fun installing(id: LinuxSpace.Id) = jobs.value[id]?.failed == false

    fun dismissFailure(id: LinuxSpace.Id) {
        jobs.update { if (it[id]?.failed == true) it - id else it }
    }

    @Synchronized
    fun install(context: Context, space: LinuxSpace) {
        val id = space.id()
        if (!supported(id) || installing(id)) return
        val host = context.applicationContext
        fun report(text: String, percent: Int) = jobs.update { it + (id to Progress(text, percent)) }
        report("检查当前空间…", 0)
        scope.launch {
            try {
                if (SpaceEngine.owns(id)) throw Failure("请先停止本空间的 Docker 引擎")
                if (!space.isReady) throw Failure("请先完成空间初始化")
                if (host.cacheDir.usableSpace < 480_000_000L) throw Failure("可用存储不足，请至少留出 480 MB")
                val packages = DockerBundle.packages(host.assets.open(ASSET))
                val cache = File(host.cacheDir, "docker-packages").apply { mkdirs() }
                report("等待下载本机组件…", 1)
                val files = downloads.withLock {
                    val total = packages.sumOf { it.size }
                    var done = 0L
                    packages.associateWith { pkg ->
                        fetch(cache, pkg) { bytes ->
                            val current = done + bytes
                            report("下载并校验 ${pkg.name} · ${current / 1_000_000} / ${total / 1_000_000} MB",
                                1 + (current * 69 / total).toInt())
                        }.also { done += pkg.size }
                    }
                }
                report("正在准备本机组件…", 70)
                publish(host, space, files) { name ->
                    val index = packages.indexOfFirst { it.name == name }.let { if (it < 0) packages.size else it }
                    report("正在解包 $name", 70 + index * 4)
                }
                report("核对客户端、引擎、Compose 和 Buildx…", 98)
                val view = LocalDocker(space).inspect()
                val missing = buildList {
                    if (!view.installed) add("本机引擎")
                    if (view.client == null) add("Docker CLI")
                    else {
                        if (view.compose == null) add("Compose")
                        if (view.buildx == null) add("Buildx")
                    }
                }
                if (missing.isNotEmpty()) {
                    val detail = view.componentErrors.ifEmpty { missing }.joinToString("，")
                    throw Failure("安装后检测失败 · $detail")
                }
                jobs.update { it - id }
            } catch (cancelled: CancellationException) {
                jobs.update { it - id }
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("ASLDocker", "组件安装失败", error)
                val message = if (error is Failure) error.message.orEmpty() else "请检查可用存储和本空间的基础工具"
                jobs.update { it + (id to Progress(message, failed = true)) }
            }
        }
    }

    // Ubuntu、Debian 和 Fedora 共用验收过的 ARM64 可执行文件，不跨发行版调用 dpkg。
    // 每个源、每次复用缓存都核对同一份锁文件，取消或下载中断留下的半包不可见。
    private fun fetch(cache: File, pkg: DockerBundle.Package, report: (Long) -> Unit): File {
        val dest = File(cache, "${pkg.sha}.deb")
        report(0)
        if (DockerBundle.valid(dest, pkg)) {
            report(pkg.size)
            return dest
        }
        val part = File(cache, "${pkg.sha}.part")
        for (origin in listOf("https://download.docker.com/linux/ubuntu/",
                "https://mirrors.tuna.tsinghua.edu.cn/docker-ce/linux/ubuntu/",
                "https://mirrors.aliyun.com/docker-ce/linux/ubuntu/")) {
            val connection = URL(origin + pkg.path).openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10000
                connection.readTimeout = 30000
                if (connection.responseCode != 200) continue
                connection.inputStream.use { input ->
                    part.outputStream().buffered().use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var size = 0L
                        var next = 0L
                        while (true) {
                            val length = input.read(buffer)
                            if (length < 0) break
                            size += length
                            if (size > pkg.size) throw IOException("文件大小超出预期")
                            output.write(buffer, 0, length)
                            if (size >= next) {
                                report(size)
                                next = size + 256 * 1024
                            }
                        }
                    }
                }
                if (!DockerBundle.valid(part, pkg)) continue
                if (!part.renameTo(dest)) throw Failure("无法保存已校验的软件包，请检查存储")
                report(pkg.size)
                return dest
            } catch (error: IOException) {
                if (error is Failure) throw error
            } finally {
                connection.disconnect()
                part.delete()
            }
        }
        throw Failure("${pkg.name} 下载或校验失败，请检查网络和可用存储，重试会复用已校验的软件包")
    }

    private fun publish(context: Context, space: LinuxSpace, files: Map<DockerBundle.Package, File>,
                        progress: (String) -> Unit) {
        val script = context.assets.open("docker/install.sh").bufferedReader().use { it.readText() }.replace("\r\n", "\n")
        val argv = listOf("/usr/bin/bash", "--noprofile", "--norc", "-c", script, "asl-docker-install")
        space.startCommand(argv, mapOf("LC_ALL" to "C")).use { command ->
            // 脚本在检测到运行中的引擎时会先关闭管道，优先报告客体给出的原因。
            val sent = runCatching {
                command.input().use { pipe ->
                    context.assets.open(ASSET).use { tools -> DockerBundle.write(pipe, tools, files, progress) }
                }
            }
            val output = command.output().bufferedReader().use { it.readLines() }
            val result = command.await()
            if (!result.succeeded() || "ASL-INSTALL-OK" !in output) throw Failure(when {
                "ASL-INSTALL-CONFLICT" in output -> "现有 Docker 文件与安装包冲突，已保留原文件"
                "ASL-INSTALL-BUSY" in output -> "请先停止当前空间的 Docker 服务"
                "ASL-INSTALL-TOOLS" in output -> "当前空间缺少 tar 或 coreutils"
                else -> "解包或写入失败，请检查存储空间和基础工具"
            })
            sent.getOrThrow()
        }
    }
}
