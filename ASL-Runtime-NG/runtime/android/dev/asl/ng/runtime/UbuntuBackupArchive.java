package dev.asl.ng.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import android.system.Os;
import android.system.ErrnoException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

final class UbuntuBackupArchive {
    private record Metadata(Path path, int mode, long uid, long gid,
                            FileTime modified, FileTime accessed, boolean symbolic) {}

    static {
        System.loadLibrary("ngbackup");
    }

    private static native int setLinkTimes(byte[] path, long accessed, long modified);

    private static final String HEADER = ".ng-backup-format";
    private static String format(String distro) {
        return "asl-ng-backup-v1 " + switch (distro) {
            case "ubuntu" -> "ubuntu-26.04";
            case "debian" -> "debian-13";
            case "fedora" -> "fedora-43";
            default -> throw new IllegalArgumentException(distro);
        } + " arm64";
    }

    private record OwnerMap(int sourceUid, int sourceGid, int targetUid, int targetGid) {
        long uid(long archiveUid) { return archiveUid == sourceUid ? targetUid : archiveUid; }
        long gid(long archiveGid) { return archiveGid == sourceGid ? targetGid : archiveGid; }
    }

    static void writeHeader(Path root, String distro, int uid, int gid) throws IOException {
        Path temp = Files.createTempFile(root, ".ng-format-", ".tmp");
        try {
            Files.writeString(temp, format(distro) + "\n" + uid + " " + gid + "\n");
            Files.move(temp, root.resolve(HEADER), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    // The native tar utility cannot read a host-owned file whose owner-read
    // bit is clear. Preserve its original mode in this fallback archive.
    static void writeRestrictedBackup(Path root, Path destination, Path journal) throws IOException {
        var options = LinkOption.NOFOLLOW_LINKS;
        var seenLinks = new java.util.HashMap<Object, String>();
        try (var output = new java.util.zip.GZIPOutputStream(
                     new java.io.BufferedOutputStream(Files.newOutputStream(destination), 128 * 1024));
             var tar = new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(output);
             var paths = Files.walk(root)) {
            tar.setLongFileMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.LONGFILE_POSIX);
            tar.setBigNumberMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.BIGNUMBER_POSIX);
            byte[] buffer = new byte[128 * 1024];
            for (var iterator = paths.iterator(); iterator.hasNext();) {
                LinuxSpace.snapshotCheckpoint();
                Path path = iterator.next();
                var stat = Os.lstat(path.toString());
                if (android.system.OsConstants.S_ISSOCK(stat.st_mode)) continue;
                String relative = root.equals(path) ? "./" : "./" + root.relativize(path);
                var attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, options);
                String first = attrs.isRegularFile() && stat.st_nlink > 1 && attrs.fileKey() != null
                        ? seenLinks.putIfAbsent(attrs.fileKey(), relative) : null;
                byte type;
                if (first != null) type = '1';
                else if (attrs.isSymbolicLink()) type = '2';
                else if (attrs.isDirectory()) type = '5';
                else if (attrs.isRegularFile()) type = '0';
                else throw new IOException("不支持备份此节点类型：" + relative);
                var entry = new org.apache.commons.compress.archivers.tar.TarArchiveEntry(relative, type);
                if (first != null) entry.setLinkName(first);
                if (attrs.isSymbolicLink()) entry.setLinkName(Files.readSymbolicLink(path).toString());
                if (type == '0') entry.setSize(attrs.size());
                entry.setMode(stat.st_mode & 07777);
                entry.setUserId(stat.st_uid);
                entry.setGroupId(stat.st_gid);
                entry.setLastModifiedTime(attrs.lastModifiedTime());
                entry.setLastAccessTime(attrs.lastAccessTime());
                tar.putArchiveEntry(entry);
                if (attrs.isRegularFile() && first == null) {
                    try (var input = openRestricted(root, path, stat.st_mode, journal, destination.getParent())) {
                        for (int count; (count = input.read(buffer)) != -1;) {
                            LinuxSpace.snapshotCheckpoint();
                            tar.write(buffer, 0, count);
                        }
                    }
                }
                tar.closeArchiveEntry();
            }
        } catch (ErrnoException error) {
            throw new IOException("无法读取备份文件", error);
        }
    }

    private static InputStream openRestricted(Path root, Path path, int mode, Path journal, Path staging)
            throws IOException, ErrnoException {
        if ((mode & 0400) != 0) return Files.newInputStream(path);
        Path pending = staging.resolve("backup-mode.pending");
        Files.writeString(pending, (mode & 07777) + "\n" + root.relativize(path),
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.SYNC,
                java.nio.file.StandardOpenOption.WRITE);
        Files.move(pending, journal, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        InputStream input = null;
        try {
            Os.chmod(path.toString(), (mode & 07777) | 0400);
            input = Files.newInputStream(path);
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                repairRestrictedRead(root, journal);
            } catch (IOException failure) {
                if (input != null) input.close();
                throw failure;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        return input;
    }

    static void repairRestrictedRead(Path root, Path journal) throws IOException {
        if (!Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) return;
        String[] saved = Files.readString(journal).split("\n", 2);
        if (saved.length != 2 || !saved[0].matches("[0-9]{1,4}")) throw new IOException("快照权限日志无效");
        int mode = Integer.parseInt(saved[0]);
        if (mode > 07777) throw new IOException("快照权限日志无效");
        Path path = inside(root, root, saved[1]);
        try {
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && path.toRealPath().equals(root.toRealPath().resolve(root.relativize(path))))
                Os.chmod(path.toString(), mode);
        } catch (ErrnoException error) {
            throw new IOException("无法恢复备份文件的原权限", error);
        }
        Files.delete(journal);
    }

    private static OwnerMap ownerMap(Path root, java.util.Set<Path> seen, String distro) throws IOException {
        Path header = root.resolve(HEADER);
        if (!seen.contains(header)) {
            if (!distro.equals("ubuntu")) throw new IOException("备份缺少发行版信息");
            return null; // Historical unversioned Ubuntu NG backup.
        }
        if (!Files.isRegularFile(header, LinkOption.NOFOLLOW_LINKS) || Files.size(header) > 128) {
            throw new IOException("备份头无效");
        }
        var lines = Files.readAllLines(header);
        if (lines.size() != 2 || !format(distro).equals(lines.get(0)) || !lines.get(1).matches("[0-9]{1,10} [0-9]{1,10}")) {
            throw new IOException("不支持此备份版本、发行版或架构");
        }
        String[] owner = lines.get(1).split(" ");
        try {
            var current = Os.lstat(root.toString());
            return new OwnerMap(Integer.parseInt(owner[0]), Integer.parseInt(owner[1]),
                    current.st_uid, current.st_gid);
        } catch (ErrnoException | NumberFormatException e) {
            throw new IOException("备份属主映射无效", e);
        }
    }

    static void extract(InputStream input, Path root, boolean imageLayer) throws IOException {
        extract(input, root, imageLayer, "ubuntu");
    }

    static void extract(InputStream input, Path root, boolean imageLayer, String distro) throws IOException {
        extract(input, root, imageLayer, distro, null);
    }

    static void extract(InputStream input, Path root, boolean imageLayer, String distro,
                        java.util.function.IntConsumer progress) throws IOException {
        var links = new LinkedHashMap<Path, Path>();
        var hardLinks = new LinkedHashMap<Path, Path>();
        var metadata = new ArrayList<Metadata>();
        var seen = new HashSet<Path>();
        long available = imageLayer ? Long.MAX_VALUE : new android.os.StatFs(root.toString()).getAvailableBytes();
        var buffered = new java.io.BufferedInputStream(input);
        try (InputStream gzip = imageLayer && isXz(buffered)
                ? new org.tukaani.xz.XZInputStream(buffered, 131072)
                : new GZIPInputStream(buffered);
             var tar = new TarArchiveInputStream(gzip)) {
            for (var entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                LinuxSpace.snapshotCheckpoint();
                if (!entry.isCheckSumOK()) throw new IOException("归档条目校验失败");
                Path path = inside(root, root, entry.getName());
                if (imageLayer && (path.equals(root.resolve(".ng-ready")) || path.equals(root.resolve(".ng-space-name"))
                        || path.equals(root.resolve(HEADER)) || path.equals(root.resolve("root/.ng-backup-space-label")))) {
                    if (!entry.isFile()) throw new IOException("旧空间标记异常");
                    continue;
                }
                if (!seen.add(path)) throw new IOException("Duplicate backup entry: " + entry.getName());
                if (progress instanceof GuestImages.Progress ui) ui.entries(seen.size());
                metadata.add(new Metadata(path, entry.getMode(), entry.getLongUserId(),
                        entry.getLongGroupId(), entry.getLastModifiedTime(), entry.getLastAccessTime(),
                        entry.isSymbolicLink()));
                if (entry.isDirectory()) {
                    Files.createDirectories(path);
                } else if (entry.isSymbolicLink()) {
                    if (path.equals(root)) throw new IOException("Invalid root link");
                    Path target = Path.of(entry.getLinkName());
                    // Both distro images and space backups can contain guest-absolute symbolic links.
                    if (target.isAbsolute()) {
                        Path guestTarget = target.getRoot().relativize(target.normalize());
                        target = path.getParent().relativize(root.resolve(guestTarget));
                        if (target.toString().isEmpty()) target = Path.of(".");
                    }
                    inside(root, path.getParent(), target.toString());
                    links.put(path, target);
                } else if (entry.isLink()) {
                    if (path.equals(root)) throw new IOException("备份根目录不能是硬链接");
                    hardLinks.put(path, inside(root, root, entry.getLinkName()));
                } else if (entry.isFile() && !entry.isLink() && !entry.isSparse()) {
                    if (path.equals(root)) throw new IOException("Invalid root file");
                    if (entry.getSize() > available) {
                        throw new NgFailure(NgFailure.Operation.SNAPSHOT_RESTORE, NgFailure.Code.NO_SPACE,
                                "可用存储不足，无法恢复备份");
                    }
                    available -= entry.getSize();
                    Files.createDirectories(path.getParent());
                    if (Files.copy(tar, path) != entry.getSize()) throw new IOException("Truncated backup entry");
                } else {
                    throw new IOException("Unsupported backup entry: " + entry.getName());
                }
            }
            // Consume the gzip trailer so corruption is detected before publishing the space.
            gzip.transferTo(java.io.OutputStream.nullOutputStream());
        }
        if (imageLayer) {
            // ROOTFS-02: 无盘系统常将 /var 链到易清空的 /tmp，NG 的 inode 库必须持久化。
            // 只对新镜像的这个精确布局建立独立 /var，不跟随任意链接，不改变备份恢复。
            Path varDir = root.resolve("var");
            Path target = links.get(varDir);
            if (target != null && root.resolve(target).normalize().equals(root.resolve("tmp"))
                    && !Files.exists(varDir, LinkOption.NOFOLLOW_LINKS)) {
                links.remove(varDir);
                metadata.removeIf(item -> item.path().equals(varDir));
                Files.createDirectory(varDir);
            }
            importObjects(root, metadata, hardLinks, links);
            return;
        }
        OwnerMap owner = ownerMap(root, seen, distro);
        // Resolve forward references before creating symbolic links.
        while (!hardLinks.isEmpty()) {
            boolean progressed = false;
            for (var it = hardLinks.entrySet().iterator(); it.hasNext();) {
                LinuxSpace.snapshotCheckpoint();
                var link = it.next();
                if (!Files.isRegularFile(link.getValue(), LinkOption.NOFOLLOW_LINKS)) continue;
                Files.createDirectories(link.getKey().getParent());
                try {
                    Files.createLink(link.getKey(), link.getValue());
                } catch (IOException failure) {
                    throw new IOException("当前 Android 文件系统无法恢复硬链接：" + link.getKey().getFileName(), failure);
                }
                it.remove();
                progressed = true;
            }
            if (!progressed) throw new IOException("备份硬链接目标缺失或形成循环");
        }
        // No symlinks exist while directories and files are written. A link cannot replace a parent.
        for (var e : links.entrySet()) {
            LinuxSpace.snapshotCheckpoint();
            Files.createDirectories(e.getKey().getParent());
            Files.createSymbolicLink(e.getKey(), e.getValue());
        }
        metadata.sort(Comparator.comparingInt((Metadata item) -> item.path().getNameCount()).reversed());
        for (Metadata item : metadata) {
            LinuxSpace.snapshotCheckpoint();
            restoreMetadata(item, owner);
        }
    }

    private static String id() {
        return java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static void importObjects(Path root, ArrayList<Metadata> metadata,
            LinkedHashMap<Path, Path> hardLinks, LinkedHashMap<Path, Path> links) throws IOException {
        Path store = root.resolve("var/lib/ng-inode");
        if (Files.exists(store) || links.keySet().stream().anyMatch(store::startsWith))
            throw new IOException("旧空间的 NG 存储路径已占用");
        Path objects = Files.createDirectories(store.resolve("objects"));
        Path names = Files.createDirectories(store.resolve("names"));
        var ids = new java.util.HashMap<Path, String>();
        var targets = new HashSet<>(hardLinks.values());
        var host = new OwnerMap(0, 0, android.os.Process.myUid(), Os.getgid());
        for (Metadata item : metadata) {
            Path path = item.path();
            if (item.symbolic() || hardLinks.containsKey(path)) continue;
            boolean object = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && (targets.contains(path) || (item.mode() & 06000) != 0 || (item.mode() & 0400) == 0 || item.uid() != 0 || item.gid() != 0);
            if (object) {
                String number = id();
                ids.put(path, number);
                path = Files.move(path, objects.resolve(number));
            }
            boolean ownedDir = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    && ((item.mode() & 0700) != 0700 || item.uid() != 0 || item.gid() != 0);
            if (object || ownedDir) {
                try {
                    var bytes = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    bytes.putInt((int)item.uid()).putInt((int)item.gid());
                    Os.setxattr(path.toString(), "user.ng.owner.v1", bytes.array(), 0);
                    // Verified image layers retain file privilege bits in NG metadata only.
                    Os.setxattr(path.toString(), "user.ng.mode.v1", java.nio.ByteBuffer.allocate(4)
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(item.mode() & (object ? 07777 : 01777)).array(), 0);
                } catch (ErrnoException e) { throw new IOException(e); }
            }
            restoreMetadata(new Metadata(path, object ? 0600 : ownedDir ? 0700 : item.mode() & 01777, 0, 0,
                    item.modified(), item.accessed(), false), host);
        }
        for (var link : hardLinks.entrySet()) {
            String number = ids.get(link.getValue());
            if (number == null) throw new IOException("旧空间硬链接目标缺失");
            ids.put(link.getKey(), number);
        }
        for (var entry : ids.entrySet()) {
            String token = id();
            Files.createSymbolicLink(names.resolve(token), Path.of(entry.getValue()));
            links.put(entry.getKey(), Path.of(".ng-ref-" + token));
        }
        for (var entry : links.entrySet()) Files.createSymbolicLink(entry.getKey(), entry.getValue());
    }

    private static void restoreMetadata(Metadata item, OwnerMap owner) throws IOException {
        String path = item.path().toString();
        if (!item.symbolic()) {
            // Android's attribute view opens the node, which must happen
            // before applying any restrictive archive mode such as 000.
            Files.getFileAttributeView(item.path(), BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                    .setTimes(item.modified(), item.accessed(), null);
        }
        try {
            var current = Os.lstat(path);
            long uid = owner == null ? item.uid() : owner.uid(item.uid());
            long gid = owner == null ? item.gid() : owner.gid(item.gid());
            if (uid != current.st_uid || gid != current.st_gid) {
                if (uid < 0 || uid > Integer.MAX_VALUE
                        || gid < 0 || gid > Integer.MAX_VALUE) {
                    throw new IOException("备份属主或属组超出范围");
                }
                Os.lchown(path, (int) uid, (int) gid);
            }
            if (!item.symbolic()) {
                // Restoring privilege bits from imported documents is unsupported.
                if ((item.mode() & 06000) != 0) throw new IOException("不支持恢复 setuid 或 setgid 位");
                Os.chmod(path, item.mode() & 01777);
            }
        } catch (ErrnoException error) {
            throw new IOException("无法恢复权限或属主属组：" + item.path().getFileName(), error);
        }
        if (item.symbolic()) {
            long atime = item.accessed() == null ? Long.MIN_VALUE
                    : item.accessed().to(java.util.concurrent.TimeUnit.NANOSECONDS);
            long mtime = item.modified() == null ? Long.MIN_VALUE
                    : item.modified().to(java.util.concurrent.TimeUnit.NANOSECONDS);
            int error = setLinkTimes((path + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8), atime, mtime);
            if (error != 0) throw new IOException("无法恢复符号链接时间戳，errno=" + error);
            return;
        }
    }

    private static Path inside(Path root, Path base, String name) throws IOException {
        try {
            Path relative = Path.of(name);
            Path path = base.resolve(relative).normalize();
            if (relative.isAbsolute() || name.isEmpty() || !path.startsWith(root)) {
                throw new IOException("Backup path leaves the space: " + name);
            }
            return path;
        } catch (InvalidPathException e) {
            throw new IOException("Invalid backup path", e);
        }
    }

    private static boolean isXz(java.io.BufferedInputStream input) throws IOException {
        input.mark(6);
        var magic = input.readNBytes(6);
        input.reset();
        return java.util.Arrays.equals(magic, org.tukaani.xz.XZ.HEADER_MAGIC);
    }

    private UbuntuBackupArchive() {}
}
