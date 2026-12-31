package dev.asl.ng.runtime;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;

/** 同空间、同用户、同图形入口的重叠会话共享 IPC 目录。宿主进程消失时内核释放其共享锁。 */
final class GuestIpcDirectory implements AutoCloseable {
    private static final HashMap<Path, Group> groups = new HashMap<>();
    private record Directory(String name, long device, long inode) {
        // 只用从宿主锁文件读出的固定长度随机标识构造路径，不接收客体提供的路径。
        private static final int LENGTH = 17; // ngi. + UUID 前 13 个字符

        static Directory create(LinuxSpace space, int uid, int gid, FileChannel active) throws IOException {
            var dir = GuestRuntimeDirectory.createIpc(space, uid, gid);
            var entry = new Directory(Path.of(dir.path).getFileName().toString(),
                    dir.created.st_dev, dir.created.st_ino);
            var data = ByteBuffer.allocate(16 + LENGTH).putLong(entry.device).putLong(entry.inode);
            data.put(entry.name.getBytes(java.nio.charset.StandardCharsets.US_ASCII)).flip();
            active.truncate(0).position(0);
            while (data.hasRemaining()) active.write(data);
            return entry;
        }

        static Directory read(FileChannel active) throws IOException {
            var data = ByteBuffer.allocate(16 + LENGTH);
            if (active.size() != data.capacity()) throw new IOException("共享目录记录长度异常");
            while (data.hasRemaining()) if (active.read(data) < 0) throw new IOException("共享目录记录不完整");
            data.flip();
            long dev = data.getLong(), ino = data.getLong();
            String name = java.nio.charset.StandardCharsets.US_ASCII.decode(data).toString();
            if (!name.matches("ngi[.][0-9a-f]{8}-[0-9a-f]{4}")) throw new IOException("共享目录名称异常");
            return new Directory(name, dev, ino);
        }

        // 固定目录 FD 到本进程最后一次释放，防止旧 inode 被重用。每次加入都重新
        // 校验目录名、实际对象和客体属主，不对路径替换后的对象补权限。
        ParcelFileDescriptor check(LinuxSpace space, int uid, int gid, boolean removeEmpty) throws IOException {
            try (var tmp = GuestRuntimeDirectory.pin(space.guestRoot().toPath().resolve("tmp").toString())) {
                String target = "/proc/self/fd/" + tmp.getFd() + "/" + name;
                try (var dir = GuestRuntimeDirectory.pin(target)) {
                    var st = Os.fstat(dir.getFileDescriptor());
                    String pinned = "/proc/self/fd/" + dir.getFd();
                    var owner = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(uid).putInt(gid);
                    var mode = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0700);
                    if (st.st_dev != device || st.st_ino != inode || (st.st_mode & 0777) != 0700 ||
                            !Arrays.equals(owner.array(), Os.getxattr(pinned, "user.ng.owner.v1")) ||
                            !Arrays.equals(mode.array(), Os.getxattr(pinned, "user.ng.mode.v1")))
                        throw new IOException("共享目录身份或权限已改变");
                    if (!removeEmpty) return ParcelFileDescriptor.dup(dir.getFileDescriptor());
                    // 不调用运行目录的递归清理。残留文件随原目录保留，下批一定另开目录。
                    try { Os.remove(target); }
                    catch (ErrnoException e) { if (e.errno != android.system.OsConstants.ENOTEMPTY) throw e; }
                    return null;
                }
            } catch (ErrnoException e) { throw new IOException("无法核实共享目录", e); }
        }
    }

    private static final class Group {
        final Directory dir;
        final FileLock shared;
        final ParcelFileDescriptor pin;
        int refs;

        Group(Directory dir, FileLock shared, ParcelFileDescriptor pin) {
            this.dir = dir;
            this.shared = shared;
            this.pin = pin;
        }
    }

    final String path;
    private final Path key;
    private final LinuxSpace space;
    private final int uid, gid;
    private Group group;

    private GuestIpcDirectory(Path key, LinuxSpace space, int uid, int gid, Group group) {
        this.key = key;
        this.space = space;
        this.uid = uid;
        this.gid = gid;
        this.group = group;
        group.refs++;
        path = "/tmp/" + group.dir.name;
    }

    private static FileChannel open(Path key, String suffix) throws IOException {
        return FileChannel.open(key.resolveSibling(key.getFileName() + suffix), StandardOpenOption.CREATE,
                StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    static synchronized GuestIpcDirectory acquire(LinuxSpace space, int uid, int gid, boolean desktop) throws IOException {
        // Qt 辅助服务常用 TMPDIR 定位已有实例。嵌套桌面与融合拥有独立的显示和会话总线，
        // 复用另一侧的实例会把网页窗口交给错误的显示。融合分屏仍需共享同一组锁。
        var key = space.context().getNoBackupFilesDir().toPath().resolve(
                "ng-ipc-" + space.guestRoot().getName() + "-" + uid + (desktop ? "-desktop" : "-fusion"));
        Group group = groups.get(key);
        if (group != null) {
            // 文件锁按进程生效，同进程重复开关 active 可能释放已有的 POSIX 锁。
            try (var checked = group.dir.check(space, uid, gid, false)) {
                return new GuestIpcDirectory(key, space, uid, gid, group);
            }
        }
        try (var guard = open(key, ".guard"); var ignored = guard.lock()) {
            var active = open(key, ".active");
            try {
                Directory dir;
                // guard 串行化独占到共享的转换。无活跃持有者时忽略任何旧记录。
                try (var exclusive = active.tryLock()) {
                    dir = exclusive == null ? Directory.read(active) : Directory.create(space, uid, gid, active);
                }
                var shared = active.lock(0, Long.MAX_VALUE, true);
                group = new Group(dir, shared, dir.check(space, uid, gid, false));
            } catch (IOException | RuntimeException e) {
                active.close();
                throw e;
            }
            groups.put(key, group);
            return new GuestIpcDirectory(key, space, uid, gid, group);
        }
    }

    @Override public void close() {
        synchronized (GuestIpcDirectory.class) {
            Group current = group;
            group = null;
            if (current == null || --current.refs != 0) return;
            groups.remove(key);
            try (var pin = current.pin; var active = current.shared.channel();
                    var guard = open(key, ".guard"); var ignored = guard.lock()) {
                current.shared.release();
                try (var last = active.tryLock()) {
                    if (last != null) current.dir.check(space, uid, gid, true);
                }
            } catch (IOException | RuntimeException e) {
                Log.w("NGIpc", "共享目录退出时保留原目录", e);
            }
        }
    }
}
