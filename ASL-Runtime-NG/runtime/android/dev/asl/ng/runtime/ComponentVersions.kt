package dev.asl.ng.runtime

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.asl.ng.driver.venus.VenusDriver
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
    // 普通验收会话仅在该空间有固定版本时覆盖随包 Mesa。显式对照还可选择全局候选或回退版。
    enum class DriverPolicy { FOLLOW_BUNDLED, SPACE_OR_BUNDLED, SPACE_SELECTION }

    private fun acceptance(context: Context) = context.packageName == "dev.asl.ng.acceptance"

    @JvmStatic fun launchPolicy(context: Context) =
        if (acceptance(context)) DriverPolicy.SPACE_OR_BUNDLED else DriverPolicy.FOLLOW_BUNDLED

    enum class Component(val key: String, val label: String, val legacy: String, val archive: String, val files: List<String>) {
        G2("g2", "G2 与 Mesa", "g2-fifo-v1", "asl-components/g2-mesa.bundle",
            listOf("g2.json", "egl.json", "lib/libvulkan_g2.so", "lib/dri/zink_dri.so", "lib/gbm/dri_gbm.so")),
        XWAYLAND("xwayland", "XWayland", "xwayland-24.1.15", "xwayland-24.1.15.bundle",
            listOf("Xwayland", "redirect")),
    }

    // 空间备份可能来自另一台设备。机器型号、系统属性和 /dev/dri 的存在都不足以
    // 证明可用，须由当前应用身份打开真实的渲染节点。探测完立即释放，不缓存 fd。
    private fun canRender(node: String): Boolean = try {
        val fd = Os.open(node, OsConstants.O_RDWR or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
        try {
            val st = Os.fstat(fd)
            OsConstants.S_ISCHR(st.st_mode) && st.st_rdev != 0L
        } finally { Os.close(fd) }
    } catch (_: ErrnoException) { false }

    // 客体 ICD 和配套服务只认签名 APK 的单份清单，不从用户可写目录加载宿主代码。
    // Android 的分屏进程有自己的 Java 缓存，因此空间选择从原子替换的文件即时读取。
    private val venus by lazy { java.util.concurrent.ConcurrentHashMap<String, List<VenusDriver>>() }
    private fun venusCatalog(context: Context): List<VenusDriver> {
        val libs = context.applicationInfo.nativeLibraryDir
        return venus.computeIfAbsent(libs) {
            if (!java.io.File(libs, VenusDriver.SERVER).isFile ||
                !context.packageManager.hasSystemFeature("android.hardware.vulkan.version", 0x00402000))
                return@computeIfAbsent emptyList()
            try {
                context.assets.open("ng-drivers/venus.properties").use { VenusDriver.catalog(it, Path.of(libs)) }
            } catch (e: IOException) {
                android.util.Log.w("NGComponents", "Venus 组件不可用", e)
                emptyList()
            }
        }
    }

    private fun preference(context: Context, space: LinuxSpace.Id, key: String): Path {
        if (!space.distribution().matches(Regex("[a-z][a-z0-9_-]*")) || space.number() < 1)
            throw IOException("无效的图形空间")
        return context.noBackupFilesDir.toPath().resolve("$key-${space.distribution()}-${space.number()}")
    }

    private fun choice(path: Path): String? = try {
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 80)
            Files.readString(path).trim() else null
    } catch (_: java.nio.file.NoSuchFileException) { null }

    @JvmStatic fun graphicsMode(context: Context, space: LinuxSpace.Id, appOverride: String?,
                                available: List<String> = availableDrivers(context)): String {
        fun supported(id: String) = id == "software" || id in available
        if (appOverride != null && supported(appOverride)) return appOverride
        return choice(preference(context, space, "renderer"))?.takeIf(::supported) ?: "auto"
    }

    @JvmStatic fun selectGraphics(context: Context, space: LinuxSpace.Id, mode: String) {
        if (!LinuxSpace.isInstalled(context, space) ||
            (mode != "auto" && mode != "software" && mode !in availableDrivers(context)))
            throw IOException("当前空间无法使用此驱动")
        publish(preference(context, space, "renderer"), listOf(mode))
    }

    @JvmStatic fun forgetGraphics(context: Context, space: LinuxSpace.Id) {
        Files.deleteIfExists(preference(context, space, "renderer"))
        selectDriver(context, space, null)
    }

    @JvmStatic fun availableDrivers(context: Context): List<String> {
        val libs = java.io.File(context.applicationInfo.nativeLibraryDir)
        fun packaged(name: String) = Files.isRegularFile(libs.toPath().resolve(name), LinkOption.NOFOLLOW_LINKS)
        val direct = when {
            packaged("libvulkan_freedreno.so") && canRender("/dev/kgsl-3d0") -> listOf("turnip")
            canRender("/dev/mali0") -> if (packaged("libvulkan_manet.so")) listOf("g2", "manet") else listOf("g2")
            else -> emptyList()
        }
        // 直连优先。新增 Venus 不改变已支持设备的自动选择顺序。
        return if (venusCatalog(context).isEmpty()) direct else direct + "venus"
    }

    /** Device grants come only from an installed driver's APK asset, never
     * from an imported space, its environment or an update archive. */
    class DriverProfile internal constructor(context: Context, requested: String) {
        val id = if (requested == "software") requested else availableDrivers(context).let { supported ->
            if (requested in supported) requested
            else supported.firstOrNull() ?: "software"
        }
        // 各空间只选驱动。Venus 只使用当前 APK 配套的一份 ICD 和宿主服务。
        val venusDriver = if (id == "venus") venusCatalog(context).single() else null
        // Venus 的 Vulkan 使用 vtest，独立的显示反馈和视频设备仍按实际节点选择。
        private val device = if (id == "venus") availableDrivers(context).firstOrNull { it != "venus" } else id
        private val asset = if (device == "turnip") "turnip" else "g2"
        private val props = java.util.Properties().apply {
            context.assets.open("ng-drivers/$asset.properties").use { load(it) }
        }
        private fun field(name: String, pattern: String) =
            props.getProperty(name)?.takeIf { it.matches(Regex(pattern)) }
                ?: throw IOException("驱动设备清单字段无效 $name")
        val renderDevice = if (device == null || device == "software") null else field("renderDevice", "/dev/(?:dri/)?[a-zA-Z0-9_-]+")
        // 只有验证过原生线性 BO 导入的硬件组件才启用按设备协商的显示通道。
        val gbmDeviceChannel = id != "venus" && id != "software" && props.getProperty("gbmDeviceChannel") == "true"
        val renderProvider = props.getProperty("renderProvider")?.let {
            field("renderProvider", "[a-z0-9_-]+[.]so")
        }
        private fun heap(key: String) = props.getProperty(key)?.let {
            field(key, "/dev/dma_heap/[a-zA-Z0-9_-]+")
        }
        val dmaHeap = if (renderDevice == null) null else heap(if (id == "manet") "manetDmaHeap" else "dmaHeap")
        val packagedIcd = when (id) {
            "venus" -> checkNotNull(venusDriver).icd()
            "turnip" -> "libvulkan_freedreno.so"
            "manet" -> "libvulkan_manet.so"
            else -> null
        }
        val apiVersion = venusDriver?.apiVersion() ?: if (id == "turnip") field("apiVersion", "[0-9]+[.][0-9]+[.][0-9]+") else "1.4.363"
        val vulkanIcd = if (id == "venus") "venus.json" else field("vulkanIcd", "[A-Za-z0-9_-]+[.]json")
        val gallium = field("gallium", "[A-Za-z0-9_-]+")
        val videoEnvironment = if (renderDevice == null || id == "venus") null else props.getProperty("videoEnvironment")?.let {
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
        // Turnip 的节点提供库属于 APK 内的独立驱动。共享 Mesa 不含 Mali 的兼容库时，
        // 也不能因此跳过浏览器或 Electron 的受监督启动。
        fun hasRenderProvider() = profile.renderProvider != null || directory.resolve("lib/libng-render.so.1").isFile

        @Throws(IOException::class)
        override fun close() {
            try {
                guard.close()
            } finally {
                try { channel.close() } finally { Files.deleteIfExists(marker) }
            }
            if (Files.exists(SharedComponents.root(context).resolve(".g2-retire"))) {
                locked(context, Component.G2) { root ->
                    // 旧进程留下的重试标记可能来自升级前，不能把其中的旧版本当成本次发布。
                    retireDrivers(context, root, "g2-" + bundledHash(context, Component.G2))
                }
            }
        }
    }

    private fun spaceSelection(root: Path, space: LinuxSpace.Id) =
        DriverBundles.pin(root, space.distribution(), space.number())

    fun installedDrivers(context: Context): List<String> = locked(context, Component.G2) { root ->
        Files.newDirectoryStream(root, "g2-*").use { directories ->
            directories.map { it.fileName.toString() }
                .filter { DriverBundles.managed(it) && SharedComponents.isComplete(root.resolve(it), Component.G2.files) }
                .sorted()
        }
    }

    fun selectedDriver(context: Context, space: LinuxSpace.Id): String? = locked(context, Component.G2) {
        DriverBundles.read(spaceSelection(it, space))
    }

    @JvmStatic fun selectDriver(context: Context, space: LinuxSpace.Id, version: String?) {
        if (version != null) check(context.packageName == "dev.asl.ng.acceptance")
        locked(context, Component.G2) { root ->
            val marker = spaceSelection(root, space)
            if (version == null) Files.deleteIfExists(marker)
            else {
                if (!LinuxSpace.isInstalled(context, space)) throw IOException("空间不可用")
                if (!DriverBundles.managed(version) || !SharedComponents.isComplete(root.resolve(version), Component.G2.files))
                    throw IOException("指定的 Mesa 版本不可用")
                Files.createDirectories(marker.parent)
                publish(marker, listOf(version))
                val staged = DriverBundles.staged(root)
                if (DriverBundles.read(staged) == version) Files.deleteIfExists(staged)
            }
        }
    }

    @JvmStatic @JvmOverloads
    fun acquireDriver(context: Context, space: LinuxSpace.Id,
                      policy: DriverPolicy = launchPolicy(context), graphics: String = "auto"): DriverLease =
        locked(context, Component.G2) { root ->
            val component = Component.G2
            if (policy != DriverPolicy.FOLLOW_BUNDLED) check(acceptance(context))
            val version = if (policy == DriverPolicy.FOLLOW_BUNDLED) null
                else DriverBundles.read(spaceSelection(root, space))
            val directory = if (version != null) {
                val selected = root.resolve(version)
                if (!SharedComponents.isComplete(selected, component.files)) throw IOException("该空间选择的 Mesa 版本不可用")
                selected.toFile()
            } else if (policy == DriverPolicy.SPACE_SELECTION && versions(context, component).isNotEmpty()) {
                SharedComponents.resolve(context, component.key, component.legacy, component.files)
            } else {
                currentBundle(context, root, component)
            }
            val leases = Files.createDirectories(root.resolve(".g2-leases").resolve(directory.name))
            val marker = Files.createTempFile(leases, "session-", ".lock")
            val channel = FileChannel.open(marker, StandardOpenOption.WRITE)
            try {
                DriverLease(directory, DriverProfile(context, graphics), marker, channel, channel.lock(),
                    context.applicationContext)
            } catch (failure: Exception) {
                channel.close()
                Files.deleteIfExists(marker)
                throw failure
            }
        }

    fun reclaimDrivers(context: Context): List<String> = locked(context, Component.G2) { root ->
        check(acceptance(context))
        // 显式清理意味着放弃尚未分配的候选，不能影响其他空间已选用的版本。
        Files.deleteIfExists(DriverBundles.staged(root))
        collectDrivers(context, root, "g2-" + bundledHash(context, Component.G2))
    }

    private fun retireDrivers(context: Context, root: Path, bundled: String) {
        if (!DriverBundles.managed(bundled) || !SharedComponents.isComplete(root.resolve(bundled), Component.G2.files)) return
        try {
            collectDrivers(context, root, bundled)
        } catch (error: IOException) {
            android.util.Log.w("NGComponents", "旧驱动回收将在下次启动重试", error)
        }
    }

    // 自动和手动回收使用同一套引用规则。持锁到扫描完成，避免发布、固定和会话租用彼此穿插。
    private fun collectDrivers(context: Context, root: Path, bundled: String): List<String> {
        val retained = DriverBundles.retained(root, bundled, versions(context, Component.G2), acceptance(context))
        val leases = root.resolve(".g2-leases")
        if (Files.isSymbolicLink(leases)) throw IOException("无效的驱动租约目录")
        val removed = mutableListOf<String>()
        var outstanding = false
        Files.newDirectoryStream(root, "g2-*").use { entries ->
            for (entry in entries) {
                val name = entry.fileName.toString()
                if (!DriverBundles.managed(name) || name in retained ||
                    !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) continue
                if (hasDriverLeases(leases.resolve(name))) {
                    outstanding = true
                } else {
                    removeTree(entry)
                    removed.add(name)
                    android.util.Log.i("NGComponents", "retired driver=$name")
                }
            }
        }
        val pending = root.resolve(".g2-retire")
        if (outstanding) publish(pending, listOf(bundled)) else Files.deleteIfExists(pending)
        return removed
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
            if (component == Component.G2 && driverPolicy != DriverPolicy.SPACE_SELECTION) {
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
            val selection = SharedComponents.selection(context, component.key)
            // 有两条记录说明正在做全局候选或回退对照，普通启动只取 APK 目录，不轮换
            // 这组记录。只有随包单版本时跟随 APK 更新，避免无用旧版本一直被引用。
            val publishDefault = !acceptance(context) || selection.size < 2
            if ((publishDefault && selection.singleOrNull() != version) ||
                !SharedComponents.isComplete(target, component.files)) {
                install(context, root, component, expected, publishDefault = publishDefault, singleVersion = true) {
                    context.assets.open(component.archive)
                }
            }
            retireDrivers(context, root, version)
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
        // 新装验收包也必须先有可回退的随包版本，避免一条候选记录被视作普通发布。
        if (versions(context, Component.G2).isEmpty()) currentBundle(context, root, Component.G2)
        install(context, root, Component.G2, expected) {
            Files.newInputStream(context.filesDir.toPath().resolve("ng-g2-qa-candidate.bundle"))
        }
    }

    /** Stage a verified driver for one space without rotating global versions. */
    internal fun stageSpaceDriver(context: Context, expected: String) = locked(context, Component.G2) { root ->
        check(context.packageName == "dev.asl.ng.acceptance")
        install(context, root, Component.G2, expected, publishDefault = false) {
            Files.newInputStream(context.filesDir.toPath().resolve("ng-space-driver.bundle"))
        }.also { publish(DriverBundles.staged(root), listOf(it)) }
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
