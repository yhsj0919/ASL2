package dev.asl.ng

import android.content.Context
import dev.asl.ng.runtime.GuestPackages
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.nio.file.Files
import java.util.function.Consumer

/** Ubuntu 专用的软件源、维护脚本和本地 deb 安装策略。 */
internal class UbuntuPackages private constructor(
    private val space: LinuxSpace,
    private val progress: Consumer<String>,
    private val transaction: PackageTransaction,
) {
    companion object {
        private const val CACHE = "/var/cache/asl-packages"
        private const val SOURCES = "$CACHE/ubuntu-arm64.sources"
        // 第三方 deb 的维护脚本有时默认完整桌面环境已提供这些工具，但不会声明 Depends。
        // 使用发行版软件源的原包，避免修改调用方脚本或从宿主拷贝不匹配的二进制。
        val maintainerTools = mapOf(
            "hexdump" to "bsdextrautils",
            "readelf" to "binutils",
            "update-desktop-database" to "desktop-file-utils",
        )

        fun <T> transact(context: Context, space: LinuxSpace, progress: Consumer<String>,
                         work: UbuntuPackages.() -> T): T {
            require(space.id().distribution() == "ubuntu") { "这一软件包入口适用于 Ubuntu" }
            return PackageTransaction.transact(context, space, progress) {
                UbuntuPackages(space, progress, this).work()
            }
        }
    }

    fun refresh() {
        Files.createDirectories(space.guestPath("$CACHE/archives/partial").toPath())
        GuestPackages.publish(space, "$CACHE/android-system-ca.pem", GuestPackages::writeSystemCa)
        run(GuestPackages.downloaderAccess(CACHE))
        val config = readSources()
        val custom = config.custom.map(AptConfig::validate)
        GuestPackages.publish(space, SOURCES) { it.write(config.primary().toByteArray()) }
        GuestPackages.publish(space, "$CACHE/parts/asl-custom.list") {
            it.write(custom.joinToString("\n", postfix = "\n").toByteArray())
        }
        try {
            apt("update", "-o", "APT::Update::Error-Mode=any")
        } catch (error: IOException) {
            val message = error.message.orEmpty()
            if ("File has unexpected size" !in message && "Hash Sum mismatch" !in message) throw error
            apt("update", "-o", "APT::Update::Error-Mode=any", "-o", "Acquire::CompressionTypes::Order::=uncompressed")
        }
    }

    // Read and atomically replace guest files inside NG so managed inode links,
    // Linux permissions and ownership survive edits and backup/restore.
    fun readSources(): AptConfig {
        val script = """
            set -eu
            for file in "$@"; do
                if [ -L "${'$'}file" ]; then echo "软件源不能为符号链接" >&2; exit 1; fi
                if [ -f "${'$'}file" ]; then dd if="${'$'}file" iflag=nofollow status=none; fi
                printf '\0'
            done
        """.trimIndent()
        val args = listOf("/usr/bin/bash", "-c", script, "asl-read-apt", AptConfig.UBUNTU, AptConfig.EXTRA)
        space.startCommand(args, emptyMap()).use { command ->
            command.input().close()
            val result = command.output().bufferedReader().readText()
            if (!command.await().succeeded()) throw IOException("读取软件源失败 · ${result.takeLast(250)}")
            val parts = result.split('\u0000')
            if (parts.size != 3) throw IOException("软件源配置包含无效内容")
            return AptConfig(parts[0], parts[1])
        }
    }

    fun replaceSourceFile(path: String, text: String) {
        require(path == AptConfig.UBUNTU || path == AptConfig.EXTRA)
        require(text.toByteArray().size < 120 * 1024) { "软件源配置过大，未修改" }
        run(listOf("/usr/bin/bash", "-ec", """
            set -u
            dir=/etc/apt/sources.list.d
            mkdir -p "${'$'}dir"
            pending=$(mktemp "${'$'}dir/.asl-apt-XXXXXXXX")
            trap 'rm -f -- "${'$'}pending"' EXIT
            printf '%s' "$2" > "${'$'}pending"
            chmod 0644 "${'$'}pending"
            mv -fT -- "${'$'}pending" "$1"
        """.trimIndent(), "asl-write-apt", path, text))
    }

    fun install(packages: List<String>) {
        ensureServiceAccount("messagebus", "/nonexistent", "System Message Bus")
        apt("install", "-y", "--no-install-recommends", "--no-remove",
            "-o", "DPkg::Options::=--force-confold", *packages.toTypedArray())
        repairDconfPaths()
    }

    // 用客体视图检查有效文件和执行位。宿主 File.isFile 无法解析 NG 的托管
    // inode 和客体绝对链接。只接受内置清单，绝不把脚本输出直接当成包名。
    private fun missingTools(): List<String> {
        val probe = """
            for tool do
                path=/usr/bin/${'$'}tool
                if [ ! -f "${'$'}path" ] || [ ! -x "${'$'}path" ]; then printf '%s\n' "${'$'}tool"; fi
            done
        """.trimIndent()
        val args = listOf("/bin/sh", "-ec", probe, "asl-check-tools") + maintainerTools.keys
        space.startCommand(args, emptyMap()).use { cmd ->
            cmd.input().close()
            val names = cmd.output().bufferedReader().readLines()
            if (!cmd.await().succeeded() || names.any { it !in maintainerTools })
                throw IOException("无法检查软件包安装工具")
            return names.distinct()
        }
    }

    fun verifyTools() {
        val missing = missingTools()
        if (missing.isNotEmpty()) throw IOException("软件包安装工具不可用 · " + missing.joinToString())
    }

    fun installLocal(file: String) {
        // 旧空间可能缺工具。先单独配置好工具，再让 dpkg 运行本地包的 preinst/postinst。
        // 和本地包一同交给 APT 时，未声明的依赖没有安装次序保证。
        val missing = missingTools()
        if (missing.isNotEmpty()) {
            progress.accept("正在准备安装工具 · " + missing.joinToString())
            install(listOf("--reinstall") + missing.map(maintainerTools::getValue).distinct())
            verifyTools()
        }
        // 用户明确选中本地包时，即使版本相同也要实际重新解包并配置。
        install(listOf("--reinstall", file))
    }

    fun repairDconfPaths() {
        if (space.guestPath("/etc/dconf").isDirectory)
            run(GuestPackages.legacyDirectories(GuestPackages.Resources.DCONF))
    }

    fun ensureServiceAccount(name: String, home: String, description: String) =
        run(GuestPackages.serviceAccount(name, home, description))

    fun repairPythonResources() = run(GuestPackages.legacyDirectories(GuestPackages.Resources.PYTHON))

    // Only reinstall packages which actually shipped a Chinese catalog.
    fun missingChineseCatalogs(owner: Regex): List<String> {
        val info = space.guestPath("/var/lib/dpkg/info")
        return info.listFiles().orEmpty().mapNotNull { file ->
            val name = file.name.removeSuffix(".md5sums")
            if (!file.name.endsWith(".md5sums") ||
                !name.matches(owner)) return@mapNotNull null
            val missing = file.useLines { lines -> lines.any { row ->
                val path = row.substringAfter("  ", "")
                path.startsWith("usr/share/locale/zh_CN/LC_MESSAGES/") &&
                    (path.endsWith(".mo") || path.endsWith(".qm")) && !space.guestPath("/$path").isFile
            } }
            name.takeIf { missing }
        }
    }

    fun clean() = apt("clean")

    private fun apt(vararg arguments: String) = run(listOf(
        "/usr/bin/apt-get", "-o", "Dir::Etc::sourcelist=$SOURCES", "-o", "Dir::Etc::sourceparts=$CACHE/parts",
        "-o", "Dir::Cache::archives=$CACHE/archives",
        "-o", "DPkg::Lock::Timeout=120", "-o", "Acquire::Retries=2",
        "-o", "Acquire::http::Timeout=15", "-o", "Acquire::https::Timeout=15",
        "-o", "Acquire::https::CAInfo=$CACHE/android-system-ca.pem",
        "-o", "DPkg::Path=/usr/local/sbin:/usr/sbin:/sbin:/usr/local/bin:/usr/bin:/bin",
    ) + arguments)

    fun run(command: List<String>) = transaction.run(command)
}
