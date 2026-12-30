package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.regex.Pattern;

/**
 * NG 的 glibc 内部 open 无法通过客体路径转换访问默认归档。显式 LOCPATH
 * 只查目录，所以从当前空间自己的小端 glibc 归档生成等价的只读目录视图。
 * 调用方持有源 FD，提供私有空目录，成功后再原子发布，失败时丢弃临时目录。
 */
final class GlibcLocaleArchive {
    private GlibcLocaleArchive() {}

    private static final String[] CATEGORIES = {
            "LC_CTYPE", "LC_NUMERIC", "LC_TIME", "LC_COLLATE", "LC_MONETARY",
            "LC_MESSAGES/SYS_LC_MESSAGES", null, "LC_PAPER", "LC_NAME", "LC_ADDRESS",
            "LC_TELEPHONE", "LC_MEASUREMENT", "LC_IDENTIFICATION"
    };
    private static final int HEADER = 14 * 4;
    private static final int RECORD = 4 + CATEGORIES.length * 8;
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.@+-]{0,126}");
    static boolean isLocale(String name) { return NAME.matcher(name).matches(); }
    static int categoryCount() { return CATEGORIES.length; }
    static String category(int index) { return CATEGORIES[index]; }

    // 目录型语言包可能将多个地区相同的类别作为硬链接打包。
    // NG 只为 libc 无法直接访问的托管项补齐只读视图，校验与归档相同。
    static void copyCategory(FileChannel source, int index, Path target) throws IOException {
        long size = source.size();
        check(size >= 12 && size <= 64 * MIB);
        Files.createDirectories(target.getParent());
        // 若同名归档项已被提取，只解除缓存中的一个名字，不能截断共享 inode。
        Files.deleteIfExists(target);
        copy(source, new Chunk(0, (int) size, index), target,
                ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN));
        check(target.toFile().setReadOnly());
    }
    // 允许完整发行版的多语言归档。单独限制索引、条目数及复制量，避免用
    // 很小的恶意索引反复引用同一个大区间，在不支持硬链接的卷上耗尽空间。
    private static final int MIB = 1024 * 1024;
    private static final int MAX_NAMES = 2048;
    private static final long MAX_BYTES = 768L * MIB;

    private record Chunk(long offset, int size, int category) {}

    static int extract(FileChannel source, Path emptyDirectory) throws IOException {
        check(Files.isDirectory(emptyDirectory, LinkOption.NOFOLLOW_LINKS));
        try (var entries = Files.newDirectoryStream(emptyDirectory)) {
            check(!entries.iterator().hasNext());
        }
        long size = source.size();
        check(size >= HEADER && size <= MAX_BYTES);
        ByteBuffer header = read(source, 0, HEADER);
        check(header.getInt() == 0xde020109);
        header.getInt(); // serial 可随 localedef 更新，不是格式版本。
        // 每个表占用的是容量而非使用量。用 long 计算所有范围后才收窄索引。
        long dataStart = HEADER;
        int[] start = new int[4], used = new int[4], capacity = new int[4];
        int[] widths = {12, 1, RECORD, 20};
        for (int i = 0; i < widths.length; i++) {
            start[i] = header.getInt();
            used[i] = header.getInt();
            capacity[i] = header.getInt();
            check(start[i] >= dataStart && used[i] >= 0 && capacity[i] >= used[i]);
            dataStart = start[i] + (long) capacity[i] * widths[i];
            check(dataStart <= size);
        }
        check(capacity[0] <= 65536 && used[1] <= MIB && used[2] <= 8192);
        ByteBuffer hash = read(source, start[0], capacity[0] * 12);
        ByteBuffer names = read(source, start[1], used[1]);
        ByteBuffer records = read(source, start[2], used[2] * RECORD);
        var seen = new HashSet<String>();
        var copies = new HashMap<Chunk, Path>();
        ByteBuffer buffer = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
        long written = 0;
        boolean links = true;
        // 开放寻址的哈希桶不连续。删除后的槽仍可有名字，但记录指针为 0。
        while (hash.hasRemaining()) {
            hash.getInt();
            int nameAt = hash.getInt(), recAt = hash.getInt();
            if (recAt == 0) continue;
            check(nameAt >= start[1] && recAt >= start[2]);
            int from = nameAt - start[1], rec = recAt - start[2];
            check(rec % RECORD == 0 && rec <= records.limit() - RECORD);
            int end = from;
            while (end < names.limit() && end - from < 128 && names.get(end) != 0) end++;
            check(end < names.limit() && end - from < 128);
            String name = new String(names.array(), from, end - from, StandardCharsets.US_ASCII);
            check(NAME.matcher(name).matches() && seen.add(name) && seen.size() <= MAX_NAMES);
            Path directory = Files.createDirectory(emptyDirectory.resolve(name));
            Files.createDirectory(directory.resolve("LC_MESSAGES"));
            for (int i = 0; i < CATEGORIES.length; i++) {
                int index = rec + 4 + i * 8;
                long offset = Integer.toUnsignedLong(records.getInt(index));
                int length = records.getInt(index + 4);
                // LC_ALL 是小类别合并存放的区间，与各类别有重叠，不是独立文件。
                if (CATEGORIES[i] == null && length == 0) continue;
                check(offset >= dataStart && length >= 12 && length <= 64 * MIB
                        && offset + length <= size);
                if (CATEGORIES[i] == null) continue;
                Path target = directory.resolve(CATEGORIES[i]);
                var chunk = new Chunk(offset, length, i);
                Path existing = copies.get(chunk);
                if (links && existing != null) {
                    try {
                        Files.createLink(target, existing);
                        continue;
                    } catch (IOException | UnsupportedOperationException unavailable) {
                        links = false; // 仅在本次临时目录中退回 CREATE_NEW 顺序复制。
                    }
                }
                written += length;
                check(written <= MAX_BYTES);
                copy(source, chunk, target, buffer);
                check(target.toFile().setReadOnly());
                copies.put(chunk, target);
            }
        }
        check(source.size() == size);
        return seen.size();
    }

    private static void copy(FileChannel source, Chunk chunk, Path target, ByteBuffer buffer)
            throws IOException {
        try (FileChannel out = FileChannel.open(target, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            for (int pos = 0; pos < chunk.size; ) {
                int length = Math.min(buffer.capacity(), chunk.size - pos);
                buffer.clear().limit(length);
                fill(source, buffer, chunk.offset + pos);
                if (pos == 0) {
                    // glibc LIMAGIC 的字符集、排序表有独立版本，其余按类别异或。
                    int magic = switch (chunk.category) {
                        case 0 -> 0x20090720;
                        case 3 -> 0x20051017;
                        default -> 0x20031115 ^ chunk.category;
                    };
                    int items = buffer.getInt(4);
                    check(buffer.getInt(0) == magic && items > 0 && items <= (length - 8) / 4);
                    for (int k = 0; k < items; k++) {
                        int offset = buffer.getInt(8 + k * 4);
                        check(offset >= 8 + items * 4 && offset <= chunk.size);
                    }
                }
                while (buffer.hasRemaining()) check(out.write(buffer) > 0);
                pos += length;
            }
        }
    }

    private static ByteBuffer read(FileChannel source, int offset, int length) throws IOException {
        var bytes = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        fill(source, bytes, offset);
        return bytes;
    }

    private static void fill(FileChannel source, ByteBuffer bytes, long offset) throws IOException {
        while (bytes.hasRemaining()) check(source.read(bytes, offset + bytes.position()) > 0);
        bytes.flip();
    }

    private static void check(boolean valid) throws IOException {
        if (!valid) throw new IOException("glibc 语言归档格式无效或超出容量限制");
    }
}
