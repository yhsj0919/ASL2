package dev.asl.ng.runtime;

import android.content.Context;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.IntConsumer;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

/** Bootstrap only NG's glibc-linked supervisor. Never borrow another space's files. */
final class MuslBridge {
    // MUSL-01: 仅限只有 musl 加载器的根目录。混合 ABI 保留现有 glibc 入口；
    // 已安装桥的空间重进后始终使用原桥，避免新增软件包改变既有启动方式。
    static boolean required(Path root) {
        if (Files.isRegularFile(root.resolve(".ng-bridge/usr/bin/bash"))) return true;
        return Files.isRegularFile(root.resolve("lib/ld-musl-aarch64.so.1"))
                && !Files.isRegularFile(root.resolve("usr/lib/ld-linux-aarch64.so.1"));
    }

    static void install(Context context, Path root, IntConsumer progress)
            throws IOException, InterruptedException {
        // 复用固定摘要的启动组件来源，不引用任何已安装的 Debian 空间。
        // 取四个宿主桥依赖，绝不覆盖客体 /lib 或 /bin。
        Path archive = GuestImages.prepare(context, "debian12", progress).get(0);
        Path bridge = Files.createDirectory(root.resolve(".ng-bridge"));
        String prefix = "usr/lib/aarch64-linux-gnu/";
        Path lib = Files.createDirectories(bridge.resolve(prefix));
        var wanted = new HashSet<>(List.of("usr/bin/bash", prefix + "libc.so.6",
                prefix + "ld-linux-aarch64.so.1", prefix + "libtinfo.so.6.4"));
        Files.createDirectories(bridge.resolve("usr/bin"));
        try (var in = new TarArchiveInputStream(new GZIPInputStream(Files.newInputStream(archive)))) {
            for (var item = in.getNextEntry(); item != null; item = in.getNextEntry()) {
                if (Thread.interrupted()) throw new InterruptedException();
                if (!item.isFile() || !wanted.remove(item.getName())) continue;
                var file = bridge.resolve(item.getName());
                Files.copy(in, file);
                if (!file.toFile().setExecutable(true, true)) throw new IOException(item.getName());
            }
        }
        if (!wanted.isEmpty()) throw new IOException("NG 启动组件缺失 " + wanted);
        Files.createSymbolicLink(lib.resolve("libtinfo.so.6"), Path.of("libtinfo.so.6.4"));
        Files.createSymbolicLink(lib.getParent().resolve("ld-linux-aarch64.so.1"),
                Path.of("aarch64-linux-gnu/ld-linux-aarch64.so.1"));
    }
}
