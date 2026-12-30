package dev.asl.ng.runtime;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Writable guest state for a single graphical process tree, separate from the host display bind. */
final class GuestRuntimeDirectory implements Closeable {
    private final LinuxSpace space;
    private final LinuxSpace.Identity owner;
    final StructStat created;
    final String path;

    private GuestRuntimeDirectory(LinuxSpace space, LinuxSpace.Identity owner, StructStat created, String name) {
        this.space = space;
        this.owner = owner;
        this.created = created;
        this.path = "/tmp/" + name;
    }

    static ParcelFileDescriptor pin(String directory) throws IOException, ErrnoException {
        var fd = Os.open(directory, OsConstants.O_RDONLY | OsConstants.O_NONBLOCK
                | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
        try {
            if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) throw new IOException("用户运行目录无效");
            return ParcelFileDescriptor.dup(fd);
        } finally { Os.close(fd); }
    }

    static GuestRuntimeDirectory create(LinuxSpace space, long uid, long gid) throws IOException {
        return create(space, uid, gid, "ngw.");
    }

    static GuestRuntimeDirectory createIpc(LinuxSpace space, int uid, int gid) throws IOException {
        return create(space, uid, gid, "ngi.");
    }

    private static GuestRuntimeDirectory create(LinuxSpace space, long uid, long gid, String prefix)
            throws IOException {
        // Keep socket paths short. Pin both directories before assigning guest
        // metadata so a concurrent symlink replacement cannot redirect a write.
        String name = prefix + UUID.randomUUID().toString().substring(0, 13);
        try (var tmp = pin(new java.io.File(space.guestRoot(), "tmp").getPath())) {
            String target = "/proc/self/fd/" + tmp.getFd() + "/" + name;
            Os.mkdir(target, 0700);
            try (var directory = pin(target)) {
                String pinned = "/proc/self/fd/" + directory.getFd();
                var bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                Os.setxattr(pinned, "user.ng.owner.v1", bytes.putInt((int)uid).putInt((int)gid).array(), 1);
                Os.setxattr(pinned, "user.ng.mode.v1",
                        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0700).array(), 1);
                return new GuestRuntimeDirectory(space, new LinuxSpace.Identity(uid, gid),
                        Os.fstat(directory.getFileDescriptor()), name);
            } catch (IOException | ErrnoException error) {
                try { Os.remove(target); } catch (ErrnoException cleanup) { error.addSuppressed(cleanup); }
                throw error;
            }
        } catch (ErrnoException error) {
            throw new IOException("无法创建图形会话的用户运行目录", error);
        }
    }

    @Override public void close() throws IOException {
        try (var tmp = pin(new java.io.File(space.guestRoot(), "tmp").getPath())) {
            String target = "/proc/self/fd/" + tmp.getFd() + "/" + Path.of(path).getFileName();
            var current = Os.lstat(target);
            if (current.st_dev != created.st_dev || current.st_ino != created.st_ino
                    || !OsConstants.S_ISDIR(current.st_mode)) return;
            try {
                Os.remove(target);
                return;
            } catch (ErrnoException error) {
                if (error.errno != OsConstants.ENOTEMPTY) throw error;
            }
        } catch (ErrnoException error) {
            if (error.errno == OsConstants.ENOENT) return;
            throw new IOException("无法检查图形会话的用户运行目录", error);
        }
        // Only NG can unlink managed files and release their inode references.
        try (var cleanup = space.startCommandAs(owner,
                List.of("/usr/bin/rm", "-rf", "--one-file-system", "--", path), Map.of())) {
            cleanup.input().close();
            cleanup.output().transferTo(OutputStream.nullOutputStream());
            if (!cleanup.await().succeeded()) throw new IOException("无法回收图形会话的用户运行目录");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("图形会话的用户运行目录回收中断", error);
        }
    }
}
