package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;

/** 与 DriverBundles.java 一起用宿主 JDK 编译运行。只创建自己的临时标记，不需要 APK。 */
public final class DriverBundlesTest {
    private static String version(String c) { return "g2-" + c.repeat(64); }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("driver selection changed");
    }

    public static void main(String[] ignored) throws IOException {
        var root = Files.createTempDirectory("ng-bundle-test-");
        var ubuntu = DriverBundles.pin(root, "ubuntu", 2);
        var debian = DriverBundles.pin(root, "debian", 2);
        var staged = DriverBundles.staged(root);
        String bundled = version("a"), first = version("b"), second = version("c");
        String candidate = version("d"), active = version("e"), previous = version("f");
        var published = List.of(active, previous);
        try {
            Files.createDirectory(ubuntu.getParent());
            Files.writeString(ubuntu, first + "\n");
            Files.writeString(debian, second + "\n");
            Files.writeString(staged, candidate + "\n");
            check(DriverBundles.read(ubuntu).equals(first));
            check(DriverBundles.read(debian).equals(second));
            check(DriverBundles.read(DriverBundles.pin(root, "ubuntu", 1)) == null);
            check(DriverBundles.retained(root, bundled, published, true)
                .equals(Set.of(bundled, first, second, candidate, active, previous)));
            check(DriverBundles.retained(root, bundled, published, false).equals(Set.of(bundled)));
            Files.writeString(ubuntu, candidate + "\n");
            Files.delete(staged);
            check(DriverBundles.retained(root, bundled, published, true)
                .equals(Set.of(bundled, candidate, second, active, previous)));
            Files.delete(ubuntu);
            check(DriverBundles.retained(root, bundled, published, true)
                .equals(Set.of(bundled, second, active, previous)));
            Files.writeString(debian, "../other");
            try {
                DriverBundles.retained(root, bundled, published, true);
                throw new AssertionError("invalid pin would permit garbage collection");
            } catch (IOException expected) { /* 拒绝回收，不影响别的版本。 */ }
            try {
                DriverBundles.pin(root, "../ubuntu", 2);
                throw new AssertionError("invalid space path");
            } catch (IOException expected) { /* 限制标记目录。 */ }
            System.out.println("DriverBundlesTest PASS");
        } finally {
            Files.deleteIfExists(ubuntu);
            Files.deleteIfExists(debian);
            Files.deleteIfExists(staged);
            Files.deleteIfExists(ubuntu.getParent());
            Files.delete(root);
        }
    }
}
