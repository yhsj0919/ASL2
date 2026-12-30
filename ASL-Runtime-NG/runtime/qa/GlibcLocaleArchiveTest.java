package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

// 与 GlibcLocaleArchive.java 一同用 javac --release 17 编译。
// 无参数跑合成用例，也可传入从原版镜像取出的 usr/lib/locale/locale-archive。
public final class GlibcLocaleArchiveTest {
    private static ByteBuffer sample() {
        var data = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        for (int word : new int[]{0xde020109, 0, 56, 2, 4, 104, 16, 16,
                120, 1, 1, 228, 0, 1}) data.putInt(word);
        data.putInt(60, 104).putInt(64, 120);
        data.putInt(96, 111).putInt(100, 120); // 第二个名字故意放入末尾的桶。
        data.position(104).put("C.utf8\0en_US\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        data.putInt(120, 2);
        for (int i = 0; i < 13; ++i) {
            int at = 256 + i * 16;
            data.putInt(124 + 8 * i, i == 6 ? 272 : at).putInt(128 + 8 * i, 16);
            int magic = i == 0 ? 0x20090720 : i == 3 ? 0x20051017 : 0x20031115 ^ i;
            data.putInt(at, magic).putInt(at + 4, 1).putInt(at + 8, 12);
        }
        return data;
    }

    private static void reject(Path base, ByteBuffer sample) throws IOException {
        Path source = Files.write(base.resolve("invalid"), sample.array());
        try (var input = FileChannel.open(source)) {
            Path pending = Files.createTempDirectory(base, "bad");
            try {
                GlibcLocaleArchive.extract(input, pending);
            } catch (IOException expected) {
                return;
            }
            throw new AssertionError("未拒绝损坏归档");
        }
    }

    private static void verify(Path source, Path base, boolean synthetic) throws IOException {
        Path out = Files.createTempDirectory(base, "valid");
        try (var input = FileChannel.open(source)) {
            int count = GlibcLocaleArchive.extract(input, out);
            if (count < 1 || input.position() != 0) throw new AssertionError();
            if (synthetic && (count != 2 || Files.mismatch(out.resolve("C.utf8/LC_CTYPE"),
                    out.resolve("en_US/LC_CTYPE")) != -1)) throw new AssertionError();
            try (var files = Files.walk(out)) {
                if (files.filter(Files::isRegularFile).count() != 12L * count)
                    throw new AssertionError("类别数量不符");
            }
            try (var languages = Files.list(out)) {
                for (Path locale : languages.toList()) {
                    if (!Files.isRegularFile(locale.resolve("LC_MESSAGES/SYS_LC_MESSAGES")) ||
                            Files.exists(locale.resolve("LC_ALL"))) throw new AssertionError();
                }
            }
            System.out.println("PASS " + source + " locales=" + count);
        }
    }

    public static void main(String[] args) throws IOException {
        Path base = Files.createTempDirectory("ng-archive-test");
        try {
            verify(Files.write(base.resolve("sample"), sample().array()), base, true);
            reject(base, sample().putInt(0, 0));
            reject(base, sample().putInt(16, Integer.MAX_VALUE));
            reject(base, sample().putInt(64, 121));
            reject(base, sample().putInt(60, -1));
            reject(base, sample().put(104, (byte)'/'));
            reject(base, sample().putInt(96, 104));
            reject(base, sample().putInt(124, 56));
            reject(base, sample().putInt(128, -1));
            reject(base, sample().putInt(256, 0x20031114));
            reject(base, sample().putInt(264, 17));
            reject(base, ByteBuffer.allocate(15));
            System.out.println("PASS 11 malformed archives");
            for (String arg : args) verify(Path.of(arg), base, false);
        } finally {
            try (var paths = Files.walk(base)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    // Windows 删除只读文件前需先恢复本轮测试文件的写权限。
                    if (java.io.File.separatorChar == '\\' && Files.isRegularFile(path))
                        path.toFile().setWritable(true);
                    Files.delete(path);
                }
            }
        }
    }
}
