package dev.asl.ng.runtime;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** 客体文件查询及安装目录的元数据处理，路径逐级固定，不借助客体中的符号链接写入。 */
final class GuestFiles {
    private GuestFiles() {}
    private static final String REF = ".ng-ref-";
    private static final Pattern ID = Pattern.compile("[0-9a-f]{16}");
    private static final int FLAGS = OsConstants.O_RDONLY | OsConstants.O_CLOEXEC |
            OsConstants.O_NOFOLLOW | OsConstants.O_NONBLOCK;

    record Regular(LinuxSpace space, String guestPath, String resolvedPath, boolean managed,
                   int mode, int access, long device, long inode) {
        boolean canExecute() { return (access & 1) != 0; }

        byte[] readPrefix(int limit) throws IOException {
            return read(limit, false);
        }

        byte[] readFully(int limit) throws IOException {
            return read(limit, true);
        }

        List<String> readLines(int limit) throws IOException {
            return new String(read(limit, true), StandardCharsets.UTF_8).lines().toList();
        }

        private byte[] read(int limit, boolean entire) throws IOException {
            if (limit < 0 || limit > 1024 * 1024) throw new IOException("读取长度超出限制");
            byte[] result = visit(space, resolvedPath, false, (current, fd, size) -> {
                if (managed != current.managed || device != current.device ||
                        inode != current.inode || mode != current.mode || access != current.access)
                    throw new IOException("客体文件已更换");
                if ((current.access & 4) == 0) throw new IOException("当前用户不可读取此文件");
                if (entire && size > limit) throw new IOException("客体文件过大");
                byte[] data = new byte[(int)Math.min(size, limit)];
                for (int n = 0; n < data.length; ) {
                    int count = Os.read(fd.getFileDescriptor(), data, n, data.length - n);
                    if (count <= 0) throw new IOException("客体文件读取中断");
                    n += count;
                }
                return data;
            });
            if (result == null) throw new IOException("客体文件已移除");
            return result;
        }
    }

    static Regular lookup(LinuxSpace space, String absolute, boolean followLinks) throws IOException {
        return visit(space, absolute, followLinks, (regular, fd, size) -> regular);
    }

    // 只在固定目录描述符上枚举，防止客体把中间目录调换成宿主链接。
    // 仅返回名称，读取内容仍需逐个调用 readPublic 复核类型和权限。
    static List<String> publicDirectories(LinuxSpace space, String... components) throws IOException {
        var pinnedDirs = new ArrayList<ParcelFileDescriptor>();
        try {
            var dir = open(space.guestRoot().getPath(), true);
            pinnedDirs.add(dir);
            for (String name : components) {
                if (!name.matches("[A-Za-z0-9_-]+")) throw new IOException("无效的目录名");
                dir = open(pinned(dir) + "/" + name, true);
                pinnedDirs.add(dir);
            }
            var names = new ArrayList<String>();
            try (var entries = java.nio.file.Files.newDirectoryStream(java.nio.file.Path.of(pinned(dir)))) {
                int count = 0;
                for (var entry : entries) {
                    if (++count > 4096) throw new IOException("客体目录过大");
                    if (java.nio.file.Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        names.add(entry.getFileName().toString());
                }
            }
            names.sort(String::compareTo);
            return names;
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) return List.of();
            throw new IOException("客体目录不可读", e);
        } finally {
            for (var fd : pinnedDirs) fd.close();
        }
    }

    interface Reader<T> {
        T read(Regular current, ParcelFileDescriptor fd, long size) throws IOException, ErrnoException;
    }

    // 归档可能远大于目录扫描允许的一次读取量。固定已经校验过的普通文件，
    // 允许按偏移分段读，不能把某个账号私有的文件发布到全空间语言缓存。
    static <T> T readPublic(LinuxSpace space, String path, Reader<T> reader) throws IOException {
        return visit(space, path, true, (file, fd, size) ->
                (file.mode() & 0004) != 0 && (file.access() & 4) != 0
                        ? reader.read(file, fd, size) : null);
    }

    // Android's public Os API does not expose openat. Pin the parent for every
    // single-component operation and never let the kernel follow a guest link.
    private static String pinned(ParcelFileDescriptor fd) {
        return "/proc/self/fd/" + fd.getFd();
    }

    // 离线组件只带文件，不带它们隐含的父目录。Android 创建的私有目录
    // 留在宿主的 0700 模式，另记客体公共目录的 0755。否则 apt 后装的
    // 头文件即使是 0644，普通用户也无法穿过此前创建的父目录。
    static void publicLayerDirectory(java.nio.file.Path root, java.nio.file.Path relative) throws IOException {
        if (relative.isAbsolute() || relative.toString().isEmpty()) throw new IOException("无效的组件目录");
        var handles = new ArrayList<ParcelFileDescriptor>();
        try {
            var dir = open(root.toString(), true);
            handles.add(dir);
            for (var part : relative) {
                String name = part.toString();
                if (name.equals(".") || name.equals("..")) throw new IOException("无效的组件目录");
                dir = open(pinned(dir) + "/" + name, true);
                handles.add(dir);
            }
            String path = pinned(dir);
            if ((Os.stat(path).st_mode & 07777) != 0700) return;
            // 旧组件用 Files.createDirectory，没有写入客体属性。任何已有
            // 属主、权限或 ACL 都优先，XATTR_CREATE 也防止覆盖并发 chmod。
            for (String key : Os.listxattr(path))
                if (key.startsWith("user.ng.") || key.startsWith("system.posix_acl_")) return;
            Os.setxattr(path, "user.ng.mode.v1",
                    ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0755).array(), 1);
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.EEXIST) throw new IOException("组件目录权限初始化失败", e);
        } finally {
            for (var fd : handles) fd.close();
        }
    }

    private static ParcelFileDescriptor open(String path, boolean directory) throws ErrnoException, IOException {
        StructStat before = Os.lstat(path);
        if (!(directory ? OsConstants.S_ISDIR(before.st_mode) : OsConstants.S_ISREG(before.st_mode)))
            throw new IOException("客体文件类型无效");
        var raw = Os.open(path, FLAGS, 0);
        try {
            StructStat after = Os.fstat(raw);
            if (before.st_dev != after.st_dev || before.st_ino != after.st_ino ||
                    !(directory ? OsConstants.S_ISDIR(after.st_mode) : OsConstants.S_ISREG(after.st_mode)))
                throw new IOException("客体文件已更换");
            return ParcelFileDescriptor.dup(raw);
        } finally {
            Os.close(raw);
        }
    }

    private static <T> T visit(LinuxSpace space, String absolute, boolean followLinks, Reader<T> reader)
            throws IOException {
        if (absolute == null || !absolute.startsWith("/") || absolute.indexOf(0) >= 0 || absolute.length() >= 4096)
            throw new IOException("需要客体绝对路径");
        var parts = new ArrayDeque<>(Arrays.asList(absolute.split("/", -1)));
        var resolved = new ArrayList<String>();
        int links = 0;
        try (var root = open(space.guestRoot().getPath(), true)) {
            var directories = new ArrayList<ParcelFileDescriptor>();
            try {
                while (!parts.isEmpty()) {
                    String name = parts.removeFirst();
                    if (name.isEmpty() || name.equals(".")) continue;
                    if (name.equals("..")) {
                        if (resolved.isEmpty()) return null;
                        resolved.remove(resolved.size() - 1);
                        directories.remove(directories.size() - 1).close();
                        continue;
                    }
                    if (name.equals("ng-inode") && resolved.equals(List.of("var", "lib"))) return null;
                    var parent = directories.isEmpty() ? root : directories.get(directories.size() - 1);
                    String entry = pinned(parent) + "/" + name;
                    StructStat st = Os.lstat(entry);
                    if (OsConstants.S_ISLNK(st.st_mode)) {
                        String link = Os.readlink(entry);
                        if (link.startsWith(REF)) {
                            String token = link.substring(REF.length());
                            if (!parts.isEmpty() || !ID.matcher(token).matches()) return null;
                            resolved.add(name);
                            return managed(space, absolute, "/" + String.join("/", resolved), root, token, reader);
                        }
                        if (!followLinks || ++links > 40) return null;
                        if (link.startsWith("/")) {
                            // Earlier extracts materialised absolute guest links
                            // against the space root. Rebase only a full match
                            // for this root, then walk from its pinned descriptor.
                            String local = space.guestRoot().getAbsolutePath();
                            String canonical = space.guestRoot().getCanonicalPath();
                            if (link.startsWith(local + "/")) link = link.substring(local.length());
                            else if (link.startsWith(canonical + "/")) link = link.substring(canonical.length());
                            while (!directories.isEmpty()) directories.remove(directories.size() - 1).close();
                            resolved.clear();
                        }
                        String[] target = link.split("/", -1);
                        for (int i = target.length - 1; i >= 0; --i) parts.addFirst(target[i]);
                        continue;
                    }
                    if (directories.size() >= 128) throw new IOException("客体文件路径层级过多");
                    resolved.add(name);
                    if (!parts.isEmpty()) {
                        if (!OsConstants.S_ISDIR(st.st_mode)) return null;
                        directories.add(open(entry, true));
                        continue;
                    }
                    if (!OsConstants.S_ISREG(st.st_mode)) return null;
                    try (var fd = open(entry, false)) {
                        st = Os.fstat(fd.getFileDescriptor());
                        int mode = st.st_mode & 07777;
                        var file = new Regular(space, absolute, "/" + String.join("/", resolved), false,
                                mode, (mode >> 6) & 7, st.st_dev, st.st_ino);
                        return reader.read(file, fd, st.st_size);
                    }
                }
                return null;
            } finally {
                for (var fd : directories) fd.close();
            }
        } catch (ErrnoException error) {
            if (error.errno == OsConstants.ENOENT || error.errno == OsConstants.ENOTDIR ||
                    error.errno == OsConstants.ELOOP) return null;
            throw new IOException("无法查询客体文件", error);
        }
    }

    private static <T> T managed(LinuxSpace space, String absolute, String resolved,
                                 ParcelFileDescriptor root, String token, Reader<T> reader)
            throws ErrnoException, IOException {
        try (var varDir = open(pinned(root) + "/var", true);
             var lib = open(pinned(varDir) + "/lib", true);
             var store = open(pinned(lib) + "/ng-inode", true);
             var names = open(pinned(store) + "/names", true);
             var objects = open(pinned(store) + "/objects", true)) {
            String index = pinned(names) + "/" + token;
            String id = Os.readlink(index);
            if (!ID.matcher(id).matches()) throw new IOException("客体对象编号无效");
            try (var fd = open(pinned(objects) + "/" + id, false)) {
                StructStat st = Os.fstat(fd.getFileDescriptor());
                if (st.st_nlink != 1 || !id.equals(Os.readlink(index)))
                    throw new IOException("客体对象索引已改变");
                byte[] owner = Os.getxattr(pinned(fd), "user.ng.owner.v1");
                byte[] bits = Os.getxattr(pinned(fd), "user.ng.mode.v1");
                if (owner.length != 8 || bits.length != 4) throw new IOException("客体对象属性无效");
                var ids = ByteBuffer.wrap(owner).order(ByteOrder.LITTLE_ENDIAN);
                long uid = Integer.toUnsignedLong(ids.getInt()), gid = Integer.toUnsignedLong(ids.getInt());
                int mode = ByteBuffer.wrap(bits).order(ByteOrder.LITTLE_ENDIAN).getInt();
                if ((mode & ~07777) != 0) throw new IOException("客体对象权限无效");
                var user = new SpaceAccounts(space).selected();
                int access;
                if (user == null) access = 6 | ((mode & 0111) == 0 ? 0 : 1);
                else if (user.uid() == uid) access = (mode >> 6) & 7;
                else {
                    // Non-owner ACL grants require a live NG permission check.
                    // Do not treat the group's ACL mask as a filesystem grant.
                    try {
                        Os.getxattr(pinned(fd), "user.ng.acl.v1");
                        return null;
                    } catch (ErrnoException e) {
                        if (e.errno != OsConstants.ENODATA) throw e;
                    }
                    access = user.gid() == gid || user.groups().contains(gid) ? (mode >> 3) & 7 : mode & 7;
                }
                return reader.read(new Regular(space, absolute, resolved, true, mode, access,
                        st.st_dev, st.st_ino), fd, st.st_size);
            }
        }
    }
}
