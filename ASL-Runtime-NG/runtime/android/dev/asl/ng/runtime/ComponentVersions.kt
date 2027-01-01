package dev.asl.ng.runtime

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPInputStream

object ComponentVersions {
    /** The caller decides whether this launch should honour an explicit space override. */
    enum class DriverPolicy { FOLLOW_BUNDLED, SPACE_SELECTION }

    enum class Component(val key: String, val label: String, val legacy: String, val archive: String, val files: List<String>) {
        G2("g2", "G2 与 Mesa", "g2-fifo-v1", "asl-components/g2-mesa.bundle",
            listOf("g2.json", "egl.json", "lib/libvulkan_g2.so", "lib/dri/zink_dri.so", "lib/gbm/dri_gbm.so")),
        XWAYLAND("xwayland", "XWayland", "xwayland-24.1.15", "xwayland-24.1.15.bundle",
            listOf("Xwayland", "redirect")),
    }

    /** Device grants come only from an installed driver's APK asset, never
     * from an imported space, its environment or an update archive. */
    class DriverProfile internal constructor(context: Context, driver: Component) {
        private val props = java.util.Properties().apply {
            context.assets.open("ng-drivers/${driver.key}.properties").use { load(it) }
        }
        private fun field(name: String, pattern: String) =
            props.getProperty(name)?.takeIf { it.matches(Regex(pattern)) }
                ?: throw IOException("驱动设备清单字段无效 $name")
        val renderDevice = field("renderDevice", "/dev/(?:dri/)?[a-zA-Z0-9_-]+")
        private fun heap(key: String) = props.getProperty(key)?.let {
            field(key, "/dev/dma_heap/[a-zA-Z0-9_-]+")
        }
        val dmaHeap = heap("dmaHeap")
        val manetDmaHeap = heap("manetDmaHeap")
        val vulkanIcd = field("vulkanIcd", "[A-Za-z0-9_-]+[.]json")
        val gallium = field("gallium", "[A-Za-z0-9_-]+")
        val videoEnvironment = props.getProperty("videoEnvironment")?.let {
            field("videoEnvironment", "ASL_[A-Z0-9_]+")
        }
    }

    class DriverLease internal constructor(
        val directory: java.io.File,
        val profile: DriverProfile,
        private val marker: Path,
        private val channel: FileChannel,
        private val guard: FileLock,
        private val context: Context,
    ) : AutoCloseable {
        @Throws(IOException::class)
        override fun close() {
            try {
                guard.close()
            } finally {
                try { channel.close() } finally { Files.deleteIfExists(marker) }
            }
            if (Files.exists(SharedComponents.root(context).resolve(".g2-retire"))) {
                locked(context, Component.G2) { root ->
                    val published = SharedComponents.selection(context, Component.G2.key).singleOrNull()
                    if (published != null) retireDrivers(root, published)
                }
            }
        }
    }

    private val managedG2 = Regex("g2-(?:[0-9a-f]{64}|fifo-v1)")

    private fun spaceSelection(root: Path, space: LinuxSpace.Id): Path {
        require(space.distribution() in listOf("ubuntu", "debian", "fedora", "ubuntu24", "debian12", "arch", "suse", "kali", "void", "rockylinux", "almalinux", "alpine", "chimera", "gentoo", "openwrt") && space.number() > 0)
        return root.resolve("g2-spaces").resolve("${space.distribution()}-${space.number()}")
    }

    fun installedDrivers(context: Context): List<String> = locked(context, Component.G2) { root ->
        Files.newDirectoryStream(root, "g2-*").use { directories ->
            directories.map { it.fileName.toString() }
                .filter { managedG2.matches(it) && SharedComponents.isComplete(root.resolve(it), Component.G2.files) }
                .sorted()
        }
    }

    private fun readSpaceVersion(marker: Path): String? {
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 80)
            throw IOException("空间驱动版本记录无效")
        return Files.readString(marker).trim().also {
            if (!managedG2.matches(it)) throw IOException("空间驱动版本记录无效")
        }
    }

    fun selectedDriver(context: Context, space: LinuxSpace.Id): String? = locked(context, Component.G2) {
        readSpaceVersion(spaceSelection(it, space))
    }

    @JvmStatic fun selectDriver(context: Context, space: LinuxSpace.Id, version: String?) {
        if (version != null) check(context.packageName == "dev.asl.ng.acceptance")
        locked(context, Component.G2) { root ->
            val marker = spaceSelection(root, space)
            if (version == null) Files.deleteIfExists(marker)
            else {
                if (!LinuxSpace.isInstalled(context, space)) throw IOException("空间不可用")
                if (!managedG2.matches(version) || !SharedComponents.isComplete(root.resolve(version), Component.G2.files))
                    throw IOException("指定的 G2 版本不可用")
                Files.createDirectories(marker.parent)
                publish(marker, listOf(version))
            }
        }
    }

    @JvmStatic @JvmOverloads
    fun acquireDriver(context: Context, space: LinuxSpace.Id,
                      policy: DriverPolicy = DriverPolicy.FOLLOW_BUNDLED): DriverLease =
        locked(context, Component.G2) { root ->
            val component = Component.G2
            if (policy == DriverPolicy.SPACE_SELECTION) check(context.packageName == "dev.asl.ng.acceptance")
            val version = if (policy == DriverPolicy.SPACE_SELECTION)
                readSpaceVersion(spaceSelection(root, space)) else null
            val directory = if (policy == DriverPolicy.FOLLOW_BUNDLED) {
                currentBundle(context, root, component)
            } else if (version == null) {
                SharedComponents.resolve(context, component.key, component.legacy, component.files)
            } else {
                val selected = root.resolve(version)
                if (!SharedComponents.isComplete(selected, component.files)) throw IOException("该空间选择的 G2 版本不可用")
                selected.toFile()
            }
            val leases = Files.createDirectories(root.resolve(".g2-leases").resolve(directory.name))
            val marker = Files.createTempFile(leases, "session-", ".lock")
            val channel = FileChannel.open(marker, StandardOpenOption.WRITE)
            try {
                DriverLease(directory, DriverProfile(context, component), marker, channel, channel.lock(),
                    context.applicationContext)
            } catch (failure: Exception) {
                channel.close()
                Files.deleteIfExists(marker)
                throw failure
            }
        }

    fun reclaimDrivers(context: Context): List<String> = locked(context, Component.G2) { root ->
        val retained = versions(context, Component.G2).toMutableSet()
        val spaces = root.resolve("g2-spaces")
        if (Files.isDirectory(spaces)) {
            Files.newDirectoryStream(spaces).use { entries ->
                for (entry in entries) readSpaceVersion(entry)?.let(retained::add)
            }
        }
        val leases = root.resolve(".g2-leases")
        if (Files.isDirectory(leases)) {
            Files.newDirectoryStream(leases, "g2-*").use { entries ->
                for (entry in entries) {
                    val version = entry.fileName.toString()
                    if (managedG2.matches(version) && hasDriverLeases(entry)) retained.add(version)
                }
            }
        }
        Files.newDirectoryStream(root, "g2-*").use { entries ->
            entries.mapNotNull { entry ->
                val version = entry.fileName.toString()
                if (version == Component.G2.legacy || !managedG2.matches(version) || version in retained) null
                else {
                    removeTree(entry)
                    version
                }
            }
        }
    }

    /** Called under the G2 lock, only after a complete bundle was published.
     * An old running session, including another Android process, keeps its inode tree. */
    private fun retireDrivers(root: Path, published: String) {
        if (!managedG2.matches(published) || !SharedComponents.isComplete(root.resolve(published), Component.G2.files)) return
        val pending = root.resolve(".g2-retire")
        try {
            val pins = root.resolve("g2-spaces")
            if (Files.isDirectory(pins, LinkOption.NOFOLLOW_LINKS)) {
                val name = Regex("(ubuntu|debian|fedora|ubuntu24|debian12|arch|suse|kali|void|rockylinux|almalinux|alpine|chimera|gentoo|openwrt)-[1-9][0-9]*")
                Files.newDirectoryStream(pins).use { files ->
                    for (file in files) if (name.matches(file.fileName.toString()) &&
                        Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file)
                }
            }
            val leases = root.resolve(".g2-leases")
            if (Files.isSymbolicLink(leases)) throw IOException("无效的驱动租约目录")
            var outstanding = false
            Files.newDirectoryStream(root, "g2-*").use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    if (name == published || !managedG2.matches(name) ||
                        !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) continue
                    if (hasDriverLeases(leases.resolve(name))) {
                        outstanding = true
                    } else {
                        removeTree(entry)
                        android.util.Log.i("NGComponents", "retired driver=$name")
                    }
                }
            }
            if (outstanding) publish(pending, listOf(published)) else Files.deleteIfExists(pending)
        } catch (error: IOException) {
            android.util.Log.w("NGComponents", "旧驱动回收将在下次启动重试", error)
        }
    }

    private fun hasDriverLeases(directory: Path): Boolean {
        if (Files.isSymbolicLink(directory)) throw IOException("无效的驱动租约")
        if (!Files.isDirectory(directory)) return false
        var retained = false
        Files.newDirectoryStream(directory, "session-*.lock").use { entries ->
            for (entry in entries) {
                if (Files.isSymbolicLink(entry)) throw IOException("无效的驱动租约文件")
                val channel = try { FileChannel.open(entry, StandardOpenOption.WRITE) }
                    catch (_: java.nio.file.NoSuchFileException) { continue }
                channel.use checkLease@{
                    val guard = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                    if (guard == null) {
                        retained = true
                        return@checkLease
                    }
                    guard.use {
                        // A killed Android host releases its lock before the NG supervisor
                        // has necessarily reaped the guest. Start the grace period on discovery.
                        val now = android.os.SystemClock.elapsedRealtime()
                        val observed = Files.readString(entry).toLongOrNull()
                        if (observed == null || now < observed) {
                            Files.writeString(entry, now.toString())
                            retained = true
                        } else if (now - observed < 30_000) {
                            retained = true
                        } else {
                            Files.deleteIfExists(entry)
                        }
                    }
                }
            }
        }
        if (retained) return true
        Files.deleteIfExists(directory)
        return false
    }

    private fun removeTree(path: Path) {
        Files.walk(path).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    fun versions(context: Context, component: Component): List<String> {
        val selection = SharedComponents.selection(context, component.key)
        if (selection.isNotEmpty()) return selection
        return if (SharedComponents.isComplete(SharedComponents.root(context).resolve(component.legacy), component.files))
            listOf(component.legacy) else emptyList()
    }

    @JvmOverloads
    fun prepare(context: Context, driverPolicy: DriverPolicy = DriverPolicy.FOLLOW_BUNDLED) {
        for (component in Component.entries) {
            if (component == Component.XWAYLAND) {
                xwayland(context)
                continue
            }
            if (component == Component.G2 && driverPolicy == DriverPolicy.FOLLOW_BUNDLED) {
                locked(context, component) { root -> currentBundle(context, root, component) }
                continue
            }
            try {
                SharedComponents.resolve(context, component.key, component.legacy, component.files)
            } catch (_: IOException) {
                installBundled(context, component)
            }
        }
    }

    // X11 的窗口角色由客体 XWayland 和 Android 合成器共同解释。升级 APK
    // 后，老空间也要获得新协议。清单已包含本版（包括手动回退到前一版）
    // 时只读现有目录，不解包，不覆盖回退选择，也不替换运行中的文件。
    @JvmStatic
    fun xwayland(context: Context): java.io.File {
        val component = Component.XWAYLAND
        return locked(context, component) { root ->
            fun resolve() = SharedComponents.resolve(context, component.key, component.legacy, component.files)
            try {
                val expected = bundledHash(context, component)
                val version = "${component.key}-$expected"
                if (version !in versions(context, component) ||
                    !SharedComponents.isComplete(root.resolve(version), component.files)) {
                    install(context, root, component, expected) { context.assets.open(component.archive) }
                }
                resolve()
            } catch (failure: IOException) {
                val previous = try { resolve() } catch (unavailable: IOException) {
                    failure.addSuppressed(unavailable)
                    throw failure
                }
                android.util.Log.w("NGComponents", "沿用上次可用的 XWayland", failure)
                previous
            }
        }
    }

    private fun bundledHash(context: Context, component: Component): String {
        val expected = context.assets.open("asl-components/${component.key}.sha256")
            .bufferedReader(Charsets.US_ASCII).use { it.readText().trim() }
        if (!expected.matches(Regex("[0-9a-f]{64}"))) throw IOException("组件校验值无效")
        return expected
    }

    // The caller holds the component lock until a session owns its lease.
    // Only the small APK manifest is read when a published bundle already matches.
    private fun currentBundle(context: Context, root: Path, component: Component): java.io.File {
        try {
            val expected = bundledHash(context, component)
            val version = "${component.key}-$expected"
            val target = root.resolve(version)
            if (SharedComponents.selection(context, component.key).singleOrNull() != version ||
                !SharedComponents.isComplete(target, component.files)) {
                install(context, root, component, expected, singleVersion = true) { context.assets.open(component.archive) }
            }
            retireDrivers(root, version)
            return target.toFile()
        } catch (failure: IOException) {
            val previous = try {
                SharedComponents.resolve(context, component.key, component.legacy, component.files)
            } catch (unavailable: IOException) {
                failure.addSuppressed(unavailable)
                throw failure
            }
            android.util.Log.w("NGComponents", "保留可用的共享组件 ${previous.name}", failure)
            return previous
        }
    }

    fun installBundled(context: Context, component: Component) = locked(context, component) { root ->
        if (component == Component.G2 && context.packageName != "dev.asl.ng.acceptance")
            return@locked currentBundle(context, root, component).name
        val expected = bundledHash(context, component)
        install(context, root, component, expected) { context.assets.open(component.archive) }
    }

    internal fun rejectCandidateForAcceptance(context: Context, component: Component) = locked(context, component) { root ->
        check(context.packageName == "dev.asl.ng.acceptance")
        install(context, root, component, "0".repeat(64)) { context.assets.open(component.archive) }
    }

    internal fun installG2CandidateForAcceptance(context: Context, expected: String) = locked(context, Component.G2) { root ->
        check(context.packageName == "dev.asl.ng.acceptance")
        install(context, root, Component.G2, expected) {
            Files.newInputStream(context.filesDir.toPath().resolve("ng-g2-qa-candidate.bundle"))
        }
    }

    /** Stage a verified driver for one space without rotating global versions. */
    internal fun stageSpaceDriver(context: Context, expected: String) = locked(context, Component.G2) { root ->
        check(context.packageName == "dev.asl.ng.acceptance")
        install(context, root, Component.G2, expected, publishDefault = false) {
            Files.newInputStream(context.filesDir.toPath().resolve("ng-space-driver.bundle"))
        }
    }

    private fun install(context: Context, root: Path, component: Component, expected: String,
                        publishDefault: Boolean = true, singleVersion: Boolean = false,
                        source: () -> java.io.InputStream): String {
        require(expected.matches(Regex("[0-9a-f]{64}"))) { "组件校验值无效" }
        Files.newDirectoryStream(root, ".${component.key}-pending-*").use { entries ->
            for (entry in entries) removeTree(entry)
        }
        val version = "${component.key}-$expected"
        val target = root.resolve(version)
        if (!SharedComponents.isComplete(target, component.files)) {
            val pending = Files.createTempDirectory(root, ".${component.key}-pending-")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                source().buffered().use { input ->
                    DigestInputStream(input, digest).use { checked ->
                        TarArchiveInputStream(GZIPInputStream(checked)).use { tar ->
                            while (true) {
                                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                                val entry = tar.nextEntry ?: break
                                val name = entry.name.removePrefix("./")
                                val relative = Path.of(name)
                                val path = pending.resolve(relative).normalize()
                                if (relative.isAbsolute || !path.startsWith(pending) || entry.isSymbolicLink || entry.isLink)
                                    throw IOException("组件包路径无效 · $name")
                                if (entry.isDirectory) {
                                    Files.createDirectories(path)
                                } else if (entry.isFile && path != pending) {
                                    Files.createDirectories(path.parent)
                                    Files.copy(tar, path)
                                    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(
                                        if (entry.mode and 73 != 0) "rwxr-xr-x" else "rw-r--r--"))
                                } else throw IOException("不支持的组件条目 · $name")
                            }
                            // Include any archive padding in the hash.
                            while (checked.read() != -1) Unit
                        }
                    }
                }
                if (HexFormat.of().formatHex(digest.digest()) != expected || !SharedComponents.isComplete(pending, component.files))
                    throw IOException("组件校验失败 · ${component.label}")
                Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS))
                    Files.walk(pending).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
            }
        }
        val old = versions(context, component).firstOrNull()
        if (publishDefault && singleVersion) publish(root, component, listOf(version))
        else if (publishDefault && old != version) publish(root, component, listOfNotNull(version, old))
        return version
    }

    fun rollback(context: Context, component: Component): String = locked(context, component) { root ->
        if (component == Component.G2) check(context.packageName == "dev.asl.ng.acceptance")
        val selection = versions(context, component)
        val previous = selection.getOrNull(1) ?: throw IOException("没有可回退的版本")
        if (!SharedComponents.isComplete(root.resolve(previous), component.files)) throw IOException("上一版本不完整")
        publish(root, component, listOf(previous, selection.first()))
        previous
    }

    private fun publish(root: Path, component: Component, versions: List<String>) {
        publish(root.resolve("${component.key}.selection"), versions)
    }

    private fun publish(target: Path, versions: List<String>) {
        val pending = Files.createTempFile(target.parent, ".selection-", ".tmp")
        try {
            Files.writeString(pending, versions.joinToString("\n", postfix = "\n"))
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    private fun <T> locked(context: Context, component: Component, action: (Path) -> T): T {
        val root = SharedComponents.root(context)
        Files.createDirectories(root)
        FileChannel.open(root.resolve(".${component.key}.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            while (true) {
                val guard = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (guard != null) return guard.use { action(root) }
                Thread.sleep(100)
            }
        }
    }
}
