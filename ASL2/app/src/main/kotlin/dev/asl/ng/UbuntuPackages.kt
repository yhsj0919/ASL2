package dev.asl.ng

import android.content.Context
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.function.Consumer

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
            for package in libc6 libc-bin libc-gconv-modules-extra; do
                version=${'$'}(dpkg-query -W -f='${'$'}{Version}' "${'$'}package" 2>/dev/null) || continue
                printf 'Package: %s\nPin: version %s\nPin-Priority: 1001\n\n' "${'$'}package" "${'$'}version"
            done > "$CACHE/runtime.preferences"
        """.trimIndent()))
        val certificates = space.guestPath("$CACHE/android-system-ca.pem").toPath()
        val system = listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts")
            .map { java.io.File(it) }
            .firstNotNullOfOrNull { directory -> directory.listFiles()?.filter { it.isFile }?.takeIf { it.isNotEmpty() } }
            ?: throw IOException("无法读取 Android 系统 CA")
        val pending = Files.createTempFile(certificates.parent, ".system-ca-", ".pem")
        try {
            Files.newOutputStream(pending).use { output ->
                for (file in system.sortedBy { it.name }) {
                    val bytes = file.readBytes()
                    val pem = bytes.toString(Charsets.US_ASCII).substringBefore("-----END CERTIFICATE-----")
                    if (pem.startsWith("-----BEGIN CERTIFICATE-----")) {
                        output.write((pem + "-----END CERTIFICATE-----\n").toByteArray(Charsets.US_ASCII))
                    }
                }
            }
            if (Files.size(pending) == 0L) throw IOException("Android 系统 CA 为空")
            Files.move(pending, certificates, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
        Files.writeString(space.guestPath(SOURCES).toPath(), """
            Types: deb
            URIs: https://snapshot.ubuntu.com/ubuntu/20261222T000000Z/
            Suites: resolute resolute-updates resolute-security
            Components: main universe restricted multiverse
            Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
            Check-Valid-Until: no
        """.trimIndent() + "\n")
        apt("update", "-o", "APT::Update::Error-Mode=any")
    }

    fun install(packages: List<String>) {
        ensureServiceAccount("messagebus", "/nonexistent", "System Message Bus")
        apt("install", "-y", "--no-install-recommends", "--no-remove",
            "-o", "DPkg::Options::=--force-confold", *packages.toTypedArray())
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

    fun clean() = apt("clean")

    private fun apt(vararg arguments: String) = run(listOf(
        "/usr/bin/apt-get", "-o", "Dir::Etc::sourcelist=$SOURCES", "-o", "Dir::Etc::sourceparts=-",
        "-o", "Dir::Cache::archives=$CACHE/archives", "-o", "APT::Sandbox::User=root",
        "-o", "Dir::Etc::preferences=$CACHE/runtime.preferences",
        "-o", "DPkg::Lock::Timeout=120", "-o", "Acquire::Retries=2",
        "-o", "Acquire::http::Timeout=15", "-o", "Acquire::https::Timeout=15",
        "-o", "Acquire::https::CAInfo=$CACHE/android-system-ca.pem",
        "-o", "DPkg::Path=/usr/local/sbin:/usr/sbin:/sbin:/usr/local/bin:/usr/bin:/bin",
    ) + arguments)

    fun run(command: List<String>) {
        val tail = ArrayDeque<String>()
        val setup = listOf("/usr/bin/bash", "-c", "umask 022; exec \"$@\"", "asl-packages") + command
        val environment = mapOf("DEBIAN_FRONTEND" to "noninteractive", "LC_ALL" to "C",
            "SYSTEMD_OFFLINE" to "1", "NG_NATIVE_PACKAGE_LINKS" to "1")
        space.startCommand(setup, environment).use { process ->
            process.input().close()
            val reader = Thread({
                try {
                    process.output().bufferedReader().useLines { lines -> lines.forEach { line ->
                        synchronized(tail) {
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
            if (!outcome.succeeded()) throw IOException("软件包事务失败 · $outcome\n${synchronized(tail) { tail.joinToString("\n") }}")
        }
    }
}
