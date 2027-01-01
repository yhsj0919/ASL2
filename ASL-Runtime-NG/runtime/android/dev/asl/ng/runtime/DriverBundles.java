package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 仅管理共享 Mesa 目录。ICD、设备权限、XWayland 的选择不写入空间版本记录。调用方持有组件锁。 */
final class DriverBundles {
    private static final Pattern VERSION = Pattern.compile("g2-(?:[0-9a-f]{64}|fifo-v1)");
    private static final Pattern SPACE = Pattern.compile("[a-z][a-z0-9_-]*-[1-9][0-9]*");
    private DriverBundles() {}

    static boolean managed(String version) { return VERSION.matcher(version).matches(); }

    private static Path pins(Path root) throws IOException {
        Path path = root.resolve("g2-spaces");
        if (Files.exists(path, NOFOLLOW_LINKS) && !Files.isDirectory(path, NOFOLLOW_LINKS))
            throw new IOException("空间驱动版本目录无效");
        return path;
    }

    static Path pin(Path root, String distribution, int number) throws IOException {
        String name = distribution + "-" + number;
        if (number < 1 || !SPACE.matcher(name).matches()) throw new IOException("空间标识无效");
        return pins(root).resolve(name);
    }

    static Path staged(Path root) { return root.resolve(".g2-staged"); }

    static String read(Path marker) throws IOException {
        if (Files.notExists(marker, NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(marker, NOFOLLOW_LINKS) || Files.size(marker) > 80)
            throw new IOException("空间驱动版本记录无效");
        String value = Files.readString(marker).trim();
        if (!managed(value)) throw new IOException("空间驱动版本记录无效");
        return value;
    }

    // 普通启动不能抹掉另一空间的选择，也不能在 stageSpace 和 select 之间回收候选。
    // 验收包只留最后一个未选候选。已选版本按空间引用保留，活跃租约另行检查。
    static Set<String> retained(Path root, String bundled, List<String> published,
                                boolean acceptance) throws IOException {
        var keep = new HashSet<String>();
        keep.add(bundled);
        if (!acceptance) return keep;
        keep.addAll(published);
        String candidate = read(staged(root));
        if (candidate != null) keep.add(candidate);
        Path directory = pins(root);
        if (Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            try (var entries = Files.newDirectoryStream(directory)) {
                for (Path entry : entries) {
                    if (!SPACE.matcher(entry.getFileName().toString()).matches()) continue;
                    String version = read(entry);
                    if (version != null) keep.add(version);
                }
            }
        }
        return keep;
    }
}
