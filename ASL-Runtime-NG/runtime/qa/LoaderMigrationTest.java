package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

// 在 ASL-Runtime-NG 目录运行。只读仓库中的原始镜像，测试写入均在临时目录。
// javac --release 17 -encoding UTF-8 -d out runtime/android/dev/asl/ng/runtime/UbuntuLoaderCompatibility.java runtime/qa/LoaderMigrationTest.java
// java -ea -cp out dev.asl.ng.runtime.LoaderMigrationTest
// 追加九种发行版时传入镜像目录（需要 Python 3.9+）
// java -ea -cp out dev.asl.ng.runtime.LoaderMigrationTest ../ASL2/.stage
public final class LoaderMigrationTest {
    private static final String POLICY = """
            # NG ARM64 loader ABI. Update these packages together with the runtime.
            Package: libc6 libc-bin libc-gconv-modules-extra
            Pin: version 2.43-2ubuntu2.7
            Pin-Priority: 1001

            Package: libc6 libc-bin libc-gconv-modules-extra
            Pin: version *
            Pin-Priority: -1
            """;

    private static final String SHORT_PIN = "Package: libc6 libc-bin\nPin: version *\nPin-Priority: -1\n";

    private static byte[] member(Path tar, String path) throws Exception {
        Process p = new ProcessBuilder("tar", "-xOf", tar.toString(), path)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        byte[] data;
        try (var output = p.getInputStream()) { data = output.readAllBytes(); }
        if (p.waitFor() != 0 || data.length == 0) throw new IOException("找不到测试镜像成员 " + path);
        return data;
    }

    private static byte[] legacy(byte[] original, int[] offsets) {
        var code = ByteBuffer.wrap(original.clone()).order(ByteOrder.LITTLE_ENDIAN);
        for (int offset : offsets) {
            assert code.getInt(offset) == 0xd4000001;
            code.putInt(offset, 0x928004a0);
        }
        return code.array();
    }

    private static void baseline(Path work, String distro, String hash, int[] ld, int[] libc) throws Exception {
        boolean ubuntu = distro.equals("ubuntu"), fedora = distro.equals("fedora");
        Path layer = Path.of("archive/baseline/ubuntu-26.04-arm64/blobs/sha256", hash);
        if (!ubuntu) {
            Path image = Path.of("runtime/acceptance-images", distro + "-oci.tar");
            layer = Files.write(work.resolve(distro + ".tar.gz"), member(image, "blobs/sha256/" + hash));
        }
        String dir = "usr/lib/aarch64-linux-gnu/";
        String ldFile = (fedora ? "usr/lib/" : dir) + "ld-linux-aarch64.so.1";
        String libcFile = (fedora ? "usr/lib64/" : dir) + "libc.so.6";
        byte[] originalLd = member(layer, ldFile), originalLib = member(layer, libcFile);
        verify(work, distro, ldFile, libcFile, ld, libc, originalLd, originalLib);
    }

    private static void additional(Path work, Path images) throws Exception {
        // Windows 自带 tar 遇到归档中其他成员名的编码错误会退出。只读取两个普通
        // ELF，绝不按归档路径解包到宿主。先复制至测试文件，保留原镜像只读。
        String unpack = """
                import pathlib, sys, tarfile
                source, target = map(pathlib.Path, sys.argv[1:3])
                for data in sys.argv[3:]:
                    name, ld, lib = data.split(':')
                    archive = {'gentoo': 'gt.tar.xz', 'debian12': 'debian12.tgz',
                               'ubuntu24': 'ubuntu24.tgz'}.get(name, name + '.rootfs')
                    members = {ld: name+'.ld', lib: name+'.lib'}
                    if name == 'arch':
                        members['etc/pacman.conf'] = name + '.conf'
                    elif name in ('rockylinux', 'almalinux'):
                        members['etc/dnf/dnf.conf'] = name + '.conf'
                    with tarfile.open(source/archive, mode='r|*', bufsize=1048576) as layer:
                        for item in layer:
                            path = item.name.removeprefix('./')
                            if path in members and item.isfile():
                                if item.size > 32*1024*1024:
                                    raise ValueError('oversized ELF ' + path)
                                (target/members.pop(path)).write_bytes(layer.extractfile(item).read())
                                if not members:
                                    break
                    if members:
                        raise ValueError('missing ELF ' + name + str(members))
                """;
        var samples = new ArrayList<Sample>();
        samples.add(new Sample("arch", "usr/lib/ld-linux-aarch64.so.1", "usr/lib/libc.so.6",
                new int[]{0x10e4c, 0x10ee8}, new int[]{0x886dc, 0x889fc, 0xc08e0}));
        samples.add(new Sample("gentoo", "usr/lib64/ld-linux-aarch64.so.1", "usr/lib64/libc.so.6",
                new int[]{0x10dac, 0x10e48}, new int[]{0x85e6c, 0x8617c, 0xbc3c0}));
        samples.add(new Sample("void", "usr/lib/ld-linux-aarch64.so.1", "usr/lib/libc.so.6",
                new int[]{0x105ac, 0x105e0}, new int[]{0x854ec, 0x8573c, 0xbb828}));
        samples.add(new Sample("rockylinux", "usr/lib/ld-linux-aarch64.so.1", "usr/lib64/libc.so.6",
                new int[]{0x128fc, 0x12954}, new int[]{0x80df8, 0x80e38, 0xbb548}));
        samples.add(new Sample("almalinux", "usr/lib/ld-linux-aarch64.so.1", "usr/lib64/libc.so.6",
                new int[]{0x128fc, 0x12954}, new int[]{0x80df8, 0x80e38, 0xbb548}));
        samples.add(new Sample("suse", "usr/lib/ld-linux-aarch64.so.1", "usr/lib64/libc.so.6",
                new int[]{0x13134, 0x131d4}, new int[]{0x8ca80, 0x8cd8c, 0xc5b64}));
        samples.add(new Sample("kali", "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", "usr/lib/aarch64-linux-gnu/libc.so.6",
                new int[]{0x11290, 0x11330}, new int[]{0x896f0, 0x89a0c, 0xc32c4}));
        samples.add(new Sample("ubuntu24", "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", "usr/lib/aarch64-linux-gnu/libc.so.6",
                new int[]{0x106bc, 0x106f0}, new int[]{0x85554, 0x857e0, 0xbd350}));
        samples.add(new Sample("debian12", "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", "usr/lib/aarch64-linux-gnu/libc.so.6",
                new int[]{0x1079c, 0x107f0}, new int[]{0x81848, 0x818b0, 0xbbb28}));
        var command = new ArrayList<>(List.of("python", "-B", "-c", unpack,
                images.toString(), work.toString()));
        for (Sample sample : samples)
            command.add(sample.distro + ":" + sample.ldFile + ":" + sample.libcFile);
        if (new ProcessBuilder(command).inheritIO().start().waitFor() != 0)
            throw new IOException("额外发行版原始 ELF 读取失败");
        for (Sample sample : samples) {
            verify(work, sample.distro, sample.ldFile, sample.libcFile, sample.ld, sample.libc,
                    Files.readAllBytes(work.resolve(sample.distro + ".ld")),
                    Files.readAllBytes(work.resolve(sample.distro + ".lib")));
            if (Set.of("arch", "rockylinux", "almalinux").contains(sample.distro))
                config(work, sample.distro);
        }
    }

    private static void config(Path work, String distro) throws Exception {
        boolean arch = distro.equals("arch");
        Path root = work.resolve(distro);
        Path file = root.resolve(arch ? "etc/pacman.conf" : "etc/dnf/dnf.conf");
        Files.createDirectories(file.getParent());
        String original = Files.readString(work.resolve(distro + ".conf"));
        String old = arch ? original.replace("[options]\n", "[options]\nIgnorePkg = glibc\n")
                          : original + "\nexcludepkgs=glibc,glibc-common\n";
        // 用户改过其他设置且字节数不变，仍必须保留整个文件和原来的锁。
        String custom = old.replace("options", "optioNs").replace("gpgcheck", "gpGcheck");
        assert !custom.equals(old) && custom.length() == old.length();
        Files.writeString(file, custom);
        UbuntuLoaderCompatibility.prepare(root, distro, (source, temp) -> {
            throw new AssertionError("误改包管理器配置 " + source);
        });
        assert Files.readString(file).equals(custom);
        Files.writeString(file, old);
        UbuntuLoaderCompatibility.prepare(root, distro, (source, temp) -> temp != null);
        assert Files.readString(file).equals(old);
        UbuntuLoaderCompatibility.prepare(root, distro, (source, temp) -> temp == null);
        assert Files.readString(file).equals(old);
        UbuntuLoaderCompatibility.prepare(root, distro, (source, temp) -> true);
        assert Files.readString(file).equals(original);
        UbuntuLoaderCompatibility.prepare(root, distro, (source, temp) -> {
            throw new AssertionError("重复改写原版配置 " + source);
        });
        UbuntuLoaderCompatibility.forget(root);
        System.out.println("PASS " + distro + " verified config and protected admin changes");
    }

    private record Sample(String distro, String ldFile, String libcFile, int[] ld, int[] libc) {}

    private static void verify(Path work, String distro, String ldFile, String libcFile,
                               int[] ld, int[] libc, byte[] originalLd, byte[] originalLib) throws Exception {
        Path root = Files.createDirectory(work.resolve(distro));
        Path loader = root.resolve(ldFile), library = root.resolve(libcFile);
        Files.createDirectories(loader.getParent());
        Files.createDirectories(library.getParent());
        Path pin = Files.createDirectories(root.resolve("etc/apt/preferences.d")).resolve("00-ng-loader.pref");
        boolean shortPolicy = Set.of("debian12", "ubuntu24", "kali").contains(distro);
        boolean remove = distro.equals("ubuntu") || shortPolicy;
        String policy = distro.equals("ubuntu") ? POLICY : SHORT_PIN;
        // 先走一轮全新导入。新建空间不需要历史规则，不能改动任何库。
        UbuntuLoaderCompatibility.MigrationGuard noWrite = (source, temp) -> {
            throw new AssertionError("不应更改 " + source);
        };
        Files.write(loader, originalLd);
        Files.write(library, originalLib);
        UbuntuLoaderCompatibility.prepare(root, distro, noWrite);
        assert !Files.exists(pin);
        assert Arrays.equals(originalLd, Files.readAllBytes(loader));
        assert Arrays.equals(originalLib, Files.readAllBytes(library));
        UbuntuLoaderCompatibility.forget(root);
        Files.writeString(pin, policy);
        Files.write(loader, legacy(originalLd, ld));
        Files.write(library, legacy(originalLib, libc));
        // 第二个文件出错，不能删除 pin。再次进入应完成恢复，仅移除所属发行版的原始配置。
        try {
            UbuntuLoaderCompatibility.prepare(root, distro, (source, temp) -> {
                if (source.equals(library)) throw new IOException("interrupt");
                return true;
            });
            throw new AssertionError("未识别旧 libc");
        } catch (IOException e) {
            if (!"interrupt".equals(e.getMessage())) throw e;
        }
        assert Arrays.equals(originalLd, Files.readAllBytes(loader)) && Files.exists(pin);
        UbuntuLoaderCompatibility.prepare(root, distro, (source, temp) -> true);
        assert Arrays.equals(originalLib, Files.readAllBytes(library));
        assert Files.exists(pin) != remove;
        // 同尺寸同名配置也可能由用户管理，不可按文件名或尺寸判断。
        String custom = policy.replace("libc6", "libcX");
        Files.writeString(pin, custom);
        UbuntuLoaderCompatibility.forget(root);
        UbuntuLoaderCompatibility.prepare(root, distro, noWrite);
        assert Files.readString(pin).equals(custom);
        String otherPolicy = policy.equals(POLICY) ? SHORT_PIN : POLICY;
        Files.writeString(pin, otherPolicy);
        UbuntuLoaderCompatibility.prepare(root, distro, noWrite);
        assert Files.readString(pin).equals(otherPolicy);
        // 同尺寸且旧补丁页也匹配，整体摘要不同仍不可写。新版尺寸不同同样保留。
        byte[] modified = legacy(originalLib, libc);
        modified[modified.length - 1] ^= 1;
        Files.write(library, modified);
        Files.writeString(loader, "new build");
        UbuntuLoaderCompatibility.forget(root);
        UbuntuLoaderCompatibility.prepare(root, distro, noWrite);
        assert Arrays.equals(modified, Files.readAllBytes(library));
        assert Files.readString(loader).equals("new build");
        // 宿主属性检查拒绝拆散硬链接时，旧对象和两个文件名全部保留。
        Files.write(loader, legacy(originalLd, ld));
        Path alias = Files.createLink(root.resolve("alias"), loader);
        UbuntuLoaderCompatibility.prepare(root, distro, (source, temp) -> !Files.isSameFile(source, alias));
        assert Files.isSameFile(loader, alias) && Arrays.equals(legacy(originalLd, ld), Files.readAllBytes(alias));
        Files.delete(loader);
        try {
            Files.createSymbolicLink(loader, alias);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException unsupported) {
            System.out.println("SKIP symlink " + unsupported.getMessage());
        }
        if (Files.isSymbolicLink(loader)) {
            UbuntuLoaderCompatibility.prepare(root, distro, noWrite);
            assert Files.isSymbolicLink(loader) && Arrays.equals(legacy(originalLd, ld), Files.readAllBytes(alias));
        }
        UbuntuLoaderCompatibility.forget(root);
        System.out.println("PASS " + distro + " original, interrupted migration, pin, changed ELF and links");
    }

    public static void main(String[] args) throws Exception {
        if (!LoaderMigrationTest.class.desiredAssertionStatus()) throw new IllegalStateException("需要 java -ea");
        Path work = Files.createTempDirectory("ng-loader-qa-");
        try {
            baseline(work, "ubuntu", "d9711e48cf8a570448c902531a4a78152b15f65dbcdf76b79b0234c293a89628",
                    new int[]{0x114f4, 0x11594}, new int[]{0x8bf70, 0x8c28c, 0xc6e64, 0xf6b30});
            baseline(work, "debian", "9ecb652be573c707bd41b8b97f2597c2edd52a5ca421b966f5c8fc8a118ba6ed",
                    new int[]{0x10754, 0x107f8}, new int[]{0x85fec, 0x862a4, 0xbfc88});
            baseline(work, "fedora", "ee310b582aea29892d7c2f01d91e88780f4433a73cc9f29face4eed83ffedf87",
                    new int[]{0x114f0, 0x11590}, new int[]{0x8eba4, 0x8eec4, 0xca5a4});
            if (args.length > 0) additional(work, Path.of(args[0]));
        } finally {
            try (var paths = Files.walk(work)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
