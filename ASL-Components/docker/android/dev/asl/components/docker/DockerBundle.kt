package dev.asl.components.docker

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.tukaani.xz.XZInputStream

/** 和 prepare.py 共用组件锁及文件白名单，只向客体发送平铺的可执行文件。 */
internal object DockerBundle {
    data class Package(val name: String, val size: Long, val sha: String, val path: String, val files: List<String>)

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    fun packages(input: InputStream): List<Package> = ZipInputStream(input).use { zip ->
        check(zip.nextEntry?.name == "packages.tsv")
        zip.readBytes().decodeToString().lineSequence().filter(String::isNotEmpty).map { line ->
            val fields = line.split('\t')
            Package(fields[0], fields[1].toLong(), fields[2], fields[3], fields.drop(4))
        }.toList().also { check(it.isNotEmpty()) }
    }

    fun valid(file: File, pkg: Package): Boolean {
        if (!file.isFile || file.length() != pkg.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { source ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val size = source.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().hex() == pkg.sha
    }

    // 管道直送客体临时目录，避免在 Android 侧再占用一份约 350 MB 的解压空间。
    fun write(to: OutputStream, adapters: InputStream, archives: Map<Package, File>, progress: (String) -> Unit) {
        val hashes = StringBuilder()
        val tar = TarArchiveOutputStream(to.buffered(128 * 1024))
        fun add(name: String, bytes: Long, input: InputStream) {
            check(name.matches(Regex("[a-z0-9-]+")) && bytes > 0)
            tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes; mode = 493 })
            val hash = MessageDigest.getInstance("SHA-256")
            check(DigestInputStream(input, hash).copyTo(tar, 128 * 1024) == bytes)
            tar.closeArchiveEntry()
            hashes.append(hash.digest().hex()).append("  ").appendLine(name)
        }
        for ((pkg, file) in archives) {
            progress(pkg.name)
            val directory = if (pkg.name.endsWith("-plugin")) "usr/libexec/docker/cli-plugins/" else "usr/bin/"
            val expected = pkg.files.associateBy { directory + it }.toMutableMap()
            ArArchiveInputStream(file.inputStream().buffered()).use { deb ->
                while (true) {
                    val member = deb.nextEntry ?: throw IOException("软件包缺少文件层")
                    if (member.name == "data.tar.xz") break
                }
                TarArchiveInputStream(XZInputStream(deb, 131072)).use { data ->
                    while (expected.isNotEmpty()) {
                        val entry = data.nextEntry ?: throw IOException("软件包缺少可执行文件")
                        val name = expected.remove(entry.name.removePrefix("./")) ?: continue
                        check(entry.isFile && !entry.isLink && !entry.isSymbolicLink)
                        add(name, entry.size, data)
                    }
                }
            }
        }
        progress("NG")
        ZipInputStream(adapters).use { zip ->
            val missing = mutableSetOf("ng-oci", "ng-network", "ng-compose")
            while (true) {
                val entry = zip.nextEntry ?: break
                if (missing.remove(entry.name)) add(entry.name, entry.size, zip)
            }
            check(missing.isEmpty())
        }
        val checksums = hashes.toString().encodeToByteArray()
        tar.putArchiveEntry(TarArchiveEntry("SHA256SUMS").apply { size = checksums.size.toLong() })
        tar.write(checksums)
        tar.closeArchiveEntry()
        // Commons Compress 的 finish() 仅完成归档，底层缓冲仍可能保有最后的清单和结束块。
        tar.close()
    }
}
