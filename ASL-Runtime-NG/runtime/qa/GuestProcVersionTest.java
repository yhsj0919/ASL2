package dev.asl.ng.runtime;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

/** 开发机离线测试。Windows 用 JDK 自带的 ZIP 文件系统模拟 POSIX 权限位。 */
public final class GuestProcVersionTest {
    private static void require(boolean valid) {
        if (!valid) throw new AssertionError();
    }

    private static void run(Path dir) throws Exception {
        Path host = dir.resolve("ng-host-ubuntu-root-2");
        GuestProcVersion.publish(host, "M367FC-Ubuntu-2");
        require(Files.readString(host).equals("M367FC-Ubuntu-2\n"));
        require(Files.getPosixFilePermissions(host).equals(PosixFilePermissions.fromString("r--r--r--")));
        GuestProcVersion.publish(host, "Tablet-QA");
        require(Files.readString(host).equals("Tablet-QA\n"));
        Files.delete(host);
        Path one = dir.resolve("ng-proc-version-1");
        Path two = dir.resolve("ng-proc-version-2");
        String original = "/proc:/proc|/dev:/dev";
        String result = GuestProcVersion.attach(one, original, "Linux", "6.6", "#1 SMP");
        require(result.equals(one + ":/proc/version|" + original));
        require(Files.readString(one).equals("Linux version 6.6 #1 SMP\n"));
        require(Files.getPosixFilePermissions(one).equals(PosixFilePermissions.fromString("r--r--r--")));
        require(GuestProcVersion.attach(two, "", "Linux", "6.7", "#2\nSMP").equals(two + ":/proc/version"));
        require(Files.readString(two).equals("Linux version 6.7 #2 SMP\n"));
        // JDK ZIP 文件系统没有符号链接，也不支持 NOFOLLOW_LINKS 输入流。
        // 仅 POSIX 主机验证缓存命中及相同长度的内核版本变更。
        if (one.getFileSystem().equals(FileSystems.getDefault())) {
            var before = Files.getLastModifiedTime(one);
            require(GuestProcVersion.attach(one, original, "Linux", "6.6", "#1 SMP").equals(result));
            require(Files.getLastModifiedTime(one).equals(before));
            GuestProcVersion.attach(one, original, "Linux", "6.8", "#3 SMP");
            require(Files.readString(one).equals("Linux version 6.8 #3 SMP\n"));
        }
        GuestProcVersion.attach(one, original, "Linux", "6.12", "#4 SMP");
        require(Files.readString(one).equals("Linux version 6.12 #4 SMP\n"));
        require(Files.readString(two).equals("Linux version 6.7 #2 SMP\n"));
        Files.delete(one);
        Files.delete(two);
        try (var paths = Files.list(dir)) { require(paths.findAny().isEmpty()); }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("ng-proc-test-");
        Path zip = dir.resolve("posix.zip");
        try {
            if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
                run(dir);
            } else try (var fs = FileSystems.newFileSystem(zip,
                    Map.of("create","true","enablePosixFileAttributes","true"))) {
                run(fs.getPath("/"));
            }
        } finally {
            Files.deleteIfExists(zip);
            Files.deleteIfExists(dir);
        }
        System.out.println("PASS GuestProcVersion read-only, kernel change, separate spaces");
    }
}
