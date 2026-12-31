package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;

/** Android 可能允许 uname，却禁止普通进程查询 /proc/version。
 * 只补这一个文件，让启动器的 stat、open 和子进程的读取使用同一份数据。
 * 不暴露宿主名、不虚构编译器信息，也不向客体镜像或备份写入文件。 */
final class GuestProcVersion {
    private GuestProcVersion() {}

    static String attach(Path cache, String binds, String system, String release, String build)
            throws IOException {
        String line = system + " version " + release + " " + build;
        publish(cache, line);
        return cache + ":/proc/version" + (binds.isEmpty() ? "" : "|" + binds);
    }

    static void publish(Path cache, String line) throws IOException {
        byte[] data = (line.replace('\n', ' ').replace('\r', ' ') + "\n").getBytes(StandardCharsets.UTF_8);
        var mode = PosixFilePermissions.fromString("r--r--r--");
        try {
            var old = Files.readAttributes(cache, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (old.isRegularFile() && old.size() == data.length && old.permissions().equals(mode)) {
                try (var in = Files.newInputStream(cache, LinkOption.NOFOLLOW_LINKS)) {
                    if (Arrays.equals(in.readNBytes(data.length + 1), data)) return;
                }
            }
        } catch (NoSuchFileException absent) {
            // 首次启动或系统已经回收缓存。
        }
        // 每个空间独立发布。并发启动、内核 OTA 及缓存重建均不截断正在读的旧 FD。
        Path pending = Files.createTempFile(cache.getParent(), "ng-proc-", ".tmp");
        try {
            Files.write(pending, data);
            Files.setPosixFilePermissions(pending, mode);
            Files.move(pending, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
