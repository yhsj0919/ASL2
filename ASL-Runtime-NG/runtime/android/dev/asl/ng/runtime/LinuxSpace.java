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
        return distribution(context, distro, 1);
    }

    // 桌面窗口与启动它的进程可能不同。必须同时保留发行版和空间编号，
    // 否则重连、X11 或临时测试空间可能误用同发行版 1 号空间的用户和文件。
    public static LinuxSpace distribution(Context context, String distro, int number) {
        if ("ubuntu".equals(distro)) return new LinuxSpace(context, number);
        if (!List.of("debian","fedora","ubuntu24","debian12","arch","void","suse","kali","rockylinux","almalinux","alpine","chimera","gentoo","openwrt").contains(distro)) throw new IllegalArgumentException(distro);
        return new LinuxSpace(context, number, distro);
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
        return createUbuntu(context,reserve,ignored -> {});
    }

    public static int createUbuntu(Context context, java.util.function.IntPredicate reserve,
                                   java.util.function.IntConsumer progress) throws IOException, InterruptedException {
        var layers=GuestImages.prepare(context,"ubuntu",progress);
        synchronized (LinuxSpace.class) {
            int number = 1;
            while (new LinuxSpace(context, number).root.exists()) number++;
            if (!reserve.test(number)) throw new IOException("无法保存新空间的初始化进度");
            new LinuxSpace(context, number).prepareLayers(layers, progress);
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
        Path permissions = destination.resolve(".ng-x11-input-dirs-v1");
        boolean legacy = Files.isRegularFile(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (legacy && Files.isRegularFile(permissions, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        Path layer = Files.createTempDirectory(context.getCacheDir().toPath(), "ng-x11-input-");
        try {
            unpackBundledTar("ubuntu26-x11-input.bundle", layer);
            Files.walkFileTree(layer, new java.nio.file.SimpleFileVisitor<Path>() {
                @Override public java.nio.file.FileVisitResult preVisitDirectory(Path directory,
                        java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    Path relative = layer.relativize(directory);
                    Path target = destination.resolve(relative);
                    if (Files.isSymbolicLink(target)) return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    boolean create = !legacy && Files.notExists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    if (create) Files.createDirectory(target);
                    if (!Files.isDirectory(target, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    // 升级只核对随包组件清单下的公共资源目录，不扫描整个系统，
                    // 不重装用户删除的文件，也不改 /etc 或管理员设置的客体权限。
                    if (create || (legacy && relative.getNameCount() > 2 &&
                            (relative.startsWith("usr/lib") || relative.startsWith("usr/share"))))
                        GuestFiles.publicLayerDirectory(destination, relative);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override public java.nio.file.FileVisitResult visitFile(Path file,
                        java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    if (legacy) return java.nio.file.FileVisitResult.CONTINUE;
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
            if (!legacy) Files.createFile(marker);
            if (Files.notExists(permissions, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                Files.createFile(permissions);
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
        return ComponentVersions.xwayland(context);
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
                case "rockylinux" -> "Rocky Linux 9";
                case "chimera" -> "Chimera Linux 20261103";
                case "gentoo" -> "Gentoo OpenRC 20261227";
                case "openwrt" -> "OpenWrt 24.10.5";
                case "alpine" -> "Alpine Linux 3.25";
                case "almalinux" -> "AlmaLinux 9";
                case "arch" -> "Arch Linux ARM";
                case "void" -> "Void Linux";
                case "suse" -> "openSUSE Tumbleweed";
                case "kali" -> "Kali Linux";
                case "ubuntu24" -> "Ubuntu 24.04";
                case "debian12" -> "Debian 12";
                case "debian" -> "Debian " + number;
                case "fedora" -> "Fedora " + number;
                default -> "Ubuntu " + number;
            };
        }
    }

    /** 只为没有指定语言的空间提供默认值，保留客体的系统配置和符号链接。 */
    public void setFallbackLocale(String locale) throws IOException {
        if (!GuestLocales.valid(locale)) throw new IllegalArgumentException("无效的语言名称");
        writeMetadata(GuestLocales.FALLBACK, locale);
    }

    // 旧镜像常带 localhost。只给本空间的新进程投影主机名，
    // 不覆盖发行版文件，也不改 Android 的全局 UTS 名称。
    private static final String HOST_LABEL = ".ng-space-hostname";
    private static boolean validHost(String s) {
        return s.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");
    }
    public String defaultHostname() {
        String label = name(number);
        if (distro.equals("debian") && label.equals("Debian 1")) label = "Debian 13";
        if (distro.equals("fedora") && label.equals("Fedora 1")) label = "Fedora 43";
        String suffix = label.replaceAll("[^A-Za-z0-9]+", "-").replaceAll("^-|-$", "");
        if (suffix.isEmpty() || suffix.length() > 48) suffix = distro + "-" + number;
        String model = android.os.Build.MODEL.replaceAll("[^A-Za-z0-9]+", "-").replaceAll("^-|-$", "");
        if (model.isEmpty()) model = "Android";
        return model.substring(0, Math.min(model.length(), 62 - suffix.length())).replaceAll("-+$", "") + "-" + suffix;
    }
    public String hostname() {
        try (var input = Files.newInputStream(root.toPath().resolve(HOST_LABEL), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            String value = new String(input.readNBytes(64), java.nio.charset.StandardCharsets.US_ASCII);
            if (validHost(value)) return value;
        } catch (IOException absent) { /* 已有空间按需计算 */ }
        return defaultHostname();
    }
    public void setHostname(String input) throws IOException {
        String value = input.strip();
        if (!value.isEmpty() && !validHost(value))
            throw new IOException("主机名限 1 至 63 个英文字母、数字或连字符，首尾不能是连字符");
        writeMetadata(HOST_LABEL, value);
    }
    String bindHostname(Map<String,String> env, String binds) throws IOException {
        String host = hostname();
        env.put("DDNATV_HOSTNAME", host);
        env.put("HOSTNAME", host);
        Path file = context.getFilesDir().toPath().resolve("ng-host-" + root.getName());
        GuestProcVersion.publish(file, host);
        return file + ":/etc/hostname|" + file + ":/proc/sys/kernel/hostname" +
                (binds.isEmpty() ? "" : "|" + binds);
    }

    public void rename(String name) throws IOException {
        String value = name.strip();
        if (value.isEmpty() || value.length() > 48 || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IOException("请输入 1 至 48 个字符的空间名称");
        }
        writeMetadata(LABEL, value);
    }

    private void writeMetadata(String key, String value) throws IOException {
        synchronized (LinuxSpace.class) {
            requireReady();
            Path label = root.toPath().resolve(key);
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
                removeTree(GuestLocales.cache(this));
                Files.deleteIfExists(procVersionCache());
                Files.deleteIfExists(context.getFilesDir().toPath().resolve("ng-host-" + root.getName()));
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
                prepareLoader(staging, distro);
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

    static void removeTree(Path root) throws IOException {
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

    // 账号数据库必须记录客体存在的登录 shell，不能写入 NG 私有启动器路径。
    String loginShell() {
        return new File(root, "bin/bash").isFile() || new File(root,"usr/bin/bash").isFile()
                ? "/bin/bash" : "/bin/sh";
    }

    private String bootstrapShell() { return MuslBridge.required(root.toPath()) ? ".ng-bridge/usr/bin/bash" : "usr/bin/bash"; }

    public boolean isReady() {
        return new File(root, ".ng-ready").isFile() && new File(root,bootstrapShell()).isFile();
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

    // 仅普通联网进程使用只读名称兼容接口。隔离进程或已接管网络的空间
    // 继续使用自己的设备视图，不将拒绝访问解释成查询宿主网络的请求。
    String interfaceLibrary() {
        return context.getApplicationInfo().nativeLibraryDir + "/libnginterfaces.so";
    }

    String tunLibrary() {
        return context.getApplicationInfo().nativeLibraryDir + "/libngtun.so";
    }

    String networkLibraries() {
        return tunLibrary() + ":" + interfaceLibrary() + ":";
    }

    String sessionPreload(boolean scoped) throws IOException {
        // Graphical applications can spawn PTY children as well. On this
        // Android kernel TCGETS works while libc's TCGETS2 returns EACCES.
        return prepareHook(scoped).getPath() + (scoped ? "" : ":" + terminalCompat.getPath());
    }

    private Path procVersionCache() {
        return context.getCacheDir().toPath().resolve("ng-proc-version-" + root.getName());
    }

    private String withProcVersion(String bindings) {
        // 宿主可直接读取时继续走真实 procfs。只在受限系统上增加更具体的只读绑定。
        var version = new File("/proc/version");
        if (version.isFile() && version.canRead()) return bindings;
        try {
            var kernel = Os.uname();
            return GuestProcVersion.attach(procVersionCache(), bindings, kernel.sysname, kernel.release, kernel.version);
        } catch (IOException | UnsupportedOperationException error) {
            android.util.Log.w("NGProc", "无法准备内核版本视图，继续沿用原有 procfs", error);
            return bindings;
        }
    }

    String withHostDiscovery(String bindings) {
        if (android.os.Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()) {
            bindings += "|" + android.os.Environment.getExternalStorageDirectory().getAbsolutePath() + ":/mnt/android";
        }
        return withProcVersion(bindings + "|" + hostDiscoveryReport() + ":/run/asl-devices.json");
    }

    // 直接调用加载器的工具也由 NG 绑定实际程序，避免验收入口自行维护内部变量。
    // 独立音频探针只需要三个系统目录，不附带用户的共享存储授权。
    public static void bindToolEnvironment(Map<String, String> environment, String executable) {
        bindToolEnvironment(environment, executable, "/proc:/proc|/dev:/dev|/sys:/sys");
    }

    private static void bindToolEnvironment(Map<String, String> environment, String executable, String bindings) {
        environment.put("DDNATV_REAL_EXE", executable);
        environment.put("DDNATV_BINDS", bindings);
        mapAudioEndpoint(environment);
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
        prepare(ignored -> {});
    }

    public void prepare(java.util.function.IntConsumer progress) throws IOException, InterruptedException {
        prepareLayers(isReady() ? null : GuestImages.prepare(context,distro,progress), progress);
    }

    private void prepareLayers(java.util.List<Path> layers, java.util.function.IntConsumer progress) throws IOException, InterruptedException {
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
                if (layers == null) throw new IOException("空间已删除，请重新选择");
                if (distro.equals("ubuntu")) importImage(layers, progress);
                else importDistribution(layers.get(0), progress);
            }
            // 已导入的旧空间可能先在终端编译，不能等首次打开图形窗口才迁移。
            if (distro.equals("ubuntu") &&
                    Files.isRegularFile(root.toPath().resolve(".ng-x11-input-v2"), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                    Files.notExists(root.toPath().resolve(".ng-x11-input-dirs-v1"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                prepareX11Input();
            prepareLoader(root.toPath(), distro);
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
            prepareInstalledSudo();
            if (capabilities().hostDiscoveryAuthorized() && !Files.isRegularFile(hostDiscoveryReport(),
                    java.nio.file.LinkOption.NOFOLLOW_LINKS))
                setHostDiscoveryAuthorized(true);
        }
    }

    private static void prepareLoader(Path root, String distro) throws IOException {
        // musl 镜像的私有引导程序也通过 ddexec 启动。仅迁移桥内旧 Debian 12
        // 补丁，不能在 musl 根目录上套用 glibc 的历史迁移规则。
        if (MuslBridge.required(root)) {
            root = root.resolve(".ng-bridge");
            distro = "debian12";
        }
        UbuntuLoaderCompatibility.prepare(root, distro, LinuxSpace::preserveLoaderMetadata);
    }

    private static boolean preserveLoaderMetadata(Path source, Path replacement) throws IOException {
        // GLIBC-MIGRATE: 旧版只会写普通文件。遇到硬链接、NG 托管元数据、
        // ACL、文件能力或特殊权限位时保留原件，不能让原子替换拆散链接或丢属性。
        try {
            var current = Os.lstat(source.toString());
            if (!OsConstants.S_ISREG(current.st_mode) || current.st_nlink != 1 ||
                    (current.st_mode & 07000) != 0) return false;
            if (!UbuntuLoaderCompatibility.canMigrateAttributes(replacement, Os.listxattr(source.toString())))
                return false;
            if (replacement != null) {
                var next = Os.lstat(replacement.toString());
                if (!OsConstants.S_ISREG(next.st_mode) || next.st_nlink != 1 ||
                        current.st_uid != next.st_uid || current.st_gid != next.st_gid) return false;
                Os.chmod(replacement.toString(), current.st_mode & 0777);
            }
            return true;
        } catch (ErrnoException error) {
            throw new IOException("无法核对旧加载器文件属性", error);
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

    // The pinned alternate images contain one compressed ARM64 root tree.
    private void importDistribution(Path layer, java.util.function.IntConsumer progress) throws IOException, InterruptedException {
        Path staging=Files.createTempDirectory(context.getFilesDir().toPath(),"ng-image-");
        try (var raw=Files.newInputStream(layer)) {
            UbuntuBackupArchive.extract(raw,staging,true,distro,progress);
            if (MuslBridge.required(staging)) MuslBridge.install(context, staging, progress);
            if (!Files.isRegularFile(staging.resolve(MuslBridge.required(staging) ? ".ng-bridge/usr/bin/bash" : "usr/bin/bash"))) throw new IOException("Missing bash");
            try { prepareLoader(staging, distro); }
            finally { UbuntuLoaderCompatibility.forget(staging); }
            Files.createFile(staging.resolve(".ng-object-mount-v1"));
            Files.createFile(staging.resolve(".ng-ready"));
            Files.move(staging,root.toPath(),StandardCopyOption.ATOMIC_MOVE);
        } finally {
            removeTree(staging);
        }
    }

    private void importImage(java.util.List<Path> layers, java.util.function.IntConsumer progress) throws IOException, InterruptedException {
        File staging = Files.createTempDirectory(context.getFilesDir().toPath(), "ubuntu-import-").toFile();
        try {
            Process unpack = new ProcessBuilder("/system/bin/sh","-c","umask 000; exec /system/bin/tar -xf -")
                    .directory(staging).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
            try {
                GuestImages.ubuntuTar(layers,unpack.getOutputStream(),progress);
                if (unpack.waitFor()!=0) throw new IOException("Ubuntu 镜像解包失败");
            } finally {
                if (unpack.isAlive()) { unpack.destroyForcibly(); unpack.waitFor(); }
            }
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
                prepareLoader(staging.toPath(), distro);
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

    // Package managers can replace a managed executable with an execute-only
    // host inode. Promote it through NG's link operation before guest login.
    public synchronized void prepareInstalledSudo() throws IOException, InterruptedException {
        Path binary = root.toPath().resolve("usr/bin/sudo");
        if (!Files.isRegularFile(binary, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try {
            if ((android.system.Os.lstat(binary.toString()).st_mode & 07777) != 04111) return;
        } catch (android.system.ErrnoException e) { throw new IOException(e); }
        String script = """
                file=/usr/bin/sudo
                test "$(stat -c '%u:%g:%a:%h' "$file")" = 0:0:4111:1
                dir=$(mktemp -d /usr/bin/.ng-install.XXXXXXXX)
                trap 'chmod 4111 "$file"; rm -f "$dir/ref"; rmdir "$dir"' EXIT
                chmod u+r "$file"
                ln "$file" "$dir/ref"
                chmod 4111 "$file"
                test "$(stat -c %a "$file")" = 4111
                """;
        try (var process = startCommand(List.of("/usr/bin/bash", "-ec", script), java.util.Map.of())) {
            String output = new String(process.output().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (!process.await().succeeded()) throw new IOException("托管只执行程序失败 " + output);
        }
    }

    // MUSL-05: shadow-utils 更新 passwd 时需在同一进程内处理锁、备份、改名。
    // 仅 NG 账号管理器调用，普通终端、其他命令及受限会话仍按原 ELF 路径分派。
    GuestExecution.Command startAccountTool(List<String> command) throws IOException {
        if (!MuslBridge.required(root.toPath())) return startCommand(command, java.util.Map.of());
        return startMuslService(command);
    }

    // MUSL-06: 长驻 Unix socket 服务需要自身绑定和接收连接，外部监督路径
    // 可能创建了 socket 节点却未完成客户端握手。仅供宿主显式启动空间服务。
    public GuestExecution.Command startMuslService(List<String> command) throws IOException {
        return startMuslService(command, null);
    }

    // 只为指定服务构建插件视图，原目录不动，服务退出时删除临时副本。
    public GuestExecution.Command startMuslService(List<String> command, java.util.Map.Entry<String,List<String>> plugins) throws IOException {
        return startMuslService(command, plugins, null, null);
    }

    // 前台动态 ELF 直接交给 musl，避免中间 shell 成为信号接收者和 LISTEN_PID。
    GuestExecution.Command startMuslService(List<String> command, java.util.Map.Entry<String,List<String>> plugins,
                                              String cwd, Integer port) throws IOException {
        if (!MuslBridge.required(root.toPath()) || command.isEmpty())
            throw new IOException("需要 musl 空间与服务路径");
        File target = guestPath(command.get(0));
        if (!target.isFile() || !target.canExecute()) throw new IOException("服务不可用 " + command.get(0));
        Launch guest = launch();
        String base = root.getPath();
        String tun = SpaceTun.forSession(context, id());
        var arguments = new ArrayList<>(List.of(guest.arguments()[0],
                // 保持加载器路径与 DDNATV_ROOT 一致，避免 /data/data 和 /data/user/0
                // 两种路径使文件或 socket 被重复映射。
                base + "/lib/ld-musl-aarch64.so.1", base + "/lib/ld-musl-aarch64.so.1", "--library-path",
                base + "/lib:" + base + "/usr/lib", "--preload",
                networkLibraries() + context.getApplicationInfo().nativeLibraryDir + "/libng-musl.so", base + command.get(0)));
        arguments.addAll(command.subList(1, command.size()));
        var process = new ProcessBuilder(arguments).directory(new File(guest.cwd())).redirectErrorStream(true);
        var env = process.environment();
        env.clear();
        for (String entry : guest.environment()) {
            int split = entry.indexOf('=');
            if (!entry.startsWith("LD_")) env.put(entry.substring(0, split), entry.substring(split + 1));
        }
        // 服务无需终端专用绑定。保持 argv 与实际根目录共用同一前缀。
        env.keySet().retainAll(List.of("DDNATV_ROOT", "DDNATV_EXEC", "HOME", "PATH"));
        env.put("DDNATV_REAL_EXE", base + command.get(0));
        env.put("NG_TUN_AUTO", tun);
        if (cwd != null) {
            process.directory(guestPath(cwd));
            env.put("PWD", cwd);
            env.put("USER","root");
            env.put("LOGNAME","root");
            env.put("NG_SESSION_SERVICE","1");
            if (port != null) env.put("NG_SESSION_LISTEN",port.toString());
        }
        if (plugins == null) {
            String binds = bindHostname(env, withProcVersion(""));
            if (!binds.isEmpty()) env.put("DDNATV_BINDS", binds);
            return GuestExecution.start(context, process, null, GuestExecution.Isolation.INHERIT);
        }
        var dir = java.nio.file.Files.createTempDirectory(context.getCacheDir().toPath(), "ng-plugins-");
        var links = new java.util.ArrayList<java.nio.file.Path>();
        java.io.Closeable cleanup = () -> {
            for (var link : links) java.nio.file.Files.deleteIfExists(link);
            java.nio.file.Files.deleteIfExists(dir);
        };
        try {
            for (String name : plugins.getValue()) {
                if (!name.matches("[a-zA-Z0-9_-]+[.]so")) throw new IOException("无效插件名");
                var src = guestPath(plugins.getKey() + "/" + name).toPath();
                if (java.nio.file.Files.isRegularFile(src, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    {
                    var dst = dir.resolve(name);
                    links.add(dst);
                    java.nio.file.Files.copy(src, dst);
                }
            }
            env.put("DDNATV_BINDS", bindHostname(env, withProcVersion(dir + ":" + plugins.getKey())));
            return GuestExecution.start(context, process, cleanup, GuestExecution.Isolation.INHERIT);
        } catch (IOException | RuntimeException e) {
            cleanup.close();
            throw e;
        }
    }

    /**
     * 新建空间的系统包事务需要标准的系统文件默认权限。安卓应用继承的
     * 0077 会把包管理器生成的公共文件也变成 0600，降权验签时读不到。
     * 仅给这一条初始化脚本设定 0022，不改宿主、用户终端或已存在文件，
     * 也不覆盖软件显式请求的 0600 等权限。
     */
    public GuestExecution.Command startPackageSetup(String script) throws IOException {
        return GuestPackages.startScript(this, script);
    }

    // musl 的跨 ABI 执行桥在 gst-plugin-scanner 握手时可能使两端都等待管道。
    // 仅为使用 GStreamer 的媒体会话选择进程内扫描，不改变其他命令或客体配置。
    public java.util.Map<String, String> mediaPluginEnvironment() {
        return MuslBridge.required(root.toPath()) ? java.util.Map.of("GST_REGISTRY_FORK", "no") : java.util.Map.of();
    }

    /** 在客体根目录解释链接，包括绝对路径与 NG 托管文件。不能由 UI 直接跟随宿主链接。 */
    public boolean hasExecutable(String path) {
        try {
            var file = GuestFiles.lookup(this, path, true);
            return file != null && file.canExecute();
        } catch (IOException unavailable) {
            return false;
        }
    }

    /** 读取客体小型文本配置。托管 inode、客体绝对链接和读取权限都由 NG 统一解析。 */
    public List<String> readTextLines(String absolute, int limit) throws IOException {
        var file = GuestFiles.lookup(this, absolute, true);
        if (file == null) throw new java.io.FileNotFoundException(absolute);
        return file.readLines(limit);
    }

    public GuestExecution.Command startCommand(List<String> command, java.util.Map<String, String> additions)
            throws IOException {
        return startCommand(command, additions, GuestExecution.Isolation.INHERIT);
    }

    private GuestExecution.Command startCommand(List<String> command, java.util.Map<String, String> additions,
                                                 GuestExecution.Isolation isolation) throws IOException {
        if (command.isEmpty()) throw new IllegalArgumentException("需要客体命令");
        // MUSL-01: 直接将 musl 目标交给 glibc 会加载错误 ABI。
        // 让私有启动器按 ELF 分派，使用独立 argv 保留引号和空格。
        if (MuslBridge.required(root.toPath()) && !command.get(0).equals("/usr/bin/bash")) {
            var dispatch = new ArrayList<>(List.of("/usr/bin/bash", "-c", "exec \"$@\"", "ng-exec"));
            dispatch.addAll(command);
            command = dispatch;
        }
        if (isolation != GuestExecution.Isolation.INHERIT && additions.keySet().stream().anyMatch(
                key -> key.startsWith("NG_SESSION_") || key.startsWith("DDNATV_") || key.startsWith("LD_")))
            throw new IllegalArgumentException("受限命令不能覆盖 NG 的启动器和加载器变量");
        Launch guest = launch();
        File target = guestPath(command.get(0).equals("/usr/bin/bash") ? "/" + bootstrapShell() : command.get(0));
        if (!target.canExecute()) throw new IOException("找不到可执行文件 " + command.get(0));
        var arguments = new ArrayList<>(List.of(guest.arguments()).subList(0, 6));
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
        bindToolEnvironment(environment, target.getPath(), bindHostname(environment, withHostDiscovery(systemBinds())));
        environment.remove("NG_TUN_ENDPOINT");
        environment.remove("NG_TUN_AUTO");
        String network = "";
        if (isolation == GuestExecution.Isolation.INHERIT) {
            environment.put("NG_TUN_AUTO", SpaceTun.forSession(context, id()));
            network = networkLibraries();
        }
        // 离线命令通过 Landlock 单独授权启动器与客体钩子。这里是管道，
        // 无需 PTY 组件。把冒号分隔的两个库当一个路径会在 exec 前报 ENOENT。
        String preload = switch (isolation) {
            case PRIVATE_NAMESPACES, LOCAL_SCOPE, SUPERVISED_TREE -> prepareHook(false).getPath();
            case SCOPED_CHILDREN -> prepareHook(true).getPath();
            case INHERIT, MANAGED_TREE -> network + sessionPreload(false);
        };
        environment.put("LD_PRELOAD", preload);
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

    // 图形入口在构造命令行时只需要宿主启动器。不要为读取这个路径
    // 提前申请网络端点、遍历语言归档和生成终端环境，稍后账号启动会做一次。
    String launchExecutable() {
        if (!isReady()) throw new IllegalStateException("Linux space is not installed");
        return new File(context.getApplicationInfo().nativeLibraryDir, "libddexec.so").getPath();
    }

    public Launch launch() {
        String executable = launchExecutable();
        GuestNetwork.track(context, root.toPath());
        String base = root.getPath();
        String shell = base + "/" + bootstrapShell();
        String bridge = MuslBridge.required(root.toPath()) ? base + "/.ng-bridge" : base;
        String[] arguments = {executable, bridge + "/usr/lib/ld-linux-aarch64.so.1",
            "ld-linux-aarch64.so.1", "--library-path", bridge + "/usr/lib/aarch64-linux-gnu:" + base + "/usr/lib64:" + base + "/usr/lib",
            "--argv0", "bash", shell, "--noprofile", "--norc", "-i"};
        var env = new LinkedHashMap<String, String>();
        env.put("DDNATV_ROOT", base);
        env.put("DDNATV_EXEC", executable);
        env.put("DDNATV_REAL_EXE", shell);
        String tun = SpaceTun.forSession(context, id());
        env.put("NG_TUN_AUTO", tun);
        env.put("LD_PRELOAD", networkLibraries() + objectHook().getPath() + ":" + terminalCompat.getPath());
        try {
            env.put("DDNATV_BINDS", bindHostname(env, withHostDiscovery("/dev/pts:/dev/pts|/dev/tty:/dev/tty|/proc:/proc")));
        } catch (IOException e) {
            throw new IllegalStateException("无法准备空间主机名", e);
        }
        if (new File(root,"usr/lib64/libc.so.6").isFile()) env.put("LD_LIBRARY_PATH",base+"/usr/lib64:"+base+"/usr/lib");
        // 默认目录只供首个 ld.so 使用。重复导出整段 --library-path 会让
        // exec 的系统目录排在 $ORIGIN 前，破坏程序按模块位置查找相邻配置。
        try {
            String suffix = GuestLibraries.discover(this).hostSuffix();
            if (!suffix.isEmpty()) {
                arguments[4] += suffix;
                env.merge("LD_LIBRARY_PATH", suffix.substring(1), (a, b) -> a + ":" + b);
            }
        } catch (IOException error) {
            throw new IllegalStateException("无法解析空间的库依赖路径", error);
        }
        // 动态插件（实测 GStreamer 的 libcamera）在持有 ld.so 锁时初始化
        // LTTng UST，注册线程又会进入加载器。无会话守护进程的空间只做异步
        // 注册，避免首次扫描插件死锁。程序可显式改回自己的注册超时。
        if (new File(root, "usr/lib/aarch64-linux-gnu/liblttng-ust.so.1").isFile()
                || new File(root, "usr/lib64/liblttng-ust.so.1").isFile()
                || new File(root, "usr/lib/liblttng-ust.so.1").isFile())
            env.put("LTTNG_UST_REGISTER_TIMEOUT", "0");
        env.put("SHELL", loginShell());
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
        GuestLocales.attach(this, env);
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

    String guestLocale() { return GuestLocales.configured(this); }
}


