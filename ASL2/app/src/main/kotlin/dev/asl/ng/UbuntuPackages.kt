package dev.asl.ng

import android.content.Context
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.function.Consumer

// Only for ASL-owned, plain files. Resolve the guest parent, never the leaf.
// A symlink may be an NG inode reference, which only the guest can replace.
internal fun LinuxSpace.publishSpaceFile(path: String, write: (OutputStream) -> Unit) {
    val parent = guestPath(path.substringBeforeLast('/')).toPath()
    val name = path.substringAfterLast('/')
    require(name.isNotEmpty() && name != "." && name != "..")
    val target = parent.resolve(name)
    Files.createDirectories(parent)
    if (Files.isSymbolicLink(target)) throw IOException("拒绝写入符号链接：$name")
    val pending = Files.createTempFile(parent, ".asl-", ".tmp")
    try {
        Files.newOutputStream(pending, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use(write)
        Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(pending)
    }
}

/** Serializes APT operations in one guest across ASL processes. */
internal class UbuntuPackages private constructor(private val space: LinuxSpace, private val progress: Consumer<String>) {
    companion object {
        private const val CACHE = "/var/cache/asl-packages"
        private const val SOURCES = "$CACHE/ubuntu-arm64.sources"

        fun <T> transact(context: Context, space: LinuxSpace, progress: Consumer<String>,
                         work: UbuntuPackages.() -> T): T {
            space.prepare()
            val id = space.id()
            require(id.distribution() == "ubuntu") { "这一软件包入口适用于 Ubuntu" }
            val lock = context.filesDir.toPath().resolve(".asl-package-${id.distribution()}-${id.number()}.lock")
            FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                var waiting = false
                while (true) {
                    val guard = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                    if (guard != null) return guard.use { UbuntuPackages(space, progress).work() }
                    if (!waiting) progress.accept("正在等待该空间的软件包事务")
                    waiting = true
                    Thread.sleep(150)
                }
            }
        }
    }

    fun refresh() {
        Files.createDirectories(space.guestPath("$CACHE/archives/partial").toPath())
        // The image libc and its companion tools belong to the NG loader ABI.
        // Package installation must not upgrade them as an incidental dependency.
        run(listOf("/usr/bin/bash", "-c", """
            set -eu
            pending=$(mktemp "$CACHE/.preferences-XXXXXXXX")
            trap 'rm -f -- "${'$'}pending"' EXIT
            for package in libc6 libc-bin libc-gconv-modules-extra; do
                version=${'$'}(dpkg-query -W -f='${'$'}{Version}' "${'$'}package" 2>/dev/null) || continue
                printf 'Package: %s\nPin: version %s\nPin-Priority: 1001\n\n' "${'$'}package" "${'$'}version"
            done > "${'$'}pending"
            mv -fT -- "${'$'}pending" "$CACHE/runtime.preferences"
        """.trimIndent()))
        val system = listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts")
            .map { java.io.File(it) }
            .firstNotNullOfOrNull { directory -> directory.listFiles()?.filter { it.isFile }?.takeIf { it.isNotEmpty() } }
            ?: throw IOException("无法读取 Android 系统 CA")
        space.publishSpaceFile("$CACHE/android-system-ca.pem") { output ->
            var written = false
            for (file in system.sortedBy { it.name }) {
                val pem = file.readText(Charsets.US_ASCII).substringBefore("-----END CERTIFICATE-----")
                if (pem.startsWith("-----BEGIN CERTIFICATE-----")) {
                    output.write((pem + "-----END CERTIFICATE-----\n").toByteArray(Charsets.US_ASCII))
                    written = true
                }
            }
            if (!written) throw IOException("Android 系统 CA 为空")
        }
        val config = readSources()
        val custom = config.custom.map(AptConfig::validate)
        space.publishSpaceFile(SOURCES) { it.write(config.primary().toByteArray()) }
        space.publishSpaceFile("$CACHE/parts/asl-custom.list") {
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

    // A private Android umask used to leave the two package directories
    // unsearchable for ordinary users. Never descend into local profiles.
    fun repairDconfPaths() {
        if (!space.guestPath("/etc/dconf").isDirectory) return
        run(listOf("/bin/sh", "-ec", """
            [ ! -L /etc/dconf ] || exit 0
            for dir in /etc/dconf /etc/dconf/profile; do
                [ -d "${'$'}dir" ] && [ ! -L "${'$'}dir" ] || continue
                [ "$(stat -c '%u:%a' "${'$'}dir")" = 0:700 ] || continue
                grep -Fqx "${'$'}dir" /var/lib/dpkg/info/ibus.list /var/lib/dpkg/info/libdconf1:arm64.list 2>/dev/null || continue
                if dpkg-statoverride --list "${'$'}dir" >/dev/null; then continue; else
                    [ "$?" -eq 1 ] || continue
                fi
                chmod 0755 "${'$'}dir"
            done
        """.trimIndent()))
    }

    private fun ensureServiceAccount(name: String, home: String, description: String) {
        run(listOf("/usr/bin/bash", "-c", """
            set -eu
            /usr/sbin/groupadd --system --force "$1"
            if ! getent passwd "$1" >/dev/null; then
                /usr/sbin/useradd --system --no-create-home --home-dir "$2" --gid "$1" --shell /usr/sbin/nologin --comment "$3" "$1"
            fi
        """.trimIndent(), "asl-service-account", name, home, description))
    }

    // Older dpkg installs inherited Android's private directory mask. Repair
    // only root-owned package resource directories that have exactly that mask.
    fun repairPythonResources() = run(listOf("/bin/sh", "-ec", """
        for d in /usr/lib/python3 /usr/lib/aarch64-linux-gnu/girepository-1.0; do
            if [ -d "${'$'}d" ] && [ ! -L "${'$'}d" ]; then
                find "${'$'}d" -type d -uid 0 -perm 0700 -exec chmod 0755 {} +
            fi
        done
    """.trimIndent()))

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
        "-o", "Dir::Cache::archives=$CACHE/archives", "-o", "APT::Sandbox::User=root",
        "-o", "Dir::Etc::preferences=$CACHE/runtime.preferences",
        "-o", "DPkg::Lock::Timeout=120", "-o", "Acquire::Retries=2",
        "-o", "Acquire::http::Timeout=15", "-o", "Acquire::https::Timeout=15",
        "-o", "Acquire::https::CAInfo=$CACHE/android-system-ca.pem",
        "-o", "DPkg::Path=/usr/local/sbin:/usr/sbin:/sbin:/usr/local/bin:/usr/bin:/bin",
    ) + arguments)

    fun run(command: List<String>) {
        val tail = ArrayDeque<String>()
        val errors = mutableListOf<String>()
        val setup = listOf("/usr/bin/bash", "-c", "umask 022; exec \"$@\"", "asl-packages") + command
        val environment = mapOf("DEBIAN_FRONTEND" to "noninteractive", "LC_ALL" to "C",
            "SYSTEMD_OFFLINE" to "1", "NG_NATIVE_PACKAGE_LINKS" to "1")
        space.startCommand(setup, environment).use { process ->
            process.input().close()
            val reader = Thread({
                try {
                    process.output().bufferedReader().useLines { lines -> lines.forEach { line ->
                        synchronized(tail) {
                            val message = line.trim()
                            if (errors.size < 3 && (message.startsWith("Exception:") ||
                                    message.startsWith("dpkg: error") || message.startsWith("E:") ||
                                    message.startsWith("error running "))) errors += message
                            if (tail.size == 20) tail.removeFirst()
                            tail.addLast(line)
                        }
                        android.util.Log.i("ASLPackages", line)
                        progress.accept(line)
                    } }
                } catch (_: IOException) {
                    // Cancellation can close the supervised process pipe.
                }
            }, "asl-package-output")
            reader.start()
            val outcome: GuestExecution.Outcome
            try {
                outcome = process.await()
                reader.join()
            } catch (interrupted: InterruptedException) {
                process.stop()
                try { process.await() } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                throw interrupted
            }
            if (!outcome.succeeded()) {
                val details = synchronized(tail) {
                    (errors + tail).distinct().joinToString("\n").replace(space.guestPath("/").absolutePath + "/", "/")
                }
                throw IOException("软件包事务失败 · $outcome\n$details")
            }
        }
    }
}
