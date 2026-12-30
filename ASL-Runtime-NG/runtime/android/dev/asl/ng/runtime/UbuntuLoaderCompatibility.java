package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.Map;
import java.nio.file.attribute.BasicFileAttributes;

/** 仅迁移由旧 NG 改写的加载器和 libc。新镜像、升级和运行时 ABI 兼容均不依赖该表。 */
final class UbuntuLoaderCompatibility {
    private static final Map<Path, FileStamp> verified = new HashMap<>();

    private record FileStamp(Object key, long size, java.nio.file.attribute.FileTime modified) {
        static FileStamp read(Path path) throws IOException {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class);
            return new FileStamp(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime());
        }
    }

    private static final int SVC = 0xd4000001;
    private static final int RETURN_ENOSYS = 0x928004a0;

    // 只有 Ubuntu 26.04 曾由 NG 写入下列完整内容。不能按文件名、包名或
    // 优先级删除管理员的规则。Debian 13 和 Fedora 43 从未安装这份配置。
    private static final String OLD_UBUNTU_POLICY = """
            # NG ARM64 loader ABI. Update these packages together with the runtime.
            Package: libc6 libc-bin libc-gconv-modules-extra
            Pin: version 2.43-2ubuntu2.7
            Pin-Priority: 1001

            Package: libc6 libc-bin libc-gconv-modules-extra
            Pin: version *
            Pin-Priority: -1
            """;

    // Ubuntu 24.04、Debian 12、Kali 的旧版 installLoaderPreferences 写入此规则。
    // 不全局匹配短文本，其他发行版即使存在同名同内容的文件也必须保留。
    private static final String OLD_APT_POLICY = "Package: libc6 libc-bin\nPin: version *\nPin-Priority: -1\n";

    private static final String DNF_EXCLUSION = "\nexcludepkgs=glibc,glibc-common\n";

    @FunctionalInterface
    interface MigrationGuard {
        // replacement 为空时仅验证旧配置文件是否可以安全移除。
        boolean preserve(Path source, Path replacement) throws IOException;
    }

    static boolean canMigrateAttributes(Path replacement, String[] keys) {
        for (String key : keys) {
            if (key.equals("security.selinux")) continue;
            // GLIBC-MIGRATE: 只有还原后完整 SHA-256 匹配的旧 ELF 才传入临时文件。
            // 旧扫描缓存对应改写前的指令，不能移植到新 inode，也不能先从源文件
            // 清除（迁移可能失败）。此例外不适用于 APT 配置或其他用户属性。
            if (replacement != null && key.equals("user.ddnatv.seccomp")) continue;
            return false;
        }
        return true;
    }

    // 这里只识别本项目曾经改写的旧 ELF。新启动器负责执行时兼容，
    // 不给新镜像或包管理器更新后的库套用旧补丁。逐文件原子替换可反复执行，
    // 迁移中断时保留版本保护，下一次 prepare 只处理仍带旧补丁的文件。
    static synchronized void prepare(Path root, String distribution, MigrationGuard guard) throws IOException {
        switch (distribution) {
            case "ubuntu" -> {
                restore(root, guard, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", 201872,
                        "8f1ff0213a15d24ae2eec824e0b0c3ef9c1fe0e9392246f912d35e1ee30afc1c",
                        "68ebd4663bc9febdf9a12640c1e5266123da66e46bf890b4b0106ee58176ffa5",
                        0x114f4, 0x11594);
                restore(root, guard, "usr/lib/aarch64-linux-gnu/libc.so.6", 1788240,
                        "676d02e7e8d334ff2069457bbc394e7adf973c7f51b5670af764e7700fbcab81",
                        "6a1058bb2b4ff41de40dec5bf243ed0728ed81268cb04be4cf23523fc1f60ba5",
                        0x8bf70, 0x8c28c, 0xc6e64, 0xf6b30);
                removeOldPolicy(root, guard, OLD_UBUNTU_POLICY);
            }
            case "arch" -> {
                restore(root, guard, "usr/lib/ld-linux-aarch64.so.1", 201832,
                        "2924576f7f3fefb077573f4baf8626ca1ff0229ce6129bad698d4402939ffd0e",
                        "b1f2738bdb51e6419d7062f96c8a44bd68853698dc5ac624fa6ca9f9b03d456d",
                        0x10e4c, 0x10ee8);
                restore(root, guard, "usr/lib/libc.so.6", 1853736,
                        "1ccb51928983d5ff2aae8100cd4701dde43b183b642e3b247cef625ada7b1f55",
                        "6ab264fb4e8df9942b0fb75b48fcd5c30b2f081d8dfaa6c25d7be1d3fce5b2ab",
                        0x886dc, 0x889fc, 0xc08e0);
                restorePackageConfig(root, guard, "etc/pacman.conf", 2711, "IgnorePkg = glibc\n",
                        "effb61c416f31e5695aa82865171df11dcf90b672b3fb34c6cda4d41398731fc",
                        "73cfbc401786a7b08c9ed61dbe000b78994e060d8b5a5b14d6de4a037fdc3d5f");
            }
            case "gentoo" -> {
                restore(root, guard, "usr/lib64/ld-linux-aarch64.so.1", 236224,
                        "a8a575835eb4012bffb4e30b7eed9e775159ccef3dcdeebb665b087e7ea27c4d",
                        "10f4e46e4c3ddc1f90b8d008253a239f66ea61183980bf4524650f44d5675036",
                        0x10dac, 0x10e48);
                restore(root, guard, "usr/lib64/libc.so.6", 1650664,
                        "98b2e4e8792a043400b71d29393b14951f1bc8fdcfb34c71d1e68b97cba62ac8",
                        "a126a9c3a27d281288a6c82b701f08cec9b04f1ad21552945156e7888f08b972",
                        0x85e6c, 0x8617c, 0xbc3c0);
            }
            case "void" -> {
                restore(root, guard, "usr/lib/ld-linux-aarch64.so.1", 1186440,
                        "c627f1a3800ad8e888a0920a61388c5092d670015135141eea67459a6c1ac80b",
                        "33d47d7af16de021626de442fb5a3c62acc0997823e8aa3d1aeb9cbca97dcc53",
                        0x105ac, 0x105e0);
                restore(root, guard, "usr/lib/libc.so.6", 11855664,
                        "3111c1bc3cc8a8010d70fc3ec719841e04171845e69cb2d8df93352084c6fcf1",
                        "a9f9b874cfd6bac0bc3cb73ad334663f9c180a0e6333af1f89f431fd30b41d23",
                        0x854ec, 0x8573c, 0xbb828);
            }
            case "rockylinux" -> {
                restore(root, guard, "usr/lib/ld-linux-aarch64.so.1", 843504,
                        "1815a993bbf9aa6edc491adddc5964e22ee1432e8cce1d5e06b14bc6b86d72e1",
                        "3ff09af5b5741973e26b62699226d19a3c19bbdf62235242a7d09a05c49c1cb4",
                        0x128fc, 0x12954);
                restore(root, guard, "usr/lib64/libc.so.6", 2254552,
                        "34b8a7ba73982f36fc76a0595de904ee448066b643e891b30c117bf4b6a5a1b9",
                        "b1cf072329465aa8f7591c9654f76b2a0573f10de54332e7e0d7b0fbc255eea1",
                        0x80df8, 0x80e38, 0xbb548);
                restorePackageConfig(root, guard, "etc/dnf/dnf.conf", 155, DNF_EXCLUSION,
                        "fa3efd99a3327b2a5f31ba4617f878586b4fd46e3f59f42f9702c76474e0e958",
                        "82e5d1b33d2cf265f94aea58a8a7374300c42f38fc451e8cc4512a88051cf771");
            }
            case "almalinux" -> {
                restore(root, guard, "usr/lib/ld-linux-aarch64.so.1", 843520,
                        "1815a993bbf9aa6edc491adddc5964e22ee1432e8cce1d5e06b14bc6b86d72e1",
                        "82ed796190d9874f19236663d8cec8eb51e0a57770eb750b9643f38f7a9ad3fc",
                        0x128fc, 0x12954);
                restore(root, guard, "usr/lib64/libc.so.6", 2254552,
                        "34b8a7ba73982f36fc76a0595de904ee448066b643e891b30c117bf4b6a5a1b9",
                        "33411eb2074fdd0b2f237dd5d165fe591f99ff91bd1117ee613c4c5290f68a8c",
                        0x80df8, 0x80e38, 0xbb548);
                restorePackageConfig(root, guard, "etc/dnf/dnf.conf", 140, DNF_EXCLUSION,
                        "1fa0ee3c1bd36079e27f1ae789d3128e621f9ba110a6f5864606e37f6a68855c",
                        "1557f960a39d444375a3a28994eb082fdab2887a16da2b677ba181658f2512b7");
            }
            case "suse" -> {
                restore(root, guard, "usr/lib/ld-linux-aarch64.so.1", 234432,
                        "fab445894f4deba4ca48295e9a05e997ea5e8edb2ed6a2f3b1a820f06dfbe0a7",
                        "3999d5e929902f29a158a36aae9f659b35d7fd0aff4c7240f52273e0caa8b90a",
                        0x13134, 0x131d4);
                restore(root, guard, "usr/lib64/libc.so.6", 2132112,
                        "69f84b9bb017723d420b8937fe1fe1c9cfddc6359bc9d16a126202c86d9c5453",
                        "15be73cbde57d7f18f60f2f4becefa9cb50697261ce05a0f4577bd70ba86a171",
                        0x8ca80, 0x8cd8c, 0xc5b64);
            }
            case "kali" -> {
                restore(root, guard, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", 201872,
                        "700681c6f02bf14facfa51f68b77b9157d10ee142815eac221664a2cc37ff642",
                        "8021a4de7e4b6c480276f61c88ef3f668e27acd061fae64e2b9f48bc6f2396ba",
                        0x11290, 0x11330);
                restore(root, guard, "usr/lib/aarch64-linux-gnu/libc.so.6", 1722912,
                        "97ee2cab3e0c1926f19439131650565ad8a1b99606174844a435ce7961fd1401",
                        "37d7442a833440614ecbd4264c16521ad238455649bbb2310668222dead9a7bc",
                        0x896f0, 0x89a0c, 0xc32c4);
                removeOldPolicy(root, guard, OLD_APT_POLICY);
            }
            case "ubuntu24" -> {
                restore(root, guard, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", 203968,
                        "3797ff54669b145e7859ae373e0528a1ca36aba7441fc3abe151617a9518a200",
                        "acdf33063ca493829e874f3f458e6f4f7d5fbb7ced05837a10a09d246a277455",
                        0x106bc, 0x106f0);
                restore(root, guard, "usr/lib/aarch64-linux-gnu/libc.so.6", 1722920,
                        "e687a23ad3c1d880d1c406cd78e5cbe5f6679ee95e5e0b9dc531bbf4ed3f7886",
                        "6eed7e5389a9d692988c624d153b1b963a3d4a8759985b0d6db215c7514f7c4e",
                        0x85554, 0x857e0, 0xbd350);
                removeOldPolicy(root, guard, OLD_APT_POLICY);
            }
            case "debian12" -> {
                restore(root, guard, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", 202912,
                        "ca94bb330ac23f5f60da496cff133613e4b5860267a8762334d5bb5c160e05b8",
                        "312027017287ea3fe0b8ca1dd169cd78936938e3ea59e12f65b4843bd49ec529",
                        0x1079c, 0x107f0);
                restore(root, guard, "usr/lib/aarch64-linux-gnu/libc.so.6", 1651408,
                        "303d7e9cee940a05e85f31d0a441d1056aea732e1ec8656c05072519c4047450",
                        "1494cb5807f310eca95510e10c5fc6d7e16a63545e8180f270180dd0cf967633",
                        0x81848, 0x818b0, 0xbbb28);
                removeOldPolicy(root, guard, OLD_APT_POLICY);
            }
            case "debian" -> {
                restore(root, guard, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", 201344,
                        "57294e1eb30775ff8c508f6f06970ca4e5459cedbf3dbd15f343a37a97632452",
                        "e2fa552fc16cd677a7a2642944da3c00f8e53613d49d39ae6274c2e551d0fade",
                        0x10754, 0x107f8);
                restore(root, guard, "usr/lib/aarch64-linux-gnu/libc.so.6", 1716616,
                        "ae62de53d9ccee71c8d6fb88002de007b4d19cce10b6478e666d3e1428e43d54",
                        "fc40e38df5df54fccfaa4fc3040dba6e299721a3d3e7b1024da8ae0ccd584170",
                        0x85fec, 0x862a4, 0xbfc88);
            }
            case "fedora" -> {
                restore(root, guard, "usr/lib/ld-linux-aarch64.so.1", 854424,
                        "23aff2b738b52c363bd2caddf16502c8c025b75f501371a0eee43f636d9ff3b3",
                        "85fc863b5dba18ecd56cec07b76e3baa9f719db63bc49d6d157b76e017c17b52",
                        0x114f0, 0x11590);
                restore(root, guard, "usr/lib64/libc.so.6", 2304496,
                        "b81f07ca04732ebbe4fd7ddbe6fa4c5dcfeae30d37ee42aa7e09795efb028624",
                        "390407ef8a68849aad86cc5a4feee999c13dcb417db94e090ae8dcaccc1feead",
                        0x8eba4, 0x8eec4, 0xca5a4);
            }
            // 新增发行版没有历史改写，不需要在迁移表里登记或固定版本。
            default -> { }
        }
    }

    // 不跟随任一层链接，尤其不能用普通 rename 覆盖 .ng-ref-* 托管引用。
    private static boolean directFile(Path root, Path file) {
        for (Path dir = file.getParent(); !dir.equals(root); dir = dir.getParent())
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false;
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
    }

    private static void removeOldPolicy(Path root, MigrationGuard guard, String policy) throws IOException {
        Path file = root.resolve("etc/apt/preferences.d/00-ng-loader.pref");
        if (!directFile(root, file)) return;
        byte[] expected = policy.getBytes(StandardCharsets.UTF_8);
        FileStamp before = FileStamp.read(file);
        if (before.size() != expected.length) return;
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!Arrays.equals(expected, stream.readNBytes(expected.length + 1))) return;
        }
        if (guard.preserve(file, null) && directFile(root, file) && before.equals(FileStamp.read(file)))
            Files.delete(file);
    }

    // 旧初始化会在 pacman.conf 的 [options] 下插入一行，或在 dnf.conf
    // 末尾追加一行。两者都是发行版原有配置，不能删除整个文件，也不能
    // 只按关键字删行。必须完整匹配旧 NG 写入结果和还原后的镜像文件。
    private static void restorePackageConfig(Path root, MigrationGuard guard, String relative, int size,
                                             String lock, String pinnedHash, String originalHash) throws IOException {
        Path file = root.resolve(relative);
        if (!directFile(root, file)) return;
        FileStamp before = FileStamp.read(file);
        if (before.size() != size) return;
        byte[] data;
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            data = stream.readNBytes(size + 1);
        }
        if (!sha256(data).equals(pinnedHash)) return;
        byte[] original = new String(data, StandardCharsets.UTF_8).replace(lock, "").getBytes(StandardCharsets.UTF_8);
        // 先按配置文件执行属性检查，禁止套用还原 ELF 时的扫描缓存例外。
        if (!sha256(original).equals(originalHash) || !guard.preserve(file, null)) return;
        replaceOriginal(root, guard, file, before, original);
    }

    private static void restore(Path root, MigrationGuard guard, String relative, int size,
                                String patchedPageHash, String originalHash, int... offsets) throws IOException {
        Path file = root.resolve(relative);
        if (!directFile(root, file)) return;
        FileStamp before = FileStamp.read(file);
        if (before.size() != size || (before.key() != null && before.equals(verified.get(file)))) return;
        // 用旧补丁第一条指令所在的 4 KiB 数据块预筛。尺寸不同不读内容，
        // 同尺寸的原版通常只读这一块。只有命中旧版特征才分配整库缓冲。
        ByteBuffer data;
        try (var channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer page = ByteBuffer.allocate(4096);
            channel.position(offsets[0] & ~4095);
            while (page.hasRemaining()) if (channel.read(page) <= 0) return;
            if (!sha256(page.array()).equals(patchedPageHash)) {
                if (before.key() != null) verified.put(file, before);
                return;
            }
            channel.position(0);
            data = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
            while (data.hasRemaining()) if (channel.read(data) <= 0) return;
        }
        for (int offset : offsets) {
            if (data.getInt(offset) != RETURN_ENOSYS) return;
            data.putInt(offset, SVC);
        }
        // 预筛不能作为写入依据。必须完整还原到归档中记录的上游 SHA-256。
        if (!sha256(data.array()).equals(originalHash)) return;
        replaceOriginal(root, guard, file, before, data.array());
    }

    private static void replaceOriginal(Path root, MigrationGuard guard, Path file, FileStamp before,
                                        byte[] original) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), ".ng-original-", ".tmp");
        try {
            Files.write(temp, original, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.WRITE);
            if (!guard.preserve(file, temp)) return;
            if (!directFile(root, file) || !before.equals(FileStamp.read(file)))
                throw new IOException("迁移时原文件已变化，请重试");
            FileStamp replacement = FileStamp.read(temp);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (replacement.key() != null) verified.put(file, replacement);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static synchronized void forget(Path root) {
        verified.keySet().removeIf(path -> path.startsWith(root));
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private UbuntuLoaderCompatibility() {}
}
