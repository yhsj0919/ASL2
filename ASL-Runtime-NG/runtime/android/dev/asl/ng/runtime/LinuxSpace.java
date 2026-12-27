package dev.asl.ng.runtime;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

public final class LinuxSpace {
    private static final java.util.concurrent.locks.ReentrantLock SNAPSHOT_RESTORE =
            new java.util.concurrent.locks.ReentrantLock();
    public record Launch(String executable, String cwd, String[] arguments, String[] environment) {}
    public record Identity(long uid, long gid, List<Long> supplementaryGroups) {
        public Identity(long uid, long gid) { this(uid, gid, List.of()); }
        public Identity { supplementaryGroups = List.copyOf(supplementaryGroups); }
    }
    public record Id(String distribution, int number) {}
    public enum Installation { MISSING, INCOMPLETE, READY }
    public record Capabilities(Id id, Installation installation, boolean persistentFileIdentity,
                               boolean hostDiscoveryAuthorized) {
        public boolean canLaunch() { return installation == Installation.READY; }
    }
    public record HostInfo(String manufacturer, String model, String androidVersion, int sdk, boolean usbHost) {}
    private final Context context;
    private final int number;
    private final File root;
    private final String distro;

    public static LinuxSpace distribution(Context context, String distro) {
        if (!List.of("debian","fedora").contains(distro)) throw new IllegalArgumentException(distro);
        return new LinuxSpace(context,1,distro);
    }
    private final File terminalCompat;

    public LinuxSpace(Context context) {
        this(context, 1);
    }

    public LinuxSpace(Context context, int number) {
        this(context,number,"ubuntu");
    }

    private LinuxSpace(Context context, int number, String distro) {
        this.distro=distro;
        if (number < 1) throw new IllegalArgumentException("Invalid space number");
        this.number = number;
        this.context = context.getApplicationContext();
        String prefix = distro.equals("ubuntu") ? "ubuntu-root" : "ng-" + distro;
        root = new File(this.context.getFilesDir(), number == 1 ? prefix : prefix + "-" + number);
        terminalCompat = new File(this.context.getFilesDir(), "libasl-terminal-compat.so");
    }

    public static List<Integer> installedSpaces(Context context) {
        List<Integer> spaces = new ArrayList<>();
        File[] directories = context.getFilesDir().listFiles();
        if (directories == null) return spaces;
        for (File entry : directories) {
            String name = entry.getName();
            if (name.equals("ubuntu-root")) {
                if (new LinuxSpace(context).isReady()) spaces.add(1);
            } else if (name.matches("ubuntu-root-[2-9]|ubuntu-root-[1-9][0-9]{1,8}")) {
                int number = Integer.parseInt(name.substring("ubuntu-root-".length()));
                if (new LinuxSpace(context, number).isReady()) spaces.add(number);
            }
        }
        spaces.sort(Integer::compareTo);
        return spaces;
    }

    public static int createUbuntu(Context context) throws IOException, InterruptedException {
        return createUbuntu(context, ignored -> true);
    }

    // Reserve the ID under the same lock as image publication. The host can
    // persist its first-run state before an installed space becomes visible.
    public static int createUbuntu(Context context, java.util.function.IntPredicate reserve)
            throws IOException, InterruptedException {
        synchronized (LinuxSpace.class) {
            int number = 1;
            while (new LinuxSpace(context, number).root.exists()) number++;
            if (!reserve.test(number)) throw new IOException("无法保存新空间的初始化进度");
            new LinuxSpace(context, number).prepare();
            return number;
        }
    }


    private boolean usesObjectMount() {
        return Files.isRegularFile(root.toPath().resolve(".ng-object-mount-v1"),
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    File guestRoot() { return root; }

    public File guestPath(String absolute) throws IOException {
        if (absolute == null || !absolute.startsWith("/") || absolute.indexOf(0) >= 0)
            throw new NgFailure(NgFailure.Operation.PATH, NgFailure.Code.INVALID_ARGUMENT, "需要客体绝对路径");
        try {
            File path = new File(root, absolute.substring(1)).getCanonicalFile();
            if (!path.toPath().startsWith(root.getCanonicalFile().toPath()))
                throw new NgFailure(NgFailure.Operation.PATH, NgFailure.Code.ACCESS_DENIED, "路径超出空间");
            return path;
        } catch (IOException error) {
            throw NgFailure.classify(NgFailure.Operation.PATH, error, NgFailure.Code.IO_ERROR);
        }
    }
    void prepareX11Input() throws IOException, InterruptedException {
        if (!distro.equals("ubuntu")) return;
        synchronized (LinuxSpace.class) {
            Path lock = context.getFilesDir().toPath().resolve(".x11-input-install.lock");
            try (var channel = java.nio.channels.FileChannel.open(lock,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                 var guard = channel.lock()) {
                installX11InputLayer(root.toPath());
            }
        }
    }

    private void installX11InputLayer(Path destination) throws IOException, InterruptedException {
        Path marker = destination.resolve(".ng-x11-input-v2");
        if (Files.isRegularFile(marker)) return;
        Path layer = Files.createTempDirectory(context.getCacheDir().toPath(), "ng-x11-input-");
        try {
            unpackBundledTar("ubuntu26-x11-input.bundle", layer);
            Files.walkFileTree(layer, new java.nio.file.SimpleFileVisitor<Path>() {
                @Override public java.nio.file.FileVisitResult preVisitDirectory(Path directory,
                        java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    Path target = destination.resolve(layer.relativize(directory));
                    if (Files.isSymbolicLink(target)) return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    if (!Files.exists(target)) Files.createDirectory(target);
                    if (!Files.isDirectory(target)) return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override public java.nio.file.FileVisitResult visitFile(Path file,
                        java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    // Older offline input bundles contain a dpkg hook for an
                    // unregistered package. APT installs its own hook with ibus.
                    if (layer.relativize(file).toString().equals("usr/share/python3/runtime.d/ibus.rtupdate"))
                        return java.nio.file.FileVisitResult.CONTINUE;
                    Path target = destination.resolve(layer.relativize(file));
                    try {
                        Files.copy(file, target, java.nio.file.LinkOption.NOFOLLOW_LINKS,
                                StandardCopyOption.COPY_ATTRIBUTES);
                    } catch (java.nio.file.FileAlreadyExistsException existing) {
                        // Keep existing distribution files and administrator-installed packages.
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
            Files.createFile(marker);
        } finally {
            removeTree(layer);
        }
    }

    void installInputBridge(File session) throws IOException {
        for (String asset : List.of("x11-ibus.py", "x11_clipboard.py")) {
            try (var source = context.getAssets().open(asset)) {
                Files.copy(source, new File(session, asset).toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    boolean isUbuntu() { return distro.equals("ubuntu"); }

    File sharedGraphicsDirectory() { return new File(context.getFilesDir(), "drivers"); }

    Context context() { return context; }

    static boolean isInstalled(Context context, Id id) {
        return new LinuxSpace(context, id.number(), id.distribution()).isReady();
    }

    File sharedXWayland() throws IOException, InterruptedException {
        synchronized (LinuxSpace.class) {
            Path graphics = sharedGraphicsDirectory().toPath();
            if (!SharedComponents.selection(context, "xwayland").isEmpty())
                return SharedComponents.resolve(context, "xwayland", "xwayland-24.1.15",
                        List.of("Xwayland", "redirect"));
            Path component = graphics.resolve("xwayland-24.1.15");
            if (Files.isExecutable(component.resolve("Xwayland"))
                    && Files.isExecutable(component.resolve("redirect"))) return component.toFile();
            Files.createDirectories(graphics);
            Path pending = Files.createTempDirectory(graphics, ".xwayland-");
            try {
                unpackBundledTar("xwayland-24.1.15.bundle", pending);
                if (!Files.isExecutable(pending.resolve("Xwayland"))
                        || !Files.isExecutable(pending.resolve("redirect"))) {
                    throw new IOException("XWayland 组件缺少可执行文件");
                }
                try {
                    Files.move(pending, component, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException race) {
                    if (!Files.isExecutable(component.resolve("Xwayland"))
                            || !Files.isExecutable(component.resolve("redirect"))) throw race;
                }
                return component.toFile();
            } finally {
                removeTree(pending);
            }
        }
    }

    File sharedGtkPixbuf() throws IOException, InterruptedException {
        synchronized (LinuxSpace.class) {
            Path graphics = sharedGraphicsDirectory().toPath();
            Path component = graphics.resolve("gtk-pixbuf-asl-v2");
            if (Files.isRegularFile(component.resolve("loaders.cache"))) return component.toFile();
            Files.createDirectories(graphics);
            Path pending = Files.createTempDirectory(graphics, ".gtk-pixbuf-");
            try {
                unpackBundledTar("gtk-pixbuf-asl-v2.bundle", pending);
                Path cache = pending.resolve("loaders.cache");
                Files.writeString(cache, Files.readString(cache)
                    .replace("/opt/asl-x11/gtk/", component.toString() + "/"));
                try {
                    Files.move(pending, component, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException race) {
                    if (!Files.isRegularFile(component.resolve("loaders.cache"))) throw race;
                }
                return component.toFile();
            } finally {
                removeTree(pending);
            }
        }
    }

    public void seedMimeCache() throws IOException, InterruptedException {
        Path cache = guestPath("/usr/share/mime/mime.cache").toPath();
        if (Files.isRegularFile(cache) && Files.size(cache) > 0) return;
        Path stock = sharedGtkPixbuf().toPath().resolve("mime/mime.cache");
        if (!Files.isRegularFile(stock) || Files.size(stock) == 0) throw new IOException("缺少基础 MIME 索引");
        Path pending = Files.createTempFile(cache.getParent(), ".mime-cache-", ".tmp");
        try {
            Files.copy(stock, pending, StandardCopyOption.REPLACE_EXISTING);
            Files.setPosixFilePermissions(pending, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            Files.move(pending, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private void unpackBundledTar(String asset, Path destination) throws IOException, InterruptedException {
        Path layer = Files.createTempFile(context.getCacheDir().toPath(), "ng-asset-", ".tar.gz");
        try {
            try (InputStream stream = context.getAssets().open(asset)) {
                Files.copy(stream, layer, StandardCopyOption.REPLACE_EXISTING);
            }
            Process unpack = new ProcessBuilder("/system/bin/sh", "-c",
                    "umask 000; exec /system/bin/tar -xzf \"$1\"", "ng-assets", layer.toString())
                    .directory(destination.toFile()).redirectErrorStream(true).start();
            try (InputStream output = unpack.getInputStream()) {
                String diagnostics = new String(output.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                if (unpack.waitFor() != 0) throw new IOException(asset + "\n" + diagnostics);
            } finally {
                if (unpack.isAlive()) unpack.destroyForcibly();
            }
        } finally {
            Files.deleteIfExists(layer);
        }
    }

    File objectHook() {
        return new File(context.getApplicationInfo().nativeLibraryDir, "libng-hook.so");
    }

    private static boolean hooksMigrated;

    private static synchronized void retireExtractedHooks(Context context) {
        if (hooksMigrated) return;
        // These exact names were generated in the app's private files root
        // from sourceDir.hashCode(). Never scan a space, backup or subfolder.
        var pattern = java.util.regex.Pattern.compile("libng-(?:hook|scoped)(?:--?[0-9]{1,10})?\\.so");
        int count = 0;
        long bytes = 0;
        try (var entries = Files.newDirectoryStream(context.getFilesDir().toPath(), "libng-*.so")) {
            for (Path entry : entries) {
                if (!pattern.matcher(entry.getFileName().toString()).matches()
                        || !Files.isRegularFile(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                try (InputStream input = Files.newInputStream(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    byte[] elf = input.readNBytes(20);
                    if (elf.length != 20 || elf[0] != 127 || elf[1] != 'E' || elf[2] != 'L' || elf[3] != 'F'
                            || elf[4] != 2 || elf[5] != 1 || elf[16] != 3 || elf[17] != 0 ||
                            (elf[18] & 255) != 183 || elf[19] != 0) continue;
                }
                long length = Files.size(entry);
                if (Files.deleteIfExists(entry)) { count++; bytes += length; }
            }
            hooksMigrated = true;
            if (count > 0) android.util.Log.i("NGComponents", "retired hooks=" + count + " bytes=" + bytes);
        } catch (IOException | java.nio.file.DirectoryIteratorException failure) {
            android.util.Log.w("NGComponents", "旧运行库回收将在下次启动重试", failure);
        }
    }

    File prepareHook(boolean scoped) throws IOException {
        // Both ABI entry points are installed by Android with this APK. No
        // per-space copy or writable, path-hash-named version is needed.
        File library = scoped
                ? new File(context.getApplicationInfo().nativeLibraryDir, "libng-scoped.so") : objectHook();
        if (!library.isFile() || library.length() == 0) throw new IOException("缺少 NG 运行库 " + library.getName());
        retireExtractedHooks(context);
        return library;
    }

    private static int availableNumber(Context context, String distro) {
        int number = 1;
        while (new LinuxSpace(context, number, distro).root.exists()) number++;
        return number;
    }

    private static final String LABEL = ".ng-space-name";

    public String name(int number) {
        try {
            return Files.readString(root.toPath().resolve(LABEL));
        } catch (IOException missing) {
            return switch (distro) {
                case "debian" -> "Debian " + number;
                case "fedora" -> "Fedora " + number;
                default -> "Ubuntu " + number;
            };
        }
    }

    public void rename(String name) throws IOException {
        String value = name.strip();
        if (value.isEmpty() || value.length() > 48 || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IOException("请输入 1 至 48 个字符的空间名称");
        }
        synchronized (LinuxSpace.class) {
            requireReady();
            Path label = root.toPath().resolve(LABEL);
            Path temp = Files.createTempFile(root.toPath(), ".ng-name-", ".tmp");
            try {
                Files.writeString(temp, value);
                Files.move(temp, label, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    void requireReady() throws IOException {
        if (!isReady()) throw new IOException("空间未就绪");
    }

    private static Path backupDirectory(Context context) {
        return context.getFilesDir().toPath().resolve("ubuntu-backups");
    }


    public record Backup(String id, String label) {}

    public static List<Backup> backups(Context context) {
        File[] files = backupDirectory(context).toFile().listFiles();
        List<Backup> result = new ArrayList<>();
        if (files == null) return result;
        for (File file : files) {
            String id = file.getName();
            if (!id.matches("[0-9a-f-]{36}")) continue;
            Path path = file.toPath();
            try {
                if (Files.isRegularFile(path.resolve("root.tar.gz"))) {
                    result.add(new Backup(id, Files.readString(path.resolve("label"))));
                }
            } catch (IOException ignored) {
                // Ignore incomplete backup directories.
            }
        }
        result.sort(Comparator.comparing(Backup::label));
        return result;
    }

    public void backup(int number) throws IOException, InterruptedException {
        try (var channel = openBackupLock(); var guard = tryBackupLock(channel)) {
            requireReady();
            UbuntuBackupArchive.repairRestrictedRead(root.toPath(), backupPermissionJournal());
            Path parent = Files.createDirectories(backupDirectory(context));
            String prefix = ".pending-" + root.getName() + "-";
            try (var abandoned = Files.newDirectoryStream(parent, prefix + "*")) {
                for (Path path : abandoned) removeTree(path);
            }
            Path pending = Files.createTempDirectory(parent, prefix);
            try {
                if (!Files.exists(root.toPath().resolve(LABEL))) rename(name(number));
                try {
                    var owner = android.system.Os.lstat(root.getAbsolutePath());
                    UbuntuBackupArchive.writeHeader(root.toPath(), distro, owner.st_uid, owner.st_gid);
                } catch (android.system.ErrnoException failure) {
                    throw new IOException("无法读取空间属主", failure);
                }
                Path output = pending.resolve("root.tar.gz");
                if (usesObjectMount() && Files.isDirectory(root.toPath().resolve("var/lib/ng-inode/objects"))) {
                    InodeBackup.save(root.toPath(), pending);
                    Path index = root.toPath().resolve(".ng-object-attributes-v1");
                    Files.move(pending.resolve(index.getFileName()), index, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    try {
                        tar(output, pending);
                    } finally {
                        Files.deleteIfExists(index);
                    }
                } else tar(output, pending);
                snapshotCheckpoint();
                Files.writeString(pending.resolve("label"), name(number));
                snapshotCheckpoint();
                Files.move(pending, parent.resolve(java.util.UUID.randomUUID().toString()),
                        StandardCopyOption.ATOMIC_MOVE);
            } finally {
                removeTree(pending);
            }
        } catch (IOException error) {
            throw NgFailure.classify(NgFailure.Operation.SNAPSHOT_BACKUP, error, NgFailure.Code.IO_ERROR);
        }
    }

    private java.nio.channels.FileChannel openBackupLock() throws IOException {
        return java.nio.channels.FileChannel.open(root.toPath().resolveSibling("." + root.getName() + ".backup.lock"),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
    }

    private Path backupPermissionJournal() {
        return root.toPath().resolveSibling("." + root.getName() + ".backup-mode");
    }

    private static java.nio.channels.FileLock tryBackupLock(java.nio.channels.FileChannel channel) throws IOException {
        try {
            var lock = channel.tryLock();
            if (lock != null) return lock;
        } catch (java.nio.channels.OverlappingFileLockException ignored) {}
        throw new NgFailure(NgFailure.Operation.SNAPSHOT_BACKUP, NgFailure.Code.BUSY, "该空间正在备份");
    }

    public void delete() throws IOException {
        try (var channel = openBackupLock(); var guard = tryBackupLock(channel)) {
            synchronized (LinuxSpace.class) {
                requireReady();
                SpaceDevices.get(context).revokeAccelerometer(id());
                SpaceDevices.get(context).revokeMicrophone(id());
                // Numbered slots can be reused. Revoke the host grant before releasing this slot.
                setHostDiscoveryAuthorized(false);
                Path path = root.toPath();
                Path trash = path.resolveSibling(".deleted-" + java.util.UUID.randomUUID());
                Files.move(path, trash, StandardCopyOption.ATOMIC_MOVE);
                ComponentVersions.selectDriver(context, id(), null);
                UbuntuLoaderCompatibility.forget(path);
                removeTree(trash);
            }
        }
    }

    public static int restore(Context context, Backup backup) throws IOException {
        try {
            if (!backups(context).contains(backup))
                throw new NgFailure(NgFailure.Operation.SNAPSHOT_RESTORE, NgFailure.Code.NOT_FOUND, "备份不可用");
            Path archive = backupDirectory(context).resolve(backup.id()).resolve("root.tar.gz");
            try (var input = Files.newInputStream(archive)) {
                return restoreSnapshot(context, input);
            }
        } catch (IOException error) {
            throw NgFailure.classify(NgFailure.Operation.SNAPSHOT_RESTORE, error, NgFailure.Code.IO_ERROR);
        }
    }

    public static void exportBackup(Context context, Backup backup, android.net.Uri uri) throws IOException {
        synchronized (LinuxSpace.class) {
            if (!backups(context).contains(backup)) throw new IOException("备份不可用");
            Path archive = backupDirectory(context).resolve(backup.id()).resolve("root.tar.gz");
            try (var output = context.getContentResolver().openOutputStream(uri, "wt")) {
                if (output == null) throw new IOException("无法写入所选文件");
                Files.copy(archive, output);
            }
        }
    }

    public static int restoreDocument(Context context, android.net.Uri uri) throws IOException {
        try {
            try (var input = context.getContentResolver().openInputStream(uri)) {
                if (input == null)
                    throw new NgFailure(NgFailure.Operation.SNAPSHOT_RESTORE, NgFailure.Code.NOT_FOUND, "无法读取所选文件");
                return restoreSnapshot(context, input);
            }
        } catch (IOException | SecurityException error) {
            throw NgFailure.classify(NgFailure.Operation.SNAPSHOT_RESTORE, error, NgFailure.Code.IO_ERROR);
        }
    }

    /** Reads a backup stream without holding the space registry lock during extraction. */
    public static int restoreSnapshot(Context context, InputStream input) throws IOException {
        return restoreSnapshot(context, input, "ubuntu").id().number();
    }

    public static LinuxSpace restoreSnapshot(Context context, InputStream input, String distro) throws IOException {
        if (!List.of("ubuntu", "debian", "fedora").contains(distro))
            throw new NgFailure(NgFailure.Operation.SNAPSHOT_RESTORE, NgFailure.Code.INVALID_ARGUMENT, "不支持此发行版");
        try {
            SNAPSHOT_RESTORE.lockInterruptibly();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw NgFailure.classify(NgFailure.Operation.SNAPSHOT_RESTORE, error, NgFailure.Code.INTERRUPTED);
        }
        try {
            Path lock = context.getFilesDir().toPath().resolve(".ng-snapshot-restore.lock");
            try (var channel = java.nio.channels.FileChannel.open(lock,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                 var guard = channel.lock()) {
                return restoreArchive(context, input, distro);
            } catch (IOException | SecurityException error) {
                throw NgFailure.classify(NgFailure.Operation.SNAPSHOT_RESTORE, error, NgFailure.Code.IO_ERROR);
            }
        } finally {
            SNAPSHOT_RESTORE.unlock();
        }
    }

    static void snapshotCheckpoint() throws java.io.InterruptedIOException {
        if (Thread.currentThread().isInterrupted())
            throw new java.io.InterruptedIOException("快照操作已中断");
    }

    private static LinuxSpace restoreArchive(Context context, InputStream input, String distro) throws IOException {
        Path directory = context.getFilesDir().toPath();
        // The process and file locks exclude all other restorers.
        snapshotCheckpoint();
        try (var abandoned = Files.newDirectoryStream(directory, ".restoring-*")) {
            for (Path path : abandoned) removeTree(path);
        }
        Path staging = Files.createTempDirectory(directory, ".restoring-");
        try {
            try {
                UbuntuBackupArchive.extract(new java.io.FilterInputStream(input) {
                    @Override public int read() throws IOException {
                        snapshotCheckpoint();
                        return super.read();
                    }
                    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                        snapshotCheckpoint();
                        return super.read(buffer, offset, length);
                    }
                    @Override public long skip(long count) throws IOException {
                        snapshotCheckpoint();
                        return super.skip(count);
                    }
                }, staging, false, distro);
                if (!Files.isRegularFile(staging.resolve(".ng-ready"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || !Files.isDirectory(staging.resolve("root"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("文件不是 NG 空间备份");
                validateRestoredMetadata(staging, distro);
                InodeBackup.restore(staging);
            } catch (IOException | java.nio.file.InvalidPathException error) {
                throw NgFailure.classify(NgFailure.Operation.SNAPSHOT_RESTORE, error, NgFailure.Code.INVALID_SNAPSHOT);
            }
            snapshotCheckpoint();
            try {
                UbuntuLoaderCompatibility.prepare(staging, distro);
            } finally {
                UbuntuLoaderCompatibility.forget(staging);
            }
            synchronized (LinuxSpace.class) {
                snapshotCheckpoint();
                int number = availableNumber(context, distro);
                LinuxSpace space = new LinuxSpace(context, number, distro);
                Files.deleteIfExists(space.hostDiscoveryGrant());
                Files.deleteIfExists(space.hostDiscoveryReport());
                ComponentVersions.selectDriver(context, space.id(), null);
                Files.move(staging, space.root.toPath(), StandardCopyOption.ATOMIC_MOVE);
                return space;
            }
        } catch (IOException | RuntimeException failure) {
            try {
                removeTree(staging);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void validateRestoredMetadata(Path staging, String distro) throws IOException {
        var noLinks = java.nio.file.LinkOption.NOFOLLOW_LINKS;
        List<String> libraries = distro.equals("fedora")
                ? List.of("usr/lib/ld-linux-aarch64.so.1", "usr/lib64/libc.so.6")
                : List.of("usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", "usr/lib/aarch64-linux-gnu/libc.so.6");
        for (String directory : distro.equals("fedora") ? List.of("usr", "usr/lib", "usr/lib64")
                : List.of("usr", "usr/lib", "usr/lib/aarch64-linux-gnu")) {
            if (!Files.isDirectory(staging.resolve(directory), noLinks)) {
                throw new IOException("备份中的加载器目录无效");
            }
        }
        for (String library : libraries) {
            if (!Files.isRegularFile(staging.resolve(library), noLinks)) {
                throw new IOException("备份中的加载器文件无效");
            }
        }
        Path label = staging.resolve(LABEL);
        if (Files.exists(label, noLinks) && (!Files.isRegularFile(label, noLinks) || Files.size(label) > 192)) {
            throw new IOException("备份中的空间名称无效");
        }
    }

    private static void removeTree(Path root) throws IOException {
        if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private void tar(Path archive, Path pending) throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("/system/bin/tar", "--anchored", "--no-wildcards"));
        Path root = this.root.toPath();
        // A stopped desktop can leave Unix sockets behind. Their endpoints cannot
        // be restored, but ordinary files alongside them must remain in the archive.
        try (var paths = Files.find(root, Integer.MAX_VALUE,
                (path, attrs) -> attrs.isOther() || (attrs.isRegularFile() && !Files.isReadable(path))
                        || Thread.currentThread().isInterrupted())) {
            for (var it = paths.iterator(); it.hasNext();) {
                snapshotCheckpoint();
                Path path = it.next();
                if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    UbuntuBackupArchive.writeRestrictedBackup(root, archive, backupPermissionJournal());
                    return;
                }
                try {
                    if (android.system.OsConstants.S_ISSOCK(android.system.Os.lstat(path.toString()).st_mode))
                        command.add("--exclude=./" + root.relativize(path));
                } catch (android.system.ErrnoException error) {
                    if (error.errno != android.system.OsConstants.ENOENT) throw new IOException(error);
                }
            }
        }
        command.addAll(List.of("-czf", archive.toString(), "."));
        Path log = pending.resolve("tar.log");
        var process = new ProcessBuilder(command).directory(this.root).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        try {
            if (process.waitFor() != 0) throw new IOException(Files.readString(log));
        } catch (InterruptedException cancellation) {
            process.destroyForcibly();
            while (process.isAlive()) {
                try { process.waitFor(); }
                catch (InterruptedException retry) { cancellation.addSuppressed(retry); }
            }
            throw cancellation;
        } finally {
            Files.deleteIfExists(log);
        }
    }

    public boolean isReady() {
        return new File(root, ".ng-ready").isFile() && new File(root,"usr/bin/bash").isFile();
    }

    public Id id() {
        return new Id(distro, number);
    }

    // Read the installed state without preparing the image, requesting permissions or starting a process.
    public Capabilities capabilities() {
        synchronized (LinuxSpace.class) {
            Installation installation = isReady() ? Installation.READY
                    : root.exists() ? Installation.INCOMPLETE : Installation.MISSING;
            boolean ready = installation == Installation.READY;
            return new Capabilities(id(), installation, ready && usesObjectMount(),
                    ready && Files.isRegularFile(hostDiscoveryGrant(), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        }
    }

    private Path hostDiscoveryGrant() {
        // Host policy lives beside the guest roots. Import and backup streams contain only guest data.
        return context.getFilesDir().toPath().resolve(".ng-host-discovery").resolve(distro + "-" + number);
    }

    private Path hostDiscoveryReport() {
        return hostDiscoveryGrant().resolveSibling(distro + "-" + number + ".json");
    }

    public void refreshHostDiscovery() throws IOException {
        synchronized (LinuxSpace.class) {
            if (capabilities().hostDiscoveryAuthorized()) setHostDiscoveryAuthorized(true);
        }
    }

    private void addDeviceInventory(org.json.JSONObject report) throws org.json.JSONException {
        var usb = new org.json.JSONArray();
        var manager = context.getSystemService(android.hardware.usb.UsbManager.class);
        if (manager != null) for (var device : manager.getDeviceList().values()) {
            var interfaces = new org.json.JSONArray();
            for (int i = 0; i < device.getInterfaceCount(); ++i) {
                var iface = device.getInterface(i);
                interfaces.put(new org.json.JSONObject().put("class", iface.getInterfaceClass())
                        .put("subclass", iface.getInterfaceSubclass()).put("protocol", iface.getInterfaceProtocol()));
            }
            usb.put(new org.json.JSONObject().put("vendorId", device.getVendorId()).put("productId", device.getProductId())
                    .put("name", device.getProductName()).put("interfaces", interfaces));
        }
        var sensors = new org.json.JSONArray();
        var service = context.getSystemService(android.hardware.SensorManager.class);
        if (service != null) for (var sensor : service.getSensorList(android.hardware.Sensor.TYPE_ALL))
            sensors.put(new org.json.JSONObject().put("name", sensor.getName())
                    .put("type", sensor.getStringType()).put("vendor", sensor.getVendor()));
        report.put("updatedAtMs", System.currentTimeMillis()).put("usb", usb).put("sensors", sensors);
    }

    public void setHostDiscoveryAuthorized(boolean authorized) throws IOException {
        synchronized (LinuxSpace.class) {
            requireReady();
            Path grant = hostDiscoveryGrant();
            if (authorized) {
                Files.createDirectories(grant.getParent());
                if (Files.exists(grant, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && !Files.isRegularFile(grant, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("宿主发现授权记录无效");
                Path pending = Files.createTempFile(grant.getParent(), ".host-", ".tmp");
                try {
                    HostInfo info = currentHostInfo();
                    var host = new org.json.JSONObject()
                            .put("manufacturer", info.manufacturer()).put("model", info.model())
                            .put("android", info.androidVersion()).put("sdk", info.sdk())
                            .put("usbHostSupported", info.usbHost());
                    var report = new org.json.JSONObject().put("hostDevelopmentEnabled", true).put("host", host);
                    addDeviceInventory(report);
                    Files.writeString(pending, report + "\n");
                    if (!Files.exists(grant)) Files.createFile(grant);
                    Files.move(pending, hostDiscoveryReport(), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (org.json.JSONException error) {
                    throw new IOException("无法生成宿主信息", error);
                } finally {
                    Files.deleteIfExists(pending);
                }
            } else {
                Files.deleteIfExists(hostDiscoveryReport());
                Files.deleteIfExists(grant);
            }
        }
    }

    public java.util.Optional<HostInfo> hostInfo() {
        synchronized (LinuxSpace.class) {
            if (!capabilities().hostDiscoveryAuthorized()) return java.util.Optional.empty();
            return java.util.Optional.of(currentHostInfo());
        }
    }

    private HostInfo currentHostInfo() {
        return new HostInfo(android.os.Build.MANUFACTURER, android.os.Build.MODEL,
                android.os.Build.VERSION.RELEASE, android.os.Build.VERSION.SDK_INT,
                context.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST));
    }

    String systemBinds() {
        // NativeGuest resolves explicit mounts before its /dev/shm fallback.
        // Keep shared memory local to this space even when /dev is passed through.
        return "/proc:/proc|" + new File(root, "tmp/shm").getAbsolutePath()
                + ":/dev/shm|/dev:/dev|/sys:/sys";
    }

    String sessionPreload(boolean scoped) throws IOException {
        // Graphical applications can spawn PTY children as well. On this
        // Android kernel TCGETS works while libc's TCGETS2 returns EACCES.
        return prepareHook(scoped).getPath() + (scoped ? "" : ":" + terminalCompat.getPath());
    }

    String withHostDiscovery(String bindings) {
        if (android.os.Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()) {
            bindings += "|" + android.os.Environment.getExternalStorageDirectory().getAbsolutePath() + ":/mnt/android";
        }
        return bindings + "|" + hostDiscoveryReport() + ":/run/asl-devices.json";
    }

    public static void mapAudioEndpoint(Map<String, String> environment) {
        String server = environment.get("PULSE_SERVER");
        if (server == null || !server.startsWith("unix:/")) return;
        String socket = server.substring(5);
        if (socket.indexOf('|') >= 0 || socket.indexOf(':') >= 0) return;
        String guest = "/run/ng-audio.sock";
        environment.put("DDNATV_BINDS", environment.getOrDefault("DDNATV_BINDS", "") + "|" + socket + ":" + guest);
        environment.put("PULSE_SERVER", "unix:" + guest);
    }

    // NativeGuest maps /dev/shm to the space's tmp/shm. Recreate the
    // backing directory after tmp cleanup, without following guest links
    // or widening permissions on an existing user-supplied directory.
    private void prepareSharedMemory() throws IOException {
        try (var tmp = GuestRuntimeDirectory.pin(new File(root, "tmp").getPath())) {
            String path = "/proc/self/fd/" + tmp.getFd() + "/shm";
            boolean created = false;
            try {
                Os.mkdir(path, 01777);
                created = true;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EEXIST) throw e;
            }
            try (var shm = GuestRuntimeDirectory.pin(path)) {
                if (created) Os.fchmod(shm.getFileDescriptor(), 01777);
            }
        } catch (ErrnoException e) {
            throw new IOException("无法准备空间共享内存目录", e);
        }
    }

    public void prepare() throws IOException, InterruptedException {
        Path journal = backupPermissionJournal();
        if (Files.exists(journal, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try (var channel = openBackupLock(); var guard = tryBackupLock(channel)) {
                UbuntuBackupArchive.repairRestrictedRead(root.toPath(), journal);
            }
        }
        synchronized (LinuxSpace.class) {
            if (!isReady()) {
                if (root.exists()) throw new IOException("Existing space is incomplete");
                Files.deleteIfExists(hostDiscoveryGrant());
                Files.deleteIfExists(hostDiscoveryReport());
                ComponentVersions.selectDriver(context, id(), null);
                if (distro.equals("ubuntu")) importImage();
                else importDistribution();
            }
            UbuntuLoaderCompatibility.prepare(root.toPath(),distro);
            prepareSharedMemory();
            if (!usesObjectMount()) {
                Files.createDirectories(root.toPath().resolve("var/lib/ng-inode/objects"));
                Files.createDirectories(root.toPath().resolve("var/lib/ng-inode/names"));
                Files.createFile(root.toPath().resolve(".ng-object-mount-v1"));
            }
            prepareHook(false);
            if (!terminalCompat.isFile()) {
                try (InputStream stream = context.getAssets().open("libasl-terminal-compat.so")) {
                    Files.copy(stream, terminalCompat.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            installHostDiscoveryCommand();
            if (capabilities().hostDiscoveryAuthorized() && !Files.isRegularFile(hostDiscoveryReport(),
                    java.nio.file.LinkOption.NOFOLLOW_LINKS))
                setHostDiscoveryAuthorized(true);
        }
    }

    private void installHostDiscoveryCommand() throws IOException {
        Path command = guestPath("/usr/bin/asl-devices").toPath();
        if (Files.exists(command, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        Path pending = Files.createTempFile(command.getParent(), ".asl-devices-", ".tmp");
        try {
            Files.writeString(pending, """
                    #!/bin/bash
                    if { IFS= read -r report </run/asl-devices.json; } 2>/dev/null; then
                        printf '%s\\n' "$report"
                    else
                        printf '%s\\n' '{"hostDevelopmentEnabled":false}'
                    fi
                    """);
            if (!pending.toFile().setExecutable(true, false)) throw new IOException("无法安装 asl-devices");
            Files.move(pending, command, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    // Both pinned ARM64 OCI images have exactly one gzip layer.
    private void importDistribution() throws IOException {
        Path staging=Files.createTempDirectory(context.getFilesDir().toPath(),"ng-image-");
        String digest=distro.equals("debian")
                ? "9ecb652be573c707bd41b8b97f2597c2edd52a5ca421b966f5c8fc8a118ba6ed"
                : "ee310b582aea29892d7c2f01d91e88780f4433a73cc9f29face4eed83ffedf87";
        try (var raw=context.getAssets().open(distro+"-oci.bundle");
             var tar=new org.apache.commons.compress.archivers.tar.TarArchiveInputStream(raw)) {
            for (var entry=tar.getNextEntry();entry!=null;entry=tar.getNextEntry()) {
                if (!entry.getName().equals("blobs/sha256/"+digest)) continue;
                var sha=java.security.MessageDigest.getInstance("SHA-256");
                UbuntuBackupArchive.extract(new java.security.DigestInputStream(tar,sha),staging,true);
                if (!java.util.HexFormat.of().formatHex(sha.digest()).equals(digest))
                    throw new IOException("Image hash mismatch");
                if (!Files.isRegularFile(staging.resolve("usr/bin/bash"))) throw new IOException("Missing bash");
                try { UbuntuLoaderCompatibility.prepare(staging,distro); }
                finally { UbuntuLoaderCompatibility.forget(staging); }
                Files.createFile(staging.resolve(".ng-object-mount-v1"));
                Files.createFile(staging.resolve(".ng-ready"));
                Files.move(staging,root.toPath(),StandardCopyOption.ATOMIC_MOVE);
                return;
            }
            throw new IOException("Missing OCI layer");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        } finally {
            removeTree(staging);
        }
    }

    private void importImage() throws IOException, InterruptedException {
        File staging = Files.createTempDirectory(context.getFilesDir().toPath(), "ubuntu-import-").toFile();
        try {
            File layer = new File(staging, ".ng-image.tar.gz");
            try (InputStream stream = context.getAssets().open("ubuntu.tar.bundle")) {
                Files.copy(stream, layer.toPath());
            }
            // Android app processes inherit a private umask. The root is already
            // app-private, so retain the guest's packaged read and execute bits.
            Process unpack = new ProcessBuilder("/system/bin/sh", "-c",
                    "umask 000; exec /system/bin/tar -xzf \"$1\"", "ng-import", layer.getAbsolutePath())
                    .directory(staging).redirectErrorStream(true).start();
            String diagnostics;
            try (InputStream output = unpack.getInputStream()) {
                diagnostics = new String(output.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            if (unpack.waitFor() != 0) throw new IOException(diagnostics);
            Files.delete(layer.toPath());
            unpackBundledTar("ubuntu26-x11.bundle", staging.toPath());
            installX11InputLayer(staging.toPath());
            sharedXWayland();
            // Android tar drops the sticky bit on the Ubuntu temporary directories.
            for (String name : List.of("tmp", "var/tmp")) {
                Path tmp = staging.toPath().resolve(name);
                if (Files.isDirectory(tmp, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    try { android.system.Os.chmod(tmp.toString(), 01777); }
                    catch (android.system.ErrnoException error) { throw new IOException(error); }
                }
            }
            try {
                UbuntuLoaderCompatibility.prepare(staging.toPath());
            } finally {
                UbuntuLoaderCompatibility.forget(staging.toPath());
            }
            Files.createDirectories(staging.toPath().resolve("var/lib/ng-inode/objects"));
            Files.createDirectories(staging.toPath().resolve("var/lib/ng-inode/names"));
            Files.createFile(staging.toPath().resolve(".ng-object-mount-v1"));
            Files.createFile(new File(staging, ".ng-ready").toPath());
            Files.move(staging.toPath(), root.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | InterruptedException failure) {
            try (var paths = Files.walk(staging.toPath())) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    GuestExecution.Command startSupervised(ProcessBuilder command) throws IOException {
        return GuestExecution.start(context, command);
    }

    /** Complete interrupted inode transactions before starting the scoped process tree.
     * The regular hook owns the same flock, recovery and index validation as the
     * scoped hook, without a supervisor round trip for every directory entry.
     * Neither this launcher nor the browser may clear the marker themselves. */
    void recoverBeforeScopedLaunch(long expectedUid) throws IOException, InterruptedException {
        Path marker = guestPath("/var/lib/ng-inode").toPath().resolve(".pending");
        if (Files.notExists(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        var account = new SpaceAccounts(this).selected();
        var identity = account == null ? new Identity(0, 0)
                : new Identity(account.uid(), account.gid(), account.groups());
        if (expectedUid > 0 && identity.uid() != expectedUid)
            throw new IOException("空间的默认普通用户已变更，请重新打开应用");
        long start = android.os.SystemClock.elapsedRealtime();
        // A no-op runs the inode constructor before main. A concurrent writer
        // can legitimately recreate .pending, so the scoped hook still checks it.
        try (var recovery = startCommandAs(identity, List.of("/usr/bin/true"), Map.of("NG_INODE_PREFLIGHT", "1"))) {
            recovery.input().close();
            // The helper alone always exits successfully. Require confirmation
            // from the hook, after it has retired the marker under the lock.
            boolean ready = false;
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(recovery.output()))) {
                for (String line; (line = reader.readLine()) != null; )
                    if ("NG_INODE_READY".equals(line)) ready = true;
            }
            if (!recovery.await().succeeded() || !ready)
                throw new IOException("空间文件事务恢复失败，请检查存储空间后重试");
        }
        android.util.Log.i("NGGuest", "inode recovery " + id() + " elapsedMs=" +
                (android.os.SystemClock.elapsedRealtime() - start));
    }

    public GuestExecution.Command startCommand(List<String> command, java.util.Map<String, String> additions)
            throws IOException {
        return startCommand(command, additions, GuestExecution.Isolation.INHERIT);
    }

    private GuestExecution.Command startCommand(List<String> command, java.util.Map<String, String> additions,
                                                 GuestExecution.Isolation isolation) throws IOException {
        if (command.isEmpty()) throw new IllegalArgumentException("需要客体命令");
        if (isolation != GuestExecution.Isolation.INHERIT && additions.keySet().stream().anyMatch(
                key -> key.startsWith("NG_SESSION_") || key.startsWith("DDNATV_") || key.startsWith("LD_")))
            throw new IllegalArgumentException("受限命令不能覆盖 NG 的启动器和加载器变量");
        Launch guest = launch();
        File target = guestPath(command.get(0));
        if (!target.canExecute()) throw new IOException("找不到可执行文件 " + command.get(0));
        var arguments = new ArrayList<>(List.of(guest.arguments()).subList(0, 6));
        if (additions.containsKey("PULSE_SERVER")) {
            for (String directory : List.of("/usr/lib/aarch64-linux-gnu/pulseaudio", "/usr/lib64/pulseaudio")) {
                File libraries = guestPath(directory);
                if (libraries.isDirectory()) arguments.set(4, arguments.get(4) + ":" + libraries.getPath());
            }
        }
        arguments.add(command.get(0));
        arguments.add(target.getPath());
        arguments.addAll(command.subList(1, command.size()));
        var process = new ProcessBuilder(arguments).directory(new File(guest.cwd())).redirectErrorStream(true);
        var environment = process.environment();
        environment.clear();
        for (String entry : guest.environment()) {
            int split = entry.indexOf('=');
            environment.put(entry.substring(0, split), entry.substring(split + 1));
        }
        additions.forEach(environment::putIfAbsent);
        environment.put("DDNATV_REAL_EXE", target.getPath());
        environment.put("DDNATV_BINDS", withHostDiscovery(systemBinds()));
        mapAudioEndpoint(environment);
        environment.put("LD_PRELOAD", sessionPreload(isolation == GuestExecution.Isolation.SCOPED_CHILDREN));
        return GuestExecution.start(context, process, null, isolation);
    }

    public GuestExecution.Command startCommandAs(Identity identity, List<String> command,
                                                 java.util.Map<String, String> additions) throws IOException {
        return startCommandAs(identity, command, additions, GuestExecution.Isolation.INHERIT);
    }

    public GuestExecution.Command startCommandAs(Identity identity, List<String> command,
                                                 java.util.Map<String, String> additions,
                                                 GuestExecution.Isolation isolation) throws IOException {
        java.util.Objects.requireNonNull(isolation);
        if (identity == null || !validIdentityNumber(identity.uid()) || !validIdentityNumber(identity.gid())
                || identity.supplementaryGroups().size() > 65536
                || identity.supplementaryGroups().stream().anyMatch(group -> !validIdentityNumber(group)))
            throw new NgFailure(NgFailure.Operation.IDENTITY, NgFailure.Code.INVALID_ARGUMENT, "UID 或 GID 无效");
        var environment = new LinkedHashMap<>(additions);
        environment.put("NG_UID", Long.toString(identity.uid()));
        environment.put("NG_GID", Long.toString(identity.gid()));
        environment.put("NG_GROUPS", identity.supplementaryGroups().stream()
                .map(String::valueOf).collect(java.util.stream.Collectors.joining(",")));
        return startCommand(command, environment, isolation);
    }

    private static boolean validIdentityNumber(long id) {
        return id >= 0 && id < 0xffffffffL;
    }

    public Launch launch() {
        if (!isReady()) throw new IllegalStateException("Linux space is not installed");
        GuestNetwork.track(context, root.toPath());
        String executable = new File(context.getApplicationInfo().nativeLibraryDir, "libddexec.so").getPath();
        String base = root.getPath();
        String shell = base + "/usr/bin/bash";
        String[] arguments = {executable, base + "/usr/lib/ld-linux-aarch64.so.1",
            "ld-linux-aarch64.so.1", "--library-path", base + "/usr/lib/aarch64-linux-gnu:" + base + "/usr/lib64:" + base + "/usr/lib",
            "--argv0", "bash", shell, "--noprofile", "--norc", "-i"};
        var env = new LinkedHashMap<String, String>();
        env.put("DDNATV_ROOT", base);
        env.put("DDNATV_EXEC", executable);
        env.put("DDNATV_REAL_EXE", shell);
        env.put("LD_PRELOAD", objectHook().getPath() + ":" + terminalCompat.getPath());
        env.put("DDNATV_BINDS", withHostDiscovery("/dev/pts:/dev/pts|/dev/tty:/dev/tty|/proc:/proc"));
        if (new File(root,"usr/lib64/libc.so.6").isFile()) env.put("LD_LIBRARY_PATH",base+"/usr/lib64:"+base+"/usr/lib");
        env.put("SHELL", "/bin/bash");
        env.put("HOME", "/root");
        env.put("PWD", "/root");
        env.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        applyLocale(env);
        env.put("TERM", "xterm-256color");
        env.put("PS1", "root:\\W# ");
        return new Launch(executable, base + "/root", arguments,
                env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new));
    }

    void applyLocale(java.util.Map<String,String> env) {
        env.put("LANG", guestLocale());
        String zone = java.util.TimeZone.getDefault().getID();
        try {
            var file = GuestFiles.lookup(this, "/etc/timezone", true);
            if (file != null) {
                String configured = String.join("\n", file.readLines(128)).trim();
                if (java.util.Arrays.asList(java.util.TimeZone.getAvailableIDs()).contains(configured))
                    zone = configured;
            }
        } catch (IOException ignored) {}
        env.put("TZ", guestTimeZone(zone));
    }

    // glibc's internal tzfile open can bypass interposed path resolution.
    // TZif v2+ stores the recurring POSIX rule at the end. Pass the rule
    // (including both DST transitions), never a host path or a fixed offset.
    private String guestTimeZone(String zone) {
        try {
            var file = GuestFiles.lookup(this, "/usr/share/zoneinfo/" + zone, true);
            if (file == null) return zone;
            byte[] data = file.readPrefix(65537);
            int end = data.length - 1;
            if (end < 45 || end >= 65536 || data[end] != '\n' ||
                    data[0] != 'T' || data[1] != 'Z' || data[2] != 'i' || data[3] != 'f' ||
                    data[4] < '2' || data[4] > '4') return zone;
            int start = end;
            while (start > 44 && data[start - 1] != '\n') --start;
            if (start <= 44 || start == end || end - start > 255) return zone;
            String rule = new String(data, start, end - start, java.nio.charset.StandardCharsets.US_ASCII);
            if (rule.matches("(?:[A-Za-z]{3,}|<[A-Za-z0-9+-]{3,}>)[+-]?[0-9][A-Za-z0-9<>.,:+/-]*"))
                return rule;
        } catch (IOException ignored) {}
        return zone;
    }

    String guestLocale() {
        try {
            Path configuration = guestPath("/etc/default/locale").toPath();
            if (Files.isRegularFile(configuration) && Files.size(configuration) <= 4096) {
                for (String line : Files.readAllLines(configuration)) {
                    if (!line.startsWith("LANG=")) continue;
                    String value = line.substring(5).trim().replace("\"", "").replace("'", "");
                    if (value.matches("[a-zA-Z0-9_.@-]{1,63}")) return value;
                }
            }
        } catch (IOException ignored) {}
        return "C.UTF-8";
    }
}


